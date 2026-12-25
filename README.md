# NatsuyumeEngine-Kotlin

Kotlin-first rewrite of **NatsuyumeEngine**, the local-first audio engine for Natsuyume.

## Status

**Milestone 1 — Core Types, Errors, and States**

- Kotlin Multiplatform (`commonMain`, `jvmMain`) build foundation with Gradle and version catalog (`gradle/libs.versions.toml`).
- Minimal engine identity and logging contract (`EngineInfo`, `EngineLogger`).
- Core contracts in `commonMain`:
  - `model/`: `TrackId`, `MediaLocation`, `PlaybackPosition`, `MediaDuration`, `TrackRef`, `Volume`.
  - `error/`: `EngineError`, `EngineResult`.
  - `state/`: `EngineLifecycleState`, `PlaybackState` (pure transition validators; `Ready` distinct from `Paused`, `Ready -> Paused` disallowed).
- CMake stub for the future JNI adapter (`native/CMakeLists.txt`).
- No playback orchestration, queue management, JNI/`libmpv` bindings, SQLite, or TagLib dependencies are implemented yet.

## Legacy Reference

The legacy C++ implementation lives in the parent repository (`../core/`, `../android/`, `../build-desktop/`) and is kept strictly as a historical reference.

## Documentation

- [ARCHITECTURE.md](ARCHITECTURE.md) — Module boundaries, source sets, and Android API 25 compatibility analysis.
- [DEVELOPMENT.md](DEVELOPMENT.md) — Prerequisites, build commands, and test commands.
- [AGENTS.md](AGENTS.md) — Development rules for this rewrite.
