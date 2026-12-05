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

The schema lives in
[`core/src/main/proto/litmus/server/v1/server.proto`](core/src/main/proto/litmus/server/v1/server.proto).

`SpawnFakePlayerRequest` fields: `name`, `x`, `y`, `z`, `yaw`, `pitch`, `dimension`
(default `minecraft:overworld`), `game_mode` (`survival`/`creative`/`adventure`/
`spectator`, default `survival`), `flying`.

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

## Error codes

`ERROR_CODE_UNAUTHORIZED`, `ERROR_CODE_INVALID_REQUEST`, `ERROR_CODE_INVALID_NAME`,
`ERROR_CODE_NAME_TAKEN`, `ERROR_CODE_PLAYER_NOT_FOUND`,
`ERROR_CODE_UNKNOWN_DIMENSION`, `ERROR_CODE_INVALID_GAME_MODE`,
`ERROR_CODE_CARPET_MISSING`, `ERROR_CODE_TIMEOUT`, `ERROR_CODE_SERVER_NOT_READY`,
`ERROR_CODE_INTERNAL`. `ERROR_CODE_UNSPECIFIED` means success.
