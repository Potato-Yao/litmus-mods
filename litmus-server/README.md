# litmus-server

Embedded IPC bridge for the Litmus multi-agent stack. It exposes a small binary
control protocol over a **Unix domain socket** and, optionally, **TCP**, and drives
[Carpet](https://github.com/gnembon/fabric-carpet) fake players on behalf of external
engines.

v1 scope: authentication, fake player spawn/remove/list. World streaming and 20 Hz
action frames are not implemented yet.

## Building and testing

```bash
./gradlew :litmus-server:core:test     # pure-Java core, no Minecraft needed
./gradlew :litmus-server:fabric:build  # remapped Fabric mod jar
./gradlew :litmus-server:fabric:runServer
```

The `core` module is Minecraft-free; `fabric` is the only place that touches
Minecraft or Carpet classes.

## Manual check with a Minecraft client

The mod is server-side only, so an unmodded client works. The dev run directory
(`litmus-server/fabric/run/`) needs `eula=true` once; setting `online-mode=false`
there lets any client join without a Microsoft account.

```bash
# terminal 1 - start the dev server with both IPC listeners enabled
LITMUS_AUTH_TOKEN=test-token LITMUS_TCP_PORT=25599 \
  ./gradlew :litmus-server:fabric:runServer

# terminal 2 - spawn a fake player using your own F3 coordinates
LITMUS_AUTH_TOKEN=test-token uv run litmus-server/tools/litmus-ctl.py \
  spawn litmus_bot1 0 -60 0
```

Join `localhost:25565` from a Minecraft 1.19.4 client. The bot appears in the tab
list and stands where you spawned it; `list` and `remove` work the same way:

```bash
LITMUS_AUTH_TOKEN=test-token uv run litmus-server/tools/litmus-ctl.py list
LITMUS_AUTH_TOKEN=test-token uv run litmus-server/tools/litmus-ctl.py body litmus_bot1
LITMUS_AUTH_TOKEN=test-token uv run litmus-server/tools/litmus-ctl.py inventory litmus_bot1
LITMUS_AUTH_TOKEN=test-token uv run litmus-server/tools/litmus-ctl.py equipment litmus_bot1
LITMUS_AUTH_TOKEN=test-token uv run litmus-server/tools/litmus-ctl.py remove litmus_bot1
```

`litmus-ctl.py` speaks the frame protocol directly and has no third-party
dependencies. Its interpreter is declared with [PEP 723](https://peps.python.org/pep-0723/)
inline metadata and pinned by `litmus-ctl.py.lock`, so `uv run` creates and reuses the
environment for you. It also decodes compressed replies, which makes it a
cross-language check of the wire format. Plain `python3` still works when `uv` is not
installed.

## Configuration

Read from the environment at server start:

| Variable | Default | Meaning |
| --- | --- | --- |
| `LITMUS_AUTH_TOKEN` | `dev-token-change-me` (warns) | Shared token every client must present. **Always set this in production.** |
| `LITMUS_UDS_PATH` | `$XDG_RUNTIME_DIR/litmus/litmus-server.sock`, else `<game dir>/litmus-server.sock` | Unix socket path. |
| `LITMUS_TCP_PORT` | unset | Enables the TCP listener on this port. |
| `LITMUS_TCP_BIND` | `127.0.0.1` | TCP bind address. |

The socket is created with `0600` permissions. TCP is **plaintext** and only
authenticated by the bearer token, so bind it to loopback or a private/VPN
interface — never to a public address.

Carpet is optional at runtime. Without it the mod still loads and every spawn or
remove request fails with `ERROR_CODE_CARPET_MISSING`.

## Wire format

Every message is one frame:

```text
+----------+---------+-------+-------+---------+----------------+
| 'L' 'M'  | version | flags | type  | length  | payload        |
| 2 bytes  | u8 = 1  | u8    | u8    | u32 LE  | length bytes   |
+----------+---------+-------+-------+---------+----------------+
```

- `length` is the payload size, at most 1 MiB.
- Flag bit 0 (`0x01`) marks an LZ4 payload. Compressed payloads are
  `[u32 LE decompressed length][LZ4 block]`, so non-Java peers do not need
  `lz4-java`'s private stream framing. The server compresses replies of 256 bytes or
  more when that makes them smaller.
- Any other flag bit, a bad magic, an unknown version, or an oversized length is a
  protocol violation and the connection is closed.

### Message types

| Type | Direction | Payload |
| --- | --- | --- |
| `0x01` | client → server | `ClientHello{auth_token}` |
| `0x02` | server → client | `ServerHello{ok, protocol_version, error, message}` |
| `0x10` | client → server | `SpawnFakePlayerRequest` |
| `0x11` | server → client | `SpawnFakePlayerResponse{ok, player, error, message}` |
| `0x12` | client → server | `RemoveFakePlayerRequest{name}` |
| `0x13` | server → client | `RemoveFakePlayerResponse{ok, error, message}` |
| `0x14` | client → server | `ListFakePlayersRequest{}` |
| `0x15` | server → client | `ListFakePlayersResponse{players[], error, message}` |
| `0x16` | client → server | `GetFakePlayerBodyRequest{name}` |
| `0x17` | server → client | `GetFakePlayerBodyResponse{ok, body, error, message}` |
| `0x18` | client → server | `GetFakePlayerInventoryRequest{name}` |
| `0x19` | server → client | `GetFakePlayerInventoryResponse{ok, inventory, error, message}` |
| `0x1A` | client → server | `GetFakePlayerEquipmentRequest{name}` |
| `0x1B` | server → client | `GetFakePlayerEquipmentResponse{ok, equipment, error, message}` |

The schema lives in the standalone `litmus-proto` repository
(`litmus/server/v1/server.proto`), resolved from `LITMUS_PROTO_DIR` /
`-PlitmusProtoDir`, `litmus-server/proto` (if mounted as a submodule), or the
sibling `../litmus-proto` checkout.

`SpawnFakePlayerRequest` fields: `name`, `x`, `y`, `z`, `yaw`, `pitch`, `dimension`
(default `minecraft:overworld`), `game_mode` (`survival`/`creative`/`adventure`/
`spectator`, default `survival`), `flying`.

`FakePlayerBody` answers `GET_FAKE_PLAYER_BODY` with the same fields for one connected
bot, plus live state: `health`, `food_level` (0-20) and `air` (remaining breath in
ticks; 300 when full). Position, rotation, game mode, flying and vitals are read from
the entity at query time, so they reflect hits, drowning and movement. A name that is
not a connected fake player yields `ERROR_CODE_PLAYER_NOT_FOUND`.

### Inventory layout

`FakePlayerInventory` (type `0x19`) is ordered for consumers that only care about the
first row:

1. `off_hand` — the left-hand item. Always present, empty or not.
2. `hotbar` — exactly 9 entries in slot order. An empty slot is still encoded as an
   empty `ItemStack`, so the number and order of prefix entries never change.
3. `others` — only the non-empty items of slots 9-35, each with its `slot` index.

The first two sections are a fixed prefix: a consumer can read the off hand and the
nine hotbar slots and stop, without scanning the remainder. Only `others` is compacted.
The main-hand item is not a separate entry because it is the selected hotbar slot.

`ItemStack` carries `item_id` (empty for an empty slot), `count`, `damage` and
`max_damage`. Remaining durability is `max_damage - damage`; `max_damage == 0` means the
item does not wear out.

`FakePlayerEquipment` (type `0x1B`) reports worn armour as `head`, `chest`, `legs` and
`feet`. All four are always present and use an empty `ItemStack` when nothing is worn.

### Session rules

1. The first frame **must** be `CLIENT_HELLO`, within the handshake timeout (5 s).
2. A bad token gets `SERVER_HELLO{ok=false, error=ERROR_CODE_UNAUTHORIZED}` and the
   connection is closed before any command runs.
3. Commands run only after a successful handshake. A client that sends a command
   first, or repeats the handshake, is disconnected.
4. Command failures are reported in the response's `error` field; the connection
   stays open.

Names must match `[A-Za-z0-9_]{1,16}`. A name already connected to the server is
rejected with `ERROR_CODE_NAME_TAKEN`.

## Behaviour notes

- Every fake player operation is marshalled onto the Minecraft server thread and
  awaited with a timeout; a stalled server thread yields `ERROR_CODE_TIMEOUT`.
- `stop()` closes listeners and sessions but leaves fake players connected, so
  Carpet's own persistence rules decide their fate across restarts.
- Removing a fake player disconnects it with `removed by litmus-server`.
- Carpet resolves the requested name through the server profile cache. A name owned
  by a real Mojang account resolves to that account: the reply then reports its
  canonical capitalisation, a random (v4) UUID and its skin. Unclaimed names keep the
  exact spelling and get an offline (v3) UUID. Prefer clearly unclaimed names such as
  `litmus_bot1` for reproducible bots.
- `remove` matches names case-insensitively, and the spawn reply always reports the
  name the server actually used.

## Error codes

`ERROR_CODE_UNAUTHORIZED`, `ERROR_CODE_INVALID_REQUEST`, `ERROR_CODE_INVALID_NAME`,
`ERROR_CODE_NAME_TAKEN`, `ERROR_CODE_PLAYER_NOT_FOUND`,
`ERROR_CODE_UNKNOWN_DIMENSION`, `ERROR_CODE_INVALID_GAME_MODE`,
`ERROR_CODE_CARPET_MISSING`, `ERROR_CODE_TIMEOUT`, `ERROR_CODE_SERVER_NOT_READY`,
`ERROR_CODE_INTERNAL`. `ERROR_CODE_UNSPECIFIED` means success.
