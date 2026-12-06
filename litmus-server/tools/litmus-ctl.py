#!/usr/bin/env -S uv run --script
# /// script
# requires-python = ">=3.11"
# dependencies = [
#   "protobuf>=5.28.0",
#   "lz4>=4.3.3",
#   "grpcio-tools>=1.66.0",
# ]
# ///
"""Reusable uv-managed CLI tool for testing and controlling litmus-server over UDS."""

from __future__ import annotations

import argparse
import os
import socket
import struct
import sys
import tempfile
from pathlib import Path

import lz4.block

HEADER = struct.Struct("<IHBBI")  # payload_len, msg_type, flags, version, seq_id
PROTOCOL_VERSION = 1

FLAG_LZ4 = 0x01
FLAG_IS_RESPONSE = 0x02
FLAG_IS_ERROR = 0x04

MSG_AUTH_REQ = 0x0001
MSG_AUTH_OK = 0x0002
MSG_ERROR = 0x0003
MSG_SERVER_SHUTDOWN = 0x0004
MSG_TICK_CONTROL_REQ = 0x0005
MSG_TICK_CONTROL_RESP = 0x0006
MSG_BOT_SPAWN = 0x0010
MSG_BOT_DESPAWN = 0x0011
MSG_BOT_LIST = 0x0012
MSG_SET_OBS_PROFILE = 0x0013
MSG_BOT_ACTION_FRAME = 0x0020
MSG_BOT_TICK_STATE = 0x0030
MSG_PALETTE_SYNC = 0x0031
MSG_CHUNK_SECTION_DATA = 0x0032
MSG_BLOCK_DELTA_BATCH = 0x0033
MSG_ENTITY_SNAPSHOT = 0x0034
MSG_BOT_EVENT_BATCH = 0x0035


def resolve_proto_root() -> Path:
    """Locates the litmus-proto root directory."""
    explicit = os.environ.get("LITMUS_PROTO_DIR", "").strip()
    if explicit:
        candidates = [Path(explicit).expanduser().resolve()]
    else:
        repo_root = Path(__file__).resolve().parents[2]
        candidates = [
            repo_root / "litmus-server" / "proto",
            repo_root.parent / "litmus-proto",
        ]

    for candidate in candidates:
        if (candidate / "litmus" / "server" / "v1" / "server.proto").is_file():
            return candidate

    checked = ", ".join(str(c) for c in candidates)
    raise FileNotFoundError(
        f"Could not find litmus/server/v1/server.proto. Checked: {checked}. "
        "Clone litmus-proto next to mods, mount it at litmus-server/proto, or set LITMUS_PROTO_DIR."
    )


def load_proto_module():
    """Compiles server.proto into a temp cache if needed and returns server_pb2."""
    proto_root = resolve_proto_root()
    proto_file = proto_root / "litmus" / "server" / "v1" / "server.proto"

    out_dir = Path(tempfile.gettempdir()) / "litmus_ctl_proto"
    pb_file = out_dir / "litmus" / "server" / "v1" / "server_pb2.py"
    if not pb_file.exists() or proto_file.stat().st_mtime > pb_file.stat().st_mtime:
        out_dir.mkdir(parents=True, exist_ok=True)
        from grpc_tools import protoc

        rc = protoc.main([
            "protoc",
            f"-I{proto_root}",
            f"--python_out={out_dir}",
            str(proto_file),
        ])
        if rc != 0:
            raise RuntimeError(f"protoc failed with exit code {rc}")

    sys.path.insert(0, str(out_dir))
    from litmus.server.v1 import server_pb2

    return server_pb2


