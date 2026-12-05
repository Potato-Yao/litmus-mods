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

> Shared `.proto` schemas are maintained independently of the three language repositories (`litmus-mods`, `litmus-rust`, `litmus-go`)—via a shared `litmus-proto` repo/submodule or synced `proto/` directory—so Java, Rust, and Go stay in sync without coupling their Git histories or CI pipelines.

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

---

## Agent Delegation

**DO NOT USE SUBAGENTS.** Do not spawn, delegate to, request work from, or otherwise use sub-agents for any task. Handle all planning, implementation, testing, and review directly in the primary agent.

---

## Development Workflow

Use this workflow for every request unless the user explicitly requests a different process. Before starting any work, give the user a concise plan in advance, regardless of how small or straightforward the request appears. The plan is a communication requirement, not a separate approval gate for trivial work.

### Planning

- Before implementation, investigation, or read-only analysis begins, state your understanding of the user's intent, the intended scope and actions, and how the result will be verified. The plan must be specific enough for the user to catch a misunderstanding or wrong assumption before work starts.
- Send the plan before the first action. For small tasks the plan may be short, but it must still be explicit; do not replace it with a task checklist.

### Design approval

- For substantial features, structural refactors, or ambiguous behavior, inspect the relevant code first, then present a concise design proposal before editing implementation code. Wait for the user's approval unless the design is already approved in the conversation.
- Include intended behavior and concrete acceptance examples, relevant edge cases, proposed ownership and interfaces, key assumptions, the main alternative and tradeoff, and how correctness will be verified. Identify decisions that require user judgment; do not substitute a long task list for design reasoning.
- Treat the user's implementation suggestions as proposals to evaluate. Explain material problems and recommend a better approach before implementation.
- Small, clear fixes that preserve the existing design may proceed directly after the required plan has been communicated.
- When a design has consequential uncertainty, propose the smallest working end-to-end slice and an early review checkpoint as part of the design. Only pause at that checkpoint if it was agreed with the user.

### Autonomous implementation

- After design approval, carry the agreed scope through implementation, verification, review, and fixes. Manage stages internally; report progress without requesting approval at each stage. Approval continues across turns.
- Choose routine implementation details, follow existing conventions, and fix failures within scope without asking the user to supervise each step.
- Pause before a material departure from approved behavior or architecture, substantial scope expansion, a new production dependency, an unapproved public API compatibility break, or an unresolved product, permission, or data ownership decision with materially different outcomes. Explain the issue and recommend a concrete choice. Continue independent work that does not depend on the answer.
- A dependency, API change, or other decision explicitly included in the approved design does not need approval again.
- Keep changes focused and reviewable. For long tasks, keep a concise task-specific execution note in the affected project's documentation with approved scope, decisions, progress, and verification evidence. Do not create process files for small tasks or include secrets or sensitive data in these notes.

### Verification and review

- Run the affected project's required checks and meaningful behavior tests. Verify acceptance examples and relevant failure paths; passing tests alone does not establish that the design or requirements are correct.
- For substantial code changes, perform a separate self-review pass after implementation and disclose that the review was self-review.
- Investigate findings, fix valid issues within scope, and rerun affected checks. Do not expand the task to address unrelated findings; report those separately.
- Hand back a concise summary of behavior changes, consequential decisions and code locations needing human attention, checks actually run and their results, deviations from the design, and remaining concerns or unverified behavior.
- After all work is complete, include in the final response an implementation structure overview listing affected files or modules and their responsibilities, followed by an explanation of the logic of each key function or code path changed, including inputs, outputs, control flow, and important failure handling. For documentation-only work, list the changed sections and the purpose of each rule instead.
- In the final summary, list every commit created during the task with its repository, short commit hash, commit subject, and number of files changed. Also report any remaining uncommitted task changes for the user's final review. If no commits were created, state that explicitly. Do not equate self-review or a local commit with human approval to merge, publish, or deploy.

---

## Version Control

- Do not use `git worktree` or create agent worktrees. Use a regular branch in the existing checkout when isolation is needed; normal Git branches are sufficient.
- Local commits are authorized during implementation of approved work and small, clear fixes. Commit when a coherent part of the functionality, milestone, or stage is complete; do not wait for approval at each commit. A user request to leave changes uncommitted overrides this default.
- Multiple commits per task are allowed and encouraged when the task contains separable changes. Each commit must do one thing: contain one focused, coherent, reviewable change. Do not combine unrelated fixes, features, or refactors in a single commit.
- A commit must not change more than 7 files. If a coherent change would exceed that limit, split it into sequential, independently reviewable commits by responsibility. Keep each implementation with its relevant tests and required documentation rather than separating them into artificial commits.
- Plan commit boundaries around those focused changes. Keep each change's implementation, related tests, and required documentation together. Do not split a change into commits that cannot stand on their own, create a commit for every internal step, or commit knowingly broken intermediate code just to mark a stage complete.
- Before each commit, review the intended diff and run checks appropriate to that milestone. Fix failures introduced by the change first. If required verification cannot run, report the limitation and leave that milestone uncommitted rather than implying that it passed. Complete project-required checks before handoff.
- Use a simple lowercase English verb followed by a brief, concrete description of the change for commit subjects. Prefer verbs such as `add`, `remove`, `fix`, `modify`, `make`, or `update`. Use imperative wording, sentence case is not needed, and omit the trailing period. Do not add type/scope prefixes such as `feat:`, `fix(api):`, or `docs:`. Describe the change rather than the workflow; avoid generic subjects such as `finish stage 2`.
- Inspect staged and unstaged changes before starting and before committing. Stage only changes belonging to the current task; never include unrelated or pre-existing user changes without explicit authorization. If changes overlap and cannot be safely separated, leave them uncommitted and explain why.
- Preserve the user's staged and unstaged work; do not discard, revert, or stash it. Do not amend existing commits, rewrite history, push, or merge unless the user explicitly authorizes the action. Use follow-up commits for later fixes.
- When working across separate Git repositories in the workspace, make commits in each affected repository and report their hashes separately; do not initialize a repository in the workspace root merely to create a checkpoint.
