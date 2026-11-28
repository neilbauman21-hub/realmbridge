"""Minimal Minecraft Java client: handshake + login start, then report what the
server answers. Lets the bridge's whole join path (frontend, plugin hooks, realm
resolution, backend connect) be exercised without launching the game.

usage: python3 fakeclient.py [host] [port] [protocol]
"""
import json
import socket
import struct
import sys
import uuid
import zlib


def varint(value):
    out = b""
    value &= 0xFFFFFFFF
    while True:
        byte = value & 0x7F
        value >>= 7
        out += bytes([byte | (0x80 if value else 0)])
        if not value:
            return out


def read_varint(stream):
    result = shift = 0
    while True:
        byte = stream.recv(1)
        if not byte:
            raise EOFError("connection closed")
        result |= (byte[0] & 0x7F) << shift
        if not byte[0] & 0x80:
            return result
        shift += 7


def read_varint_bytes(data, pos):
    result = shift = 0
    while True:
        b = data[pos]
        pos += 1
        result |= (b & 0x7F) << shift
        if not b & 0x80:
            return result, pos
        shift += 7


def string(text):
    raw = text.encode()
    return varint(len(raw)) + raw


def packet(packet_id, payload):
    body = varint(packet_id) + payload
    return varint(len(body)) + body


def main():
    host = sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1"
    port = int(sys.argv[2]) if len(sys.argv) > 2 else 25568
    protocol = int(sys.argv[3]) if len(sys.argv) > 3 else 769  # 1.21.4
    sock = socket.create_connection((host, port), timeout=60)
    sock.sendall(packet(0x00, varint(protocol) + string(host) + struct.pack(">H", port) + varint(2)))
    sock.sendall(packet(0x00, string("RealmBridgeTest") + uuid.uuid4().bytes))
    compressed = False
    while True:
        length = read_varint(sock)
        data = b""
        while len(data) < length:
            chunk = sock.recv(length - len(data))
            if not chunk:
                raise EOFError("connection closed mid-packet")
            data += chunk
        pos = 0
        if compressed:
            data_length, pos = read_varint_bytes(data, 0)
            data = zlib.decompress(data[pos:]) if data_length else data[pos:]
            pos = 0
        packet_id, pos = read_varint_bytes(data, pos)
        if packet_id == 0x00:  # login disconnect
            size, pos = read_varint_bytes(data, pos)
            print("DISCONNECTED:", json.loads(data[pos:pos + size].decode()))
            return 1
        if packet_id == 0x03:  # set compression
            compressed = True
            print("server enabled compression")
        elif packet_id == 0x02:  # login success
            print("LOGIN SUCCESS - the bridge reached the realm")
            return 0
        elif packet_id == 0x01:
            print("server requested encryption (online-mode frontend?)")
            return 2
        else:
            print("login packet 0x%02x (%d bytes)" % (packet_id, len(data)))


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:  # noqa: BLE001
        print("ERROR:", e)
        sys.exit(3)
