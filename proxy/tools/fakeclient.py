"""Minimal Minecraft Java client: handshake + login start, then report what the
server answers. Lets the bridge's whole join path (frontend, plugin hooks, realm
resolution, backend connect) be exercised without launching the game.

usage: python3 fakeclient.py [host] [port] [protocol] [--play SECONDS] [--swap AT]

--play keeps going past login: answers configuration (known packs, resource
packs, keep-alives, pings), enters play, and prints which packets arrived, so
spawn + chunk streaming can be checked headless too. --swap AT sends one
hotbar 1<->2 swap click (number-key style) AT seconds into play, to check
whether the realm keeps inventory moves.
"""
import collections
import json
import socket
import struct
import sys
import time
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


class Conn:
    def __init__(self, sock):
        self.sock = sock
        self.compressed = False

    def send(self, packet_id, payload=b""):
        body = varint(packet_id) + payload
        if self.compressed:
            body = varint(0) + body  # under threshold: sent uncompressed
        self.sock.sendall(varint(len(body)) + body)

    def recv(self):
        length = read_varint(self.sock)
        data = b""
        while len(data) < length:
            chunk = self.sock.recv(length - len(data))
            if not chunk:
                raise EOFError("connection closed mid-packet")
            data += chunk
        pos = 0
        if self.compressed:
            data_length, pos = read_varint_bytes(data, 0)
            data = zlib.decompress(data[pos:]) if data_length else data[pos:]
            pos = 0
        packet_id, pos = read_varint_bytes(data, pos)
        return packet_id, data[pos:]


def login(conn, host, port, protocol):
    conn.sock.sendall(packet(0x00, varint(protocol) + string(host) + struct.pack(">H", port) + varint(2)))
    conn.sock.sendall(packet(0x00, string("RealmBridgeTest") + uuid.uuid4().bytes))
    while True:
        packet_id, data = conn.recv()
        if packet_id == 0x00:  # login disconnect
            size, pos = read_varint_bytes(data, 0)
            print("DISCONNECTED:", json.loads(data[pos:pos + size].decode()))
            return 1
        if packet_id == 0x03:  # set compression
            conn.compressed = True
            print("server enabled compression")
        elif packet_id == 0x02:  # login success
            print("LOGIN SUCCESS - the bridge reached the realm")
            return 0
        elif packet_id == 0x01:
            print("server requested encryption (online-mode frontend?)")
            return 2
        else:
            print("login packet 0x%02x (%d bytes)" % (packet_id, len(data)))


def configuration(conn):
    """1.21.4 (769) configuration IDs."""
    conn.send(0x03)  # login acknowledged -> configuration
    while True:
        packet_id, data = conn.recv()
        if packet_id == 0x02:
            print("CONFIG DISCONNECT:", data[:300])
            return False
        if packet_id == 0x03:  # finish configuration
            conn.send(0x03)
            print("configuration finished")
            return True
        if packet_id == 0x04:  # keep alive
            conn.send(0x04, data[:8])
        elif packet_id == 0x05:  # ping
            conn.send(0x05, data[:4])
        elif packet_id == 0x0E:  # known packs: claim the same ones
            conn.send(0x07, data)
        elif packet_id == 0x09:  # add resource pack: accept + loaded
            pack = data[:16]
            for result in (3, 4, 0):
                conn.send(0x06, pack + varint(result))
            print("resource pack accepted")


def play(conn, seconds, swap_at=None):
    """1.21.4 (769) play IDs: keep alive 0x27 -> 0x1A, click container 0x10."""
    counts = collections.Counter()
    sizes = collections.Counter()
    conn.sock.settimeout(1)
    first = time.time()
    try:
        while time.time() - first < seconds:
            if swap_at is not None and time.time() - first >= swap_at:
                swap_at = None
                # window 0, state 0, slot 36 (hotbar 1), button 1 (key "2"), mode 2 = SWAP,
                # no changed slots, empty carried item
                conn.send(0x10, varint(0) + varint(0) + struct.pack(">hb", 36, 1) + varint(2) + varint(0) + varint(0))
                print("PLAY: sent hotbar 1<->2 swap at %.1fs" % (time.time() - first))
            try:
                packet_id, data = conn.recv()
            except socket.timeout:
                continue
            if packet_id == 0x27:
                conn.send(0x1A, data[:8])
            counts[packet_id] += 1
            sizes[packet_id] += len(data)
    except EOFError as e:
        print("PLAY: connection closed after %.1fs (%s)" % (time.time() - first, e))
    total = sum(counts.values())
    print("PLAY: %d packets, %d KB in %.0fs" % (total, sum(sizes.values()) // 1024, time.time() - first))
    for packet_id, n in counts.most_common(12):
        print("  0x%02x x%d  %d KB" % (packet_id, n, sizes[packet_id] // 1024))
    big = [pid for pid in counts if sizes[pid] > 64 * 1024]
    return 0 if total > 50 and big else 4


def main():
    args, flags, argv = [], {}, sys.argv[1:]
    while argv:
        a = argv.pop(0)
        if a.startswith("--"):
            flags[a[2:]] = float(argv.pop(0)) if argv and not argv[0].startswith("--") else 20
        else:
            args.append(a)
    play_seconds = int(flags.get("play", 0))
    swap_at = flags.get("swap")
    host = args[0] if len(args) > 0 else "127.0.0.1"
    port = int(args[1]) if len(args) > 1 else 25568
    protocol = int(args[2]) if len(args) > 2 else 769  # 1.21.4
    conn = Conn(socket.create_connection((host, port), timeout=60))
    result = login(conn, host, port, protocol)
    if result or not play_seconds:
        return result
    if not configuration(conn):
        return 5
    return play(conn, play_seconds, swap_at)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:  # noqa: BLE001
        print("ERROR:", e)
        sys.exit(3)