class LitmusClient:
    """Thin binary-framed UDS client for litmus-server."""

    def __init__(self, sock_path: str, pb) -> None:
        self.pb = pb
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.connect(sock_path)
        self._seq = 1

    def __enter__(self) -> LitmusClient:
        return self

    def __exit__(self, *args) -> None:
        self.sock.close()

    def next_seq(self) -> int:
        seq = self._seq
        self._seq += 1
        return seq

    def send(self, msg_type: int, message, seq_id: int | None = None) -> int:
        seq = seq_id if seq_id is not None else self.next_seq()
        payload = message.SerializeToString()
        hdr = HEADER.pack(len(payload), msg_type, 0, PROTOCOL_VERSION, seq)
        self.sock.sendall(hdr + payload)
        return seq

    def recv(self) -> tuple[int, int, int, bytes]:
        raw_hdr = self._recv_exact(HEADER.size)
        length, msg_type, flags, version, seq_id = HEADER.unpack(raw_hdr)
        if version != PROTOCOL_VERSION:
            raise RuntimeError(f"Unexpected protocol version {version}")
        payload = self._recv_exact(length)
        if flags & FLAG_LZ4:
            uncompressed_len = struct.unpack("<I", payload[:4])[0]
            payload = lz4.block.decompress(payload[4:], uncompressed_size=uncompressed_len)
        return msg_type, flags, seq_id, payload

    def authenticate(self, token: str, client_name: str = "litmus-ctl") -> tuple[object, object]:
        seq = self.send(
            MSG_AUTH_REQ,
            self.pb.AuthRequest(
                protocol_version=PROTOCOL_VERSION,
                token=token,
                supports_lz4=True,
                client_name=client_name,
            ),
        )
        msg_type, _, rseq, payload = self.recv()
        if msg_type == MSG_ERROR:
            err = self.pb.ErrorPayload()
            err.ParseFromString(payload)
            raise RuntimeError(f"Auth failed ({err.code}): {err.message}")
        if msg_type != MSG_AUTH_OK or rseq != seq:
            raise RuntimeError(f"Expected AUTH_OK, got 0x{msg_type:04x}")

        auth_ok = self.pb.AuthResponse()
        auth_ok.ParseFromString(payload)

        msg_type, _, _, pal_payload = self.recv()
        palette = self.pb.PaletteSync()
        if msg_type == MSG_PALETTE_SYNC:
            palette.ParseFromString(pal_payload)
        return auth_ok, palette

    def wait_for_reply(self, expected_type: int, seq_id: int) -> bytes:
        while True:
            msg_type, _, rseq, payload = self.recv()
            if msg_type == MSG_ERROR and rseq == seq_id:
                err = self.pb.ErrorPayload()
                err.ParseFromString(payload)
                raise RuntimeError(f"Server error ({err.code}): {err.message}")
            if msg_type == expected_type and rseq == seq_id:
                return payload

    def _recv_exact(self, n: int) -> bytes:
        buf = bytearray()
        while len(buf) < n:
            chunk = self.sock.recv(n - len(buf))
            if not chunk:
                raise EOFError("UDS connection closed")
            buf.extend(chunk)
        return bytes(buf)


def cmd_smoke(client: LitmusClient, args: argparse.Namespace) -> None:
    pb = client.pb
    auth_ok, palette = client.authenticate(args.token, "litmus-ctl-smoke")
    print(f"AUTH_OK mc={auth_ok.mc_version} tps={auth_ok.tps_target} dims={list(auth_ok.dimensions)}")
    print(f"PALETTE_SYNC states={len(palette.entries)} hash={palette.palette_hash}")

    seq = client.send(
        MSG_BOT_SPAWN,
        pb.BotSpawnRequest(
            name=args.name,
            dimension=args.dim,
            x=args.x,
            y=args.y,
            z=args.z,
            gamemode=pb.GAME_MODE_SURVIVAL,
        ),
    )
    spawn = pb.BotSpawnResponse()
    spawn.ParseFromString(client.wait_for_reply(MSG_BOT_SPAWN, seq))
    print(f"BOT_SPAWN id={spawn.bot_id} uuid={spawn.uuid} pos=({spawn.x:.2f}, {spawn.y:.2f}, {spawn.z:.2f})")

    client.send(
        MSG_BOT_ACTION_FRAME,
        pb.BotActionFrame(
            bot_id=spawn.bot_id,
            has_movement=True,
            forward=1.0,
            sprint=True,
            jump=True,
        ),
    )

    seen = 0
    while seen < args.ticks:
        msg_type, _, _, payload = client.recv()
        if msg_type == MSG_BOT_TICK_STATE:
            st = pb.BotTickState()
            st.ParseFromString(payload)
            print(
                f"tick={st.server_tick} pos=({st.x:.2f}, {st.y:.2f}, {st.z:.2f}) "
                f"hp={st.health:.1f} ground={st.on_ground}"
            )
            seen += 1

    dseq = client.send(MSG_BOT_DESPAWN, pb.BotDespawnRequest(bot_id=spawn.bot_id, reason="smoke done"))
    despawn = pb.BotDespawnResponse()
    despawn.ParseFromString(client.wait_for_reply(MSG_BOT_DESPAWN, dseq))
    print(f"BOT_DESPAWN id={despawn.bot_id} removed={despawn.removed}")


def cmd_spawn(client: LitmusClient, args: argparse.Namespace) -> None:
    pb = client.pb
    client.authenticate(args.token)
    seq = client.send(
        MSG_BOT_SPAWN,
        pb.BotSpawnRequest(
            name=args.name,
            dimension=args.dim,
            x=args.x,
            y=args.y,
            z=args.z,
            flying=args.flying,
        ),
    )
    resp = pb.BotSpawnResponse()
    resp.ParseFromString(client.wait_for_reply(MSG_BOT_SPAWN, seq))
    print(f"Spawned bot_id={resp.bot_id} name={resp.name} uuid={resp.uuid}")


