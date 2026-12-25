# NatsuyumeEngine-Kotlin

Kotlin-first rewrite of **NatsuyumeEngine**, the local-first audio engine for Natsuyume.

## Status

**Milestone 4 — Playback State and Snapshots (Linux JVM)**

- Kotlin Multiplatform (`commonMain`, `jvmMain`) build foundation with Gradle (`8.13`) and version catalog (`gradle/libs.versions.toml`).
- Minimal engine identity and logging contract (`EngineInfo`, `EngineLogger`).
- Core contracts in `commonMain` (Milestone 1, unchanged):
  - `model/`: `TrackId`, `MediaLocation`, `PlaybackPosition`, `MediaDuration`, `TrackRef`, `Volume`.
  - `error/`: `EngineError`, `EngineResult`.
  - `state/`: `EngineLifecycleState`, `PlaybackState` (pure transition validators; `Ready` distinct from `Paused`, `Ready -> Paused` disallowed).
- Engine lifecycle & configuration (Milestone 2, preserved):
  - `model/EngineConfig.kt`: immutable platform-independent config (`initialVolume`, `logger`, `minimumLogLevel`).
  - `NatsuyumeEngine.kt`: directly constructible engine instance with synchronous, monitor-serialized `initialize()` and `shutdown()`, LIFO rollback/cleanup of attempted resources (including a failing resource), reentrancy rejection from resource callbacks, single cleanup ownership, permanent per-instance `Shutdown`, and idempotent repeated `shutdown()` calls that wait until teardown completes.
  - `internal/`: `EngineResource` and `expect`/`actual` `LifecycleMonitor` (JVM `synchronized`/`wait`/`notifyAll`).
  - Error & exception semantics: returned cleanup errors are logged (without interrupting remaining releases) and retained on direct `shutdown()`; thrown cleanup exceptions attach as suppressed exceptions (with self-suppression protection) and propagate when superseding returned errors or on direct `shutdown()`; logger failures never interrupt cleanup.
- Playback backend bootstrap (Milestone 3, preserved — Stable within Linux JVM scope):
  - Public `NatsuyumeEngine(config)` constructs one `LibmpvBackendResource` via `createDefaultEngineResources(config)` without eagerly loading native code.
  - `commonMain/internal/`: `MpvBootstrapSession`, `LibmpvBackendResource`, locale-independent `formatMpvVolume()`, strict ASCII validation (`validateAsciiOptionString()`), and `isCompatibleLcNumeric()`. No raw native pointers escape into `commonMain` or public APIs.
  - `jvmMain/internal/`: `MpvNativeBridge` (`System.loadLibrary("natsuyume_jni")`) and `JvmMpvBootstrapSession` owning at most one private `mpv_handle*` cleared before `mpv_terminate_destroy()`.
  - `native/`: CMake-built C++17 shared library (`libnatsuyume_jni.so`) exposing only `JNI_OnLoad`, using `RegisterNatives` (`JNI_VERSION_1_6`) with `javap`-verified descriptors, `static_assert(sizeof(Fn) == sizeof(void*))` in `toFnPtr()`, `PkgConfig` (`mpv`), `mpv_set_option_string()`, atomic `nativeCreate([I)J` failure-status reporting (`CREATE_OK`, `CREATE_ERROR_LOCALE`, `CREATE_ERROR_MPV_NULL`), zero native threads, zero callbacks, and **no `setlocale()` mutation**.
  - **Host locale requirement (accepted architectural restriction):** On Linux JVM, the host process must launch with `LC_NUMERIC=C` (or `POSIX`). Thread-local `newlocale()`/`uselocale()` does not satisfy `libmpv` 2.6.0 (`mpv_create()` still fails and `libmpv` creates background threads via `pthread_create`). Incompatible locales return `EngineError.Initialization`. Setting `LC_NUMERIC=C` preserves Java's `Locale.getDefault()`.
  - Bootstrap options (set via `mpv_set_option_string()` before `mpv_initialize()`): `vo=null`, `vid=no`, `audio-display=no`, and `volume=<0..100>` converted from `EngineConfig.initialVolume`.
- Playback state and snapshots (Milestone 4):
  - `state/PlaybackSnapshot.kt`: immutable `data class` containing `lifecycleState` and `playbackState` only (no redundant track, position, duration, volume, or generation fields).
  - `internal/PlaybackStateStore.kt`: single authoritative owner of `playbackState`, session generation tokens (`Long`), and versioned snapshot publication (`VersionedSnapshot` + `MutableStateFlow.compareAndSet` loop executed strictly outside `NatsuyumeEngine.monitor`).
  - `NatsuyumeEngine.state` remains the sole authoritative `EngineLifecycleState`; `NatsuyumeEngine.playbackSnapshot` exposes a read-only `StateFlow<PlaybackSnapshot>` through an internal adapter (`@OptIn(ExperimentalForInheritanceCoroutinesApi::class)` scoped solely to `SnapshotStateFlow`).
  - Internal generation-aware mutation API (`beginLoading`, `transitionTo`, `updatePosition`) with explicit `StateUpdateResult` (`Applied`, `IgnoredStale`, `Rejected`), M1 transition enforcement, track-identity validation, and `Long.MAX_VALUE` overflow guards.
  - Leaving `EngineLifecycleState.Ready` resets playback state to `Idle` and invalidates an active generation once (never repeatedly across already-idle transitions or repeated `shutdown()` calls).
- **Verification & status:** **Implemented & Verified on Linux JVM** (JDK 21, Gradle 8.13, CMake 4.5.2, `libmpv` 2.6.0 / `mpv` v0.42.0):
  - `./gradlew check`: **69/69** passed (36 M0–M2 regression + 11 M3 backend unit + 22 M4 state/snapshot/concurrency tests; 0 skipped).
  - `./gradlew nativeIntegrationTest`: **8/8** passed against real `libnatsuyume_jni.so` and `libmpv` (0 skipped).
  - `cmake --build native/build-linux`: `[100%] Built target natsuyume_jni` (unchanged native sources).
  - Android API 25 runtime compatibility remains **unverified** (no Android NDK or `androidTarget()` configured).
  - Playback commands, queues, native event polling/callbacks, `SharedFlow`/event bus, library scanning, SQLite, TagLib, persistence, and UI are **not implemented** (deferred to later milestones).

## Legacy Reference

The legacy C++ implementation lives in the parent repository (`../core/`, `../android/`, `../build-desktop/`) and is kept strictly as a historical reference.

## Documentation

- [ARCHITECTURE.md](ARCHITECTURE.md) — Module boundaries, source sets, and Android API 25 compatibility analysis.
- [DEVELOPMENT.md](DEVELOPMENT.md) — Prerequisites, build commands, and test commands.
- [AGENTS.md](AGENTS.md) — Development rules for this rewrite.
