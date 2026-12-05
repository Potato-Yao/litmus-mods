#!/usr/bin/env python3
# /// script
# requires-python = ">=3.9"
# dependencies = []
# ///
"""Minimal litmus-server v1 control client, for manual testing.

It speaks the binary frame protocol and protobuf payloads directly, so it needs no
build step and no Java classpath. The canonical schema is
``core/src/main/proto/litmus/server/v1/server.proto``.

Run it with uv so the interpreter is pinned by the inline script metadata above:

    uv run litmus-server/tools/litmus-ctl.py spawn litmus_bot1 0 -60 0
    uv run litmus-server/tools/litmus-ctl.py list
    uv run litmus-server/tools/litmus-ctl.py remove litmus_bot1
    uv run litmus-server/tools/litmus-ctl.py body litmus_bot1
    uv run litmus-server/tools/litmus-ctl.py inventory litmus_bot1
    uv run litmus-server/tools/litmus-ctl.py equipment litmus_bot1

The script only uses the standard library, so plain ``python3`` also works when uv is
not installed.

Environment:
    LITMUS_AUTH_TOKEN  bearer token (default: the mod's development token)
    LITMUS_TARGET      tcp:<host>:<port> or uds:<path>
                       (default: tcp:127.0.0.1:25599)
"""
import os
import socket
import struct
import sys

TOKEN = os.environ.get("LITMUS_AUTH_TOKEN", "dev-token-change-me")
TARGET = os.environ.get("LITMUS_TARGET", "tcp:127.0.0.1:25599")

CLIENT_HELLO, SERVER_HELLO = 0x01, 0x02
SPAWN, SPAWN_RESULT = 0x10, 0x11
REMOVE, REMOVE_RESULT = 0x12, 0x13
LIST, LIST_RESULT = 0x14, 0x15
GET_BODY, GET_BODY_RESULT = 0x16, 0x17
INVENTORY, INVENTORY_RESULT = 0x18, 0x19
EQUIPMENT, EQUIPMENT_RESULT = 0x1A, 0x1B

FLAG_LZ4 = 0x01


def varint(value):
    out = b""
    while True:
        chunk = value & 0x7F
        value >>= 7
        if value:
            out += bytes([chunk | 0x80])
        else:
            return out + bytes([chunk])


def field_string(number, text):
    data = text.encode()
    return bytes([number << 3 | 2]) + varint(len(data)) + data


def field_double(number, value):
    return bytes([number << 3 | 1]) + struct.pack("<d", value)


def frame(message_type, payload):
    return b"LM" + bytes([1, 0, message_type]) + struct.pack("<I", len(payload)) + payload


def connect(target):
    kind, _, address = target.partition(":")
    if kind == "tcp":
        host, _, port_text = address.rpartition(":")
        try:
            port = int(port_text)
        except ValueError:
            raise SystemExit(f"error: invalid port in LITMUS_TARGET: {port_text!r}") from None
        return socket.create_connection((host, port), timeout=15)
    connection = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    connection.settimeout(15)
    connection.connect(address)
    return connection


def receive_exactly(sock, count):
    buffer = b""
    while len(buffer) < count:
        chunk = sock.recv(count - len(buffer))
        if not chunk:
            raise EOFError("server closed the connection")
        buffer += chunk
    return buffer


def lz4_decompress(payload):
    """Decode the litmus layout: 4-byte LE size followed by one LZ4 block."""
    expected = struct.unpack("<I", payload[:4])[0]
    source = payload[4:]
    out = bytearray()
    index = 0
    try:
        while index < len(source):
            token = source[index]
            index += 1
            literals = token >> 4
            if literals == 15:
                while True:
                    extra = source[index]
                    index += 1
                    literals += extra
                    if extra != 255:
                        break
            out += source[index:index + literals]
            index += literals
            if index >= len(source):
                break
            offset = source[index] | (source[index + 1] << 8)
            index += 2
            match = token & 0x0F
            if match == 15:
                while True:
                    extra = source[index]
                    index += 1
                    match += extra
                    if extra != 255:
                        break
            match += 4
            start = len(out) - offset
            for shifted in range(match):
                out.append(out[start + shifted])
    except IndexError as error:
        raise ValueError("truncated lz4 block") from error
    if len(out) != expected:
        raise ValueError(f"lz4 size mismatch: got {len(out)}, expected {expected}")
    return bytes(out)