def cmd_list(client: LitmusClient, args: argparse.Namespace) -> None:
    pb = client.pb
    client.authenticate(args.token)
    seq = client.send(MSG_BOT_LIST, pb.BotListRequest())
    resp = pb.BotListResponse()
    resp.ParseFromString(client.wait_for_reply(MSG_BOT_LIST, seq))
    if not resp.bots:
        print("No active bots.")
        return
    for bot in resp.bots:
        print(
            f"id={bot.bot_id} name={bot.name} dim={bot.dimension} "
            f"pos=({bot.x:.2f}, {bot.y:.2f}, {bot.z:.2f}) alive={bot.alive}"
        )


def cmd_despawn(client: LitmusClient, args: argparse.Namespace) -> None:
    pb = client.pb
    client.authenticate(args.token)
    seq = client.send(MSG_BOT_DESPAWN, pb.BotDespawnRequest(bot_id=args.bot_id, reason="litmus-ctl"))
    resp = pb.BotDespawnResponse()
    resp.ParseFromString(client.wait_for_reply(MSG_BOT_DESPAWN, seq))
    print(f"bot_id={resp.bot_id} removed={resp.removed}")


def cmd_watch(client: LitmusClient, args: argparse.Namespace) -> None:
    pb = client.pb
    auth_ok, _ = client.authenticate(args.token, "litmus-ctl-watch")
    print(f"Connected to {auth_ok.mc_version}; watching stream (Ctrl+C to stop)...")
    while True:
        msg_type, _, seq, payload = client.recv()
        if msg_type == MSG_BOT_TICK_STATE:
            st = pb.BotTickState()
            st.ParseFromString(payload)
            print(f"[TICK] bot={st.bot_id} t={st.server_tick} pos=({st.x:.2f},{st.y:.2f},{st.z:.2f}) hp={st.health}")
        elif msg_type == MSG_BLOCK_DELTA_BATCH:
            bd = pb.BlockDeltaBatch()
            bd.ParseFromString(payload)
            print(f"[DELTA] dim={bd.dimension} count={len(bd.deltas)}")
        elif msg_type == MSG_BOT_EVENT_BATCH:
            ev = pb.BotEventBatch()
            ev.ParseFromString(payload)
            print(f"[EVENT] bot={ev.bot_id} count={len(ev.events)}")
        elif msg_type == MSG_SERVER_SHUTDOWN:
            print("[SHUTDOWN]")
            break


def build_parser() -> argparse.ArgumentParser:
    default_sock = os.environ.get(
        "LITMUS_SOCKET_PATH",
        str(Path(__file__).resolve().parents[1] / "fabric" / "run" / "litmus.sock"),
    )
    parser = argparse.ArgumentParser(description="CLI tool for litmus-server UDS IPC")
    parser.add_argument("--socket", default=default_sock, help="Path to litmus.sock")
    parser.add_argument(
        "--token",
        default=os.environ.get("LITMUS_AUTH_TOKEN", ""),
        help="Auth token (defaults to LITMUS_AUTH_TOKEN)",
    )

    sub = parser.add_subparsers(dest="command", required=True)

    p_smoke = sub.add_parser("smoke", help="Authenticate, spawn, move/jump, read ticks, despawn")
    p_smoke.add_argument("--name", default="litmus_bot")
    p_smoke.add_argument("--dim", default="minecraft:overworld")
    p_smoke.add_argument("--x", type=float, default=0.0)
    p_smoke.add_argument("--y", type=float, default=80.0)
    p_smoke.add_argument("--z", type=float, default=0.0)
    p_smoke.add_argument("--ticks", type=int, default=10)
    p_smoke.set_defaults(func=cmd_smoke)

    p_spawn = sub.add_parser("spawn", help="Spawn a fake player")
    p_spawn.add_argument("--name", required=True)
    p_spawn.add_argument("--dim", default="minecraft:overworld")
    p_spawn.add_argument("--x", type=float, default=0.0)
    p_spawn.add_argument("--y", type=float, default=80.0)
    p_spawn.add_argument("--z", type=float, default=0.0)
    p_spawn.add_argument("--flying", action="store_true")
    p_spawn.set_defaults(func=cmd_spawn)

    p_list = sub.add_parser("list", help="List active fake players")
    p_list.set_defaults(func=cmd_list)

    p_despawn = sub.add_parser("despawn", help="Despawn a fake player by bot_id")
    p_despawn.add_argument("bot_id", type=int)
    p_despawn.set_defaults(func=cmd_despawn)

    p_watch = sub.add_parser("watch", help="Watch incoming UDS telemetry frames")
    p_watch.set_defaults(func=cmd_watch)

    return parser


def main() -> int:
    parser = build_parser()
    args = parser.parse_args()
    if not args.token:
        parser.error("Auth token required via --token or LITMUS_AUTH_TOKEN")

    pb = load_proto_module()
    with LitmusClient(args.socket, pb) as client:
        args.func(client, args)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
