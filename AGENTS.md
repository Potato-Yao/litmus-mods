# AGENTS.md

## Project Overview

`litmus-mods` is the Minecraft server-side Gradle (Kotlin DSL) repository for the **Litmus** multi-agent system (paired with separate `litmus-rust` and `litmus-go` repositories in a multi-repo architecture).

Its primary component, **`litmus-server`** (renamed from `litmus-bridge`), is an embedded IPC, authentication, and world-bridging server running inside a Fabric Minecraft server:
- **Authentication & Session Control**: Verifies external engine connections (via `AuthPolicy` token handshakes) and manages active client sessions.
- **Unified Binary IPC**: Exposes a dual-mode Unix Domain Socket (UDS) / TCP server using a compact binary framing protocol with Protobuf payloads and optional LZ4 compression.
- **Shared World & Semantics Streaming**: Consolidates chunk sections, lighting, dynamic entities, and 1-byte block semantic masks into a single shared stream for external perception engines.
- **Bot Control Bridge**: Translates incoming 20Hz action frames into server-side fake-player actions (via Fabric Carpet) safely on the Minecraft server thread.

Future mods in this repository (`litmus-vitality`, `litmus-radio`, `litmus-siege`) are designed as standalone, reusable gameplay mods with zero hard dependency on `litmus-server`.

---

## Expected Repository Structure

Each mod in this repository follows a strict two-layer split between a **pure-Java, version-agnostic core** and a **thin platform/version adapter**:

```text
mods/
├── gradle/                     # Gradle wrapper and centralized version catalog (libs.versions.toml)
├── litmus-server/              # Embedded IPC, auth, and world-bridge mod
│   ├── core/                   # Pure Java (zero MC/Fabric dependencies)
│   │   ├── auth/               # Token verification, handshake, and session authorization
│   │   ├── net/                # UDS/TCP transport, binary framing, and LZ4 compression
│   │   ├── protocol/           # Generated Protobuf bindings (synced from shared litmus-proto schema)
│   │   └── spi/                # Version-agnostic interfaces implemented by platform adapters
│   └── fabric/                 # Thin Fabric adapter (currently targeting MC 1.19.x)
│       ├── adapter/            # Implementations of core SPIs (world, chunks, Carpet bots)
│       └── mixin/              # Minimal Mixins (e.g., skipping Mojang skin lookups for fake players)
│
├── litmus-vitality/            # [Planned] Stamina, profession multipliers, daytime rest (core/ + fabric/)
├── litmus-radio/               # [Planned] Local chat attenuation & radio relay blocks (core/ + fabric/)
└── litmus-siege/               # [Planned] Configurable horde director & block-breaking AI (core/ + fabric/)
```

> Shared `.proto` schemas live in the standalone `litmus-proto` repository (mounted as a Git submodule at `proto/` and resolved via `-PlitmusProtoDir` / `LITMUS_PROTO_DIR`, `proto/`, or the sibling `../litmus-proto` checkout), so Java, Rust, and Go stay in sync without coupling their Git histories or CI pipelines.

---

## Build & Verification

Run all commands from the `mods/` root using the Gradle Wrapper:

```bash
./gradlew :litmus-server:core:test     # Fast unit tests for pure-Java core (no MC startup)
./gradlew :litmus-server:fabric:build  # Compile, remap, and package the Fabric mod JAR
./gradlew :litmus-server:fabric:runServer
```

---

## Architectural Rules & Important Notes

1. **Keep `core` 100% Minecraft-Free and Version-Agnostic**
   - Never import `net.minecraft.*`, `net.fabricmc.*`, or Carpet classes inside any `core` module.
   - Protocol parsing, authentication, session state, and command queuing belong in `core`.
   - `fabric` must only translate between Minecraft's APIs and `core`'s SPI interfaces.

2. **Do Not Lock to a Single Minecraft Version**
   - Development starts on **MC 1.19.x** (Java 17), but the architecture targets seamless portability to 1.20.1 / 1.21.x.
   - Compile `core` against **Java 17** bytecode so it remains forward-compatible with newer JVMs (e.g., JDK 21).
   - Use **Mojang Official Mappings** (`officialMojangMappings()`) in `fabric` rather than Yarn to minimize symbol churn across MC releases.
   - Keep version pins centralized in `gradle/libs.versions.toml`.

3. **Minecraft Main-Thread Safety**
   - Netty/socket IO threads **must never** read or mutate Minecraft `ServerLevel`, chunks, entities, or inventories directly.
   - Enqueue inbound commands in `core` and drain them on the server tick via `ServerAdapter.executeOnServerThread(...)`.

4. **Authentication & Network Safety**
   - Enforce constant-time token verification (`AuthPolicy`) on connection handshake before accepting any world or bot commands—especially when listening on TCP.
   - Never commit real tokens or secrets; read tokens from environment variables or server config at runtime.

5. **Dependency & Packaging Hygiene**
   - Minecraft bundles Netty; **do not** `include` or shade conflicting Netty core libraries into the Fabric JAR.
   - Non-bundled runtime libraries required by `core` (such as `protobuf-java` and `lz4-java`) must be explicitly bundled in `fabric` via Loom's `include(...)`.

6. **Optional Mod Integration**
   - Gameplay mods (`litmus-vitality`, `litmus-radio`, `litmus-siege`) must never depend on `litmus-server`.
   - When `litmus-server` integrates with them, discover them optionally at runtime (e.g., `FabricLoader.getInstance().isModLoaded(...)`).