def read_frame(sock):
    header = receive_exactly(sock, 9)
    flags = header[3]
    length = struct.unpack("<I", header[5:9])[0]
    payload = receive_exactly(sock, length)
    if flags & FLAG_LZ4:
        payload = lz4_decompress(payload)
    return header[4], payload


def parse_fields(data):
    out = []
    index = 0
    while index < len(data):
        tag = shift = 0
        while True:
            byte = data[index]
            index += 1
            tag |= (byte & 0x7F) << shift
            shift += 7
            if not byte & 0x80:
                break
        number, wire = tag >> 3, tag & 7
        if wire == 0:
            value = shift = 0
            while True:
                byte = data[index]
                index += 1
                value |= (byte & 0x7F) << shift
                shift += 7
                if not byte & 0x80:
                    break
        elif wire == 1:
            value = struct.unpack("<d", data[index:index + 8])[0]
            index += 8
        elif wire == 2:
            length = shift = 0
            while True:
                byte = data[index]
                index += 1
                length |= (byte & 0x7F) << shift
                shift += 7
                if not byte & 0x80:
                    break
            value = data[index:index + length]
            index += length
        elif wire == 5:
            value = struct.unpack("<f", data[index:index + 4])[0]
            index += 4
        else:
            raise ValueError(f"unsupported wire type {wire}")
        out.append((number, wire, value))
    return out


def as_dict(data):
    return {number: value for number, _wire, value in parse_fields(data)}


def describe_player(payload):
    player = as_dict(payload)
    return (f"{player.get(1, b'?').decode()} "
            f"uuid={player.get(2, b'?').decode()} "
            f"dim={player.get(3, b'?').decode()} "
            f"xyz=({player.get(4, 0.0):.1f}, {player.get(5, 0.0):.1f}, {player.get(6, 0.0):.1f})")


def describe_body(payload):
    body = as_dict(payload)
    return (f"{body.get(1, b'?').decode()} "
            f"uuid={body.get(2, b'?').decode()} "
            f"dim={body.get(3, b'?').decode()} "
            f"xyz=({body.get(4, 0.0):.1f}, {body.get(5, 0.0):.1f}, {body.get(6, 0.0):.1f}) "
            f"yaw={body.get(7, 0.0):.1f} pitch={body.get(8, 0.0):.1f} "
            f"mode={body.get(9, b'?').decode()} flying={bool(body.get(10, 0))} "
            f"health={body.get(11, 0.0):.1f} food={body.get(12, 0)} air={body.get(13, 0)}")


def describe_item(payload):
    item = as_dict(payload)
    item_id = item.get(1, b"").decode()
    if not item_id:
        return "empty"
    count = item.get(2, 0)
    damage = item.get(3, 0)
    max_damage = item.get(4, 0)
    durability = f" {max_damage - damage}/{max_damage}" if max_damage else ""
    return f"{item_id} x{count}{durability}"


def describe_inventory(payload):
    fields = parse_fields(payload)
    off_hand = next((value for number, _wire, value in fields if number == 1), b"")
    hotbar = [value for number, _wire, value in fields if number == 2]
    others = [value for number, _wire, value in fields if number == 3]

    lines = [f"off_hand: {describe_item(off_hand)}"]
    slots = " | ".join(f"[{index}] {describe_item(item)}" for index, item in enumerate(hotbar))
    lines.append(f"hotbar  : {slots}")
    if not others:
        lines.append("others  : none")
    for slot_payload in others:
        slot = as_dict(slot_payload)
        lines.append(f"others  : [{slot.get(1, -1)}] {describe_item(slot.get(2, b''))}")
    return "\n".join(lines)


def describe_equipment(payload):
    slots = as_dict(payload)
    return " ".join(f"{name}={describe_item(slots.get(number, b''))}"
                    for number, name in ((1, "head"), (2, "chest"), (3, "legs"), (4, "feet")))


