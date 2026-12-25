# NatsuyumeEngine-Kotlin

Kotlin-first rewrite of **NatsuyumeEngine**, the local-first audio engine for Natsuyume.

## Status

**Milestone 2 — Engine Lifecycle & Configuration**

- Kotlin Multiplatform (`commonMain`, `jvmMain`) build foundation with Gradle (`8.13`) and version catalog (`gradle/libs.versions.toml`).
- Minimal engine identity and logging contract (`EngineInfo`, `EngineLogger`).
- Core contracts in `commonMain` (Milestone 1, unchanged):
  - `model/`: `TrackId`, `MediaLocation`, `PlaybackPosition`, `MediaDuration`, `TrackRef`, `Volume`.
  - `error/`: `EngineError`, `EngineResult`.
  - `state/`: `EngineLifecycleState`, `PlaybackState` (pure transition validators; `Ready` distinct from `Paused`, `Ready -> Paused` disallowed).
- Engine lifecycle & configuration (Milestone 2):
  - `model/EngineConfig.kt`: immutable platform-independent config (`initialVolume`, `logger`, `minimumLogLevel`).
  - `NatsuyumeEngine.kt`: directly constructible engine instance with synchronous, monitor-serialized `initialize()` and `shutdown()`, LIFO rollback/cleanup of attempted resources (including a failing resource), reentrancy rejection from resource callbacks, single cleanup ownership, permanent per-instance `Shutdown`, and idempotent repeated `shutdown()` calls that wait until teardown completes.
  - `internal/`: `EngineResource` and `expect`/`actual` `LifecycleMonitor` (JVM `synchronized`/`wait`/`notifyAll`).
  - Error & exception semantics: returned cleanup errors are logged (without interrupting remaining releases) and retained on direct `shutdown()`; thrown cleanup exceptions attach as suppressed exceptions (with self-suppression protection) and propagate when superseding returned errors or on direct `shutdown()`; logger failures never interrupt cleanup.
- CMake stub for the future JNI adapter (`native/CMakeLists.txt`).
- **Verification status:** Verified on Linux JVM (JDK 21, Gradle 8.13) with 36/36 tests passing across Milestone 0, 1, and 2 sequential and concurrency suites. Android API 25 runtime compatibility remains **unverified** (no Android NDK or `androidTarget()` configured yet), and no `libmpv`/JNI backend, playback orchestration, queues, persistence, SQLite, TagLib, or UI code is implemented yet.

## Legacy Reference

The legacy C++ implementation lives in the parent repository (`../core/`, `../android/`, `../build-desktop/`) and is kept strictly as a historical reference.

## Documentation

- [ARCHITECTURE.md](ARCHITECTURE.md) — Module boundaries, source sets, and Android API 25 compatibility analysis.
- [DEVELOPMENT.md](DEVELOPMENT.md) — Prerequisites, build commands, and test commands.
- [AGENTS.md](AGENTS.md) — Development rules for this rewrite.
