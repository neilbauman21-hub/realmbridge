"""Minimal Minecraft Java client: handshake + login start, then report what the
server answers. Lets the bridge's whole join path (frontend, plugin hooks, realm
resolution, backend connect) be exercised without launching the game.

usage: python3 fakeclient.py [host] [port] [protocol] [--play SECONDS] [--swap AT] [--walk SPEED] [--fly 1] [--sprint 1] [--creative T:SLOT:ITEM:COUNT,...] [--click T:SLOT:BUTTON:MODE,...]

--play keeps going past login: answers configuration (known packs, resource
packs, keep-alives, pings), enters play, and prints which packets arrived, so
spawn + chunk streaming can be checked headless too. --swap AT sends one
hotbar 1<->2 swap click (number-key style) AT seconds into play, to check
whether the realm keeps inventory moves. --walk SPEED walks forward along +x at
SPEED blocks/tick (0.2 ~ walking), sending per-tick positions + tick-end like the
real client and applying the bridge's position corrections (absolute or
relative) the way the Java client does, then reports how often and how far it
got moved.
"""
import collections
import json
import select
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


def play(conn, seconds, swap_at=None, walk=None, fly=False, sprint=False, creative=None, clicks=None):
    """1.21.4 (769) play IDs: keep alive 0x27 -> 0x1A, click container 0x10,
    sync player position 0x42 -> accept teleport 0x00, set position 0x1C, tick end 0x0B."""
    counts = collections.Counter()
    sizes = collections.Counter()
    conn.sock.settimeout(5)  # a packet, once started, is read whole; select() paces the loop
    creative = sorted(creative or [])
    clicks = sorted(clicks or [])
    first = time.time()
    pos = None
    next_tick = time.time()
    moves = []  # (time, kind, distance)
    flying, climb = False, 0
    own_id, self_hits = None, collections.Counter()
    own_attrs, sprint_sent = [], False
    entities, repeats, last_payload = collections.defaultdict(set), collections.Counter(), {}
    try:
        while time.time() - first < seconds:
            if sprint and not sprint_sent and own_id is not None and pos is not None and time.time() - first > 3:
                sprint_sent = True
                conn.send(0x28, varint(own_id) + varint(3) + varint(0))  # player command: start sprinting
                print("PLAY: started sprinting at %.1fs" % (time.time() - first))
            while clicks and time.time() - first >= clicks[0][0]:
                at, slot, button, mode = clicks.pop(0)
                conn.send(0x10, varint(0) + varint(0) + struct.pack(">hb", slot, button) + varint(mode) + varint(0) + varint(0))
                print("PLAY: click slot %d button %d mode %d at %.1fs" % (slot, button, mode, time.time() - first))
            while creative and time.time() - first >= creative[0][0]:
                at, slot, item_id, count = creative.pop(0)
                item = varint(count) + (varint(item_id) + varint(0) + varint(0) if count > 0 else b"")
                conn.send(0x36, struct.pack(">h", slot) + item)  # set creative mode slot
                print("PLAY: creative set slot %d -> item %d x%d at %.1fs" % (slot, item_id, count, time.time() - first))
                if not creative:
                    break
            if walk and pos is not None and time.time() >= next_tick:
                next_tick += 0.05
                if fly and not flying:
                    flying = True
                    conn.send(0x26, bytes([0x02]))  # player abilities: flying (creative)
                    climb = 12
                if climb > 0:
                    climb -= 1
                    pos[1] += 0.5
                else:
                    pos[0] += walk if time.time() - first < seconds / 2 else -walk  # out and back
                conn.send(0x1C, struct.pack(">dddB", pos[0], pos[1], pos[2], 0 if fly else 1))
                conn.send(0x0B)
            if swap_at is not None and time.time() - first >= swap_at:
                swap_at = None
                # window 0, state 0, slot 36 (hotbar 1), button 1 (key "2"), mode 2 = SWAP,
                # no changed slots, empty carried item
                conn.send(0x10, varint(0) + varint(0) + struct.pack(">hb", 36, 1) + varint(2) + varint(0) + varint(0))
                print("PLAY: sent hotbar 1<->2 swap at %.1fs" % (time.time() - first))
            if not select.select([conn.sock], [], [], 0.01 if walk else 1)[0]:
                continue
            packet_id, data = conn.recv()
            if packet_id == 0x27:
                conn.send(0x1A, data[:8])
            elif packet_id == 0x42 and len(data) >= 61:
                tid, p2 = read_varint_bytes(data, 0)
                x, y, z = struct.unpack(">ddd", data[p2:p2 + 24])
                flags = struct.unpack(">i", data[p2 + 56:p2 + 60])[0]
                if pos is None:
                    pos = [x, y, z]
                    print("PLAY: spawned at %.1f %.1f %.1f" % (x, y, z))
                else:
                    before = list(pos)
                    pos = [pos[0] + x if flags & 1 else x, pos[1] + y if flags & 2 else y, pos[2] + z if flags & 4 else z]
                    dist = sum((a - b) ** 2 for a, b in zip(pos, before)) ** 0.5
                    moves.append((time.time() - first, "relative" if flags & 7 == 7 else "absolute", dist))
                conn.send(0x00, varint(tid))
            counts[packet_id] += 1
            sizes[packet_id] += len(data)
            if packet_id in (0x5d, 0x20, 0x4d, 0x5f, 0x2f, 0x30):  # entity spam: how much is a pure repeat?
                eid, _ = read_varint_bytes(data, 0)
                key = (packet_id, eid)
                entities[packet_id].add(eid)
                if last_payload.get(key) == data:
                    repeats[packet_id] += 1
                last_payload[key] = data
            if packet_id == 0x2C and own_id is None and len(data) >= 4:  # login (play): own entity id
                own_id = struct.unpack(">i", data[:4])[0]
                try:  # walk to the game mode byte (1.21.4 layout)
                    p2 = 5
                    n, p2 = read_varint_bytes(data, p2)
                    for _ in range(n):
                        ln, p2 = read_varint_bytes(data, p2); p2 += ln
                    for _ in range(3):
                        _, p2 = read_varint_bytes(data, p2)
                    p2 += 3
                    _, p2 = read_varint_bytes(data, p2)
                    ln, p2 = read_varint_bytes(data, p2); p2 += ln
                    p2 += 8
                    print("PLAY: game mode %d (0 survival, 1 creative, 2 adventure, 3 spectator)" % data[p2])
                except Exception:
                    pass
            elif packet_id == 0x23 and len(data) >= 5 and data[0] == 3:  # game event: change game mode
                print("PLAY: game mode changed to %.0f" % struct.unpack(">f", data[1:5])[0])
            elif packet_id == 0x7C and own_id is not None:  # update attributes
                eid, p2 = read_varint_bytes(data, 0)
                if eid == own_id:
                    try:
                        n, p2 = read_varint_bytes(data, p2)
                        for _ in range(n):
                            aid, p2 = read_varint_bytes(data, p2)
                            base = struct.unpack(">d", data[p2:p2 + 8])[0]; p2 += 8
                            mods, p2 = read_varint_bytes(data, p2)
                            for _ in range(mods):
                                ln, p2 = read_varint_bytes(data, p2); p2 += ln + 8 + 1
                            own_attrs.append((round(time.time() - first, 1), aid, round(base, 4)))
                    except Exception:
                        pass
            elif packet_id in (0x20, 0x5d, 0x4d, 0x2F, 0x30, 0x31, 0x5e, 0x5f) and own_id is not None:
                eid, _ = read_varint_bytes(data, 0)
                if eid == own_id:
                    self_hits[packet_id] += 1
    except EOFError as e:
        print("PLAY: connection closed after %.1fs (%s)" % (time.time() - first, e))
    total = sum(counts.values())
    print("PLAY: %d packets, %d KB in %.0fs" % (total, sum(sizes.values()) // 1024, time.time() - first))
    for packet_id, n in counts.most_common(12):
        print("  0x%02x x%d  %d KB" % (packet_id, n, sizes[packet_id] // 1024))
    for pid in (0x5d, 0x20, 0x4d, 0x5f, 0x2f, 0x30):
        if counts[pid]:
            print("SPAM: 0x%02x %d packets over %d entities, %d (%.0f%%) byte-identical repeats" % (
                pid, counts[pid], len(entities[pid]), repeats[pid], 100.0 * repeats[pid] / counts[pid]))
    if own_attrs:
        print("PLAY: attributes for us (t, id, base): %s" % own_attrs[-12:])
    if own_id is not None:
        print("PLAY: own entity id %d; entity packets aimed at us: %s" % (own_id, dict(("0x%02x" % k, v) for k, v in self_hits.items()) or "none"))
    if walk:
        rel = [m for m in moves if m[1] == "relative"]
        ab = [m for m in moves if m[1] == "absolute"]
        print("WALK: %d position packets from the bridge (%d relative nudges, %d absolute teleports)" % (len(moves), len(rel), len(ab)))
        for t, kind, d in moves[:25]:
            print("  %5.1fs %-8s moved %.2f" % (t, kind, d))
        if pos:
            print("WALK: ended at %.1f %.1f %.1f" % tuple(pos))
    big = [pid for pid in counts if sizes[pid] > 64 * 1024]
    return 0 if total > 50 and big else 4


def main():
    args, flags, argv = [], {}, sys.argv[1:]
    while argv:
        a = argv.pop(0)
        if a == "--click":
            flags["click"] = [tuple(float(v) if i == 0 else int(v) for i, v in enumerate(step.split(":"))) for step in argv.pop(0).split(",")]
        elif a == "--creative":
            flags["creative"] = [tuple(float(v) if i == 0 else int(v) for i, v in enumerate(step.split(":"))) for step in argv.pop(0).split(",")]
        elif a.startswith("--"):
            flags[a[2:]] = float(argv.pop(0)) if argv and not argv[0].startswith("--") else 20
        else:
            args.append(a)
    play_seconds = int(flags.get("play", 0))
    swap_at = flags.get("swap")
    walk = flags.get("walk")
    fly = bool(flags.get("fly"))
    sprint = bool(flags.get("sprint"))
    creative = flags.get("creative")
    clicks = flags.get("click")
    host = args[0] if len(args) > 0 else "127.0.0.1"
    port = int(args[1]) if len(args) > 1 else 25568
    protocol = int(args[2]) if len(args) > 2 else 769  # 1.21.4
    conn = Conn(socket.create_connection((host, port), timeout=60))
    result = login(conn, host, port, protocol)
    if result or not play_seconds:
        return result
    if not configuration(conn):
        return 5
    return play(conn, play_seconds, swap_at, walk, fly, sprint, creative, clicks)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:  # noqa: BLE001
        print("ERROR:", e)
        sys.exit(3)