def parse_spawn_args(argv):
    """Validate spawn arguments before any connection is made."""
    if len(argv) < 3 or (len(argv) > 3 and len(argv) != 6):
        print("usage: spawn <name> [x y z]")
        return None
    coordinates = argv[3:6] if len(argv) == 6 else ("0", "64", "0")
    try:
        x, y, z = (float(value) for value in coordinates)
    except ValueError:
        print("error: x y z must be numbers")
        return None
    return argv[2], x, y, z


def authenticate(sock):
    sock.sendall(frame(CLIENT_HELLO, field_string(1, TOKEN)))
    hello = as_dict(read_frame(sock)[1])
    if hello.get(1) == 1:
        return True
    print(f"handshake failed: error={hello.get(3)} {hello.get(4, b'').decode()}")
    return False


def request_spawn(sock, name, x, y, z):
    payload = (field_string(1, name)
               + field_double(2, x) + field_double(3, y) + field_double(4, z)
               + field_double(5, 90.0) + field_double(6, 0.0))
    sock.sendall(frame(SPAWN, payload))
    response = as_dict(read_frame(sock)[1])
    if response.get(1) == 1:
        print(f"spawned {describe_player(response[2])}")
        return 0
    print(f"spawn failed: error={response.get(3)} {response.get(4, b'').decode()}")
    return 1


def request_remove(sock, name):
    sock.sendall(frame(REMOVE, field_string(1, name)))
    response = as_dict(read_frame(sock)[1])
    if response.get(1) == 1:
        print(f"removed {name}")
        return 0
    print(f"remove failed: error={response.get(2)} {response.get(3, b'').decode()}")
    return 1


def request_list(sock):
    sock.sendall(frame(LIST, b""))
    payload = read_frame(sock)[1]
    players = [value for number, _wire, value in parse_fields(payload) if number == 1]
    if not players:
        print("no fake players connected")
        return 0
    for player in players:
        print(describe_player(player))
    return 0


def request_body(sock, name):
    sock.sendall(frame(GET_BODY, field_string(1, name)))
    response = as_dict(read_frame(sock)[1])
    if response.get(1) == 1:
        print(describe_body(response[2]))
        return 0
    print(f"body failed: error={response.get(3)} {response.get(4, b'').decode()}")
    return 1


def request_inventory(sock, name):
    sock.sendall(frame(INVENTORY, field_string(1, name)))
    response = as_dict(read_frame(sock)[1])
    if response.get(1) == 1:
        print(describe_inventory(response[2]))
        return 0
    print(f"inventory failed: error={response.get(3)} {response.get(4, b'').decode()}")
    return 1


def request_equipment(sock, name):
    sock.sendall(frame(EQUIPMENT, field_string(1, name)))
    response = as_dict(read_frame(sock)[1])
    if response.get(1) == 1:
        print(describe_equipment(response[2]))
        return 0
    print(f"equipment failed: error={response.get(3)} {response.get(4, b'').decode()}")
    return 1


def parse_command(command, argv):
    """Return an action taking the connected socket, or None after printing usage."""
    if command == "spawn":
        parsed = parse_spawn_args(argv)
        if parsed is None:
            return None
        name, x, y, z = parsed
        return lambda sock: request_spawn(sock, name, x, y, z)
    if command == "remove":
        if len(argv) < 3:
            print("usage: remove <name>")
            return None
        name = argv[2]
        return lambda sock: request_remove(sock, name)
    if command == "list":
        return request_list
    if command == "inventory":
        if len(argv) < 3:
            print("usage: inventory <name>")
            return None
        name = argv[2]
        return lambda sock: request_inventory(sock, name)
    if command == "equipment":
        if len(argv) < 3:
            print("usage: equipment <name>")
            return None
        name = argv[2]
        return lambda sock: request_equipment(sock, name)
    if command == "body":
        if len(argv) < 3:
            print("usage: body <name>")
            return None
        name = argv[2]
        return lambda sock: request_body(sock, name)
    print(f"unknown command: {command}")
    return None


def run(argv):
    if len(argv) < 2:
        print(__doc__)
        return 2
    action = parse_command(argv[1], argv)
    if action is None:
        return 2
    with connect(TARGET) as sock:
        if not authenticate(sock):
            return 1
        return action(sock)


if __name__ == "__main__":
    try:
        sys.exit(run(sys.argv))
    except (OSError, EOFError) as error:
        print(f"error: {error}", file=sys.stderr)
        sys.exit(1)
