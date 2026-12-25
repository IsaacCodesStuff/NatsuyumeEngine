# Architecture

## Overview

NatsuyumeEngine-Kotlin is a Natsuyume-specific audio engine where:

- **Kotlin** owns engine business logic, state management, and contracts.
- **libmpv** is the playback backend (bootstrap & lifecycle integrated on Linux JVM in Milestone 3).
- **JNI** provides the narrow synchronous native integration boundary between Kotlin and `libmpv`.
- **Linux desktop (JVM)** is the initial development and integration-test platform.
- **Android (API 25+)** is the target mobile platform (runtime compatibility not yet verified).
- **Compose Multiplatform** is the intended UI technology (outside this engine repository/milestone).

## Project Structure

```
NatsuyumeEngine-Kotlin/
├── build.gradle.kts              # Kotlin Multiplatform build configuration
├── settings.gradle.kts           # Project & repository configuration
├── gradle.properties             # Gradle JVM & Kotlin code-style settings
├── gradle/
│   ├── libs.versions.toml        # Centralized dependency version catalog
│   └── wrapper/                  # Gradle wrapper
├── native/
│   ├── CMakeLists.txt            # C++17 JNI adapter build configuration (natsuyume_jni)
│   └── natsuyume_jni.cpp         # Minimal synchronous JNI-to-libmpv bootstrap bridge
└── src/
    ├── commonMain/kotlin/        # Shared Kotlin engine logic, contracts & backend resource
    ├── commonTest/kotlin/        # Shared unit tests (no native library required)
    ├── jvmMain/kotlin/           # JVM / Linux desktop platform & JNI bridge implementations
    └── jvmTest/kotlin/           # JVM unit, concurrency & Linux native integration tests
```

## Source Set Boundaries

### Shared (`commonMain` / `commonTest`)

- Engine identity, domain models, and state contracts.
- Logging interfaces (`EngineLogger`) and platform-agnostic helpers.
- Engine lifecycle (`NatsuyumeEngine`, `EngineResource`, `LifecycleMonitor`).
- Playback state and snapshots (`PlaybackSnapshot`, `PlaybackStateStore`, `StateUpdateResult`).
- Backend bootstrap resource (`LibmpvBackendResource`, `MpvBootstrapSession`), locale-independent volume formatting, and ASCII validation. No raw native pointers cross into `commonMain`.
- Playback commands/queue/library business logic (future milestones).

### Platform-Specific (`jvmMain` / future `androidMain`)

- `expect`/`actual` platform implementations (`platformName()`, `LifecycleMonitor`, `createDefaultEngineResources()`).
- Native library loading (`System.loadLibrary("natsuyume_jni")`) and `internal` JNI bridge declarations (`MpvNativeBridge`).
- Single-instance native handle ownership (`JvmMpvBootstrapSession`, private `Long` handle cleared before calling `mpv_terminate_destroy()`).
- Platform-specific audio focus, media session, or filesystem integration (future milestones).

### Native (`native/`)

- CMake-built C++17 JNI shared library (`libnatsuyume_jni.so`) exposing only `JNI_OnLoad` and registering native methods explicitly via `RegisterNatives` (`JNI_VERSION_1_6`).
- Performs synchronous bootstrap calls only: `mpv_client_api_version()`, read-only `setlocale(LC_NUMERIC, nullptr)`, `mpv_create()`, `mpv_set_option_string()`, `mpv_initialize()`, `mpv_terminate_destroy()`, and `mpv_error_string()`.
- `nativeCreate([I)J` writes an explicit status code (`CREATE_OK`, `CREATE_ERROR_LOCALE`, or `CREATE_ERROR_MPV_NULL`) into the caller-supplied output array so Kotlin can distinguish incompatible `LC_NUMERIC` from `mpv_create()` returning `NULL`. Null or zero-length output arrays return `0` without writing.
- `toFnPtr()` enforces `static_assert(sizeof(Fn) == sizeof(void*))` so the function-pointer-to-`void*` assumption for JNI `RegisterNatives` is checked at compile time.
- Zero native threads, zero callbacks across JNI, zero retained Kotlin references, and zero global mutable state.

## Host Locale Contract (`LC_NUMERIC`)

`libmpv` requires the process-global C `LC_NUMERIC` locale category to be `"C"` (or `"POSIX"`). On Linux, OpenJDK initializes native `LC_NUMERIC` from the host environment (e.g., `en_US.UTF-8`). Empirical reinvestigation on `libmpv` 2.6.0 (`mpv` v0.42.0) confirmed that:

- With global `LC_NUMERIC=en_US.UTF-8` and thread-local `newlocale(LC_NUMERIC_MASK, "C", 0)` + `uselocale()`, `std::setlocale(LC_NUMERIC, nullptr)` still reports `en_US.UTF-8` and `mpv_create()` still prints `Non-C locale detected. This is not supported.` and returns `NULL`.
- `libmpv.so.2.6.0` imports both `setlocale@GLIBC_2.2.5` and `pthread_create@GLIBC_2.34`; worker threads created internally by `libmpv` inherit the process-global locale rather than a caller's thread-local `uselocale()`.

Accordingly, the host/launcher locale contract is retained as an **accepted architectural restriction**:

- `natsuyume_jni` **never** calls `setlocale()` to mutate process-wide locale state.
- Before calling `mpv_create()`, `nativeCreate` performs a read-only `LC_NUMERIC` check and rejects any locale other than `"C"` or `"POSIX"` with `CREATE_ERROR_LOCALE` (without invoking `mpv_create()`).
- Incompatible locales return `EngineError.Initialization` explaining that the host process must be launched with `LC_NUMERIC=C`.
- Launching with `LC_NUMERIC=C` preserves Java's `Locale.getDefault()` (e.g., `en_US`).

## JNI String Encoding & Registration

- Bootstrap option names and values (`vo=null`, `vid=no`, `audio-display=no`, `volume=<0..100 ASCII decimal>`) are validated as non-NUL 7-bit ASCII (`0x01..0x7F`) on both Kotlin and C++ sides, where JNI modified UTF-8 and standard UTF-8 are byte-for-byte identical. Non-ASCII paths will require explicit UTF-16→UTF-8 conversion in a later milestone.
- Native methods are bound via `RegisterNatives` in `JNI_OnLoad` using descriptors verified with `javap -s -p` against the compiled `MpvNativeBridge` class.

## Backend Ownership & Error Mapping

- Public `NatsuyumeEngine(config)` constructs one `LibmpvBackendResource` via `createDefaultEngineResources(config)`. Native loading is deferred to `initialize()`, never performed during construction, and `LibmpvBackendResource.initialize()` checks the released state before calling `session.load()`.
- Each `NatsuyumeEngine` instance owns its own independent `mpv_handle*`; there is no singleton/global handle.
- `EngineConfig.initialVolume` (`0.0..1.0`) is converted to libmpv's `0..100` scale using locale-independent ASCII decimal formatting.
- Only minimal audio-only bootstrap options are applied via `mpv_set_option_string()` before `mpv_initialize()` (`vo=null`, `vid=no`, `audio-display=no`, `volume=<0..100>`). Playback-behavior options (`keep-open`, `gapless-audio`, `hr-seek`, `audio-stream-silence`) are deferred.
- Error mapping:
  - Library loading failure → `EngineError.Platform`
  - Incompatible `LC_NUMERIC` (`CREATE_ERROR_LOCALE`) or `mpv_create()` returning `NULL` (`CREATE_ERROR_MPV_NULL`) → `EngineError.Initialization`
  - Option validation → `EngineError.InvalidArgument`
  - `mpv_set_option_string()` or `mpv_initialize()` failure → `EngineError.Backend` (preserving exact `mpv_error` code and `mpv_error_string`)
  - `mpv_terminate_destroy()` returns `void`; no fabricated teardown error code
  - Unexpected JNI/JVM exceptions propagate under M2's lifecycle precedence rules

## Playback State & Snapshot Publication (Milestone 4)

- **Single authoritative owners:**
  - `NatsuyumeEngine.state` remains the sole mutable `EngineLifecycleState`, guarded by `NatsuyumeEngine.monitor`.
  - `PlaybackStateStore` (`commonMain/internal/`) is the sole authoritative owner of `playbackState`, `activeGeneration`, and snapshot version commits. It shares `NatsuyumeEngine.monitor` and reads the authoritative lifecycle state via `lifecycleStateProvider` strictly while holding `monitor`.
- **Snapshot model (`PlaybackSnapshot`):**
  - Immutable `data class` containing `lifecycleState` and `playbackState` only. Track identity, position, duration, and playback errors live solely inside `playbackState`; static `initialVolume` remains on `EngineConfig`.
  - Initial value at construction is `PlaybackSnapshot(EngineLifecycleState.Uninitialized, PlaybackState.Idle)` with generation `0L` and snapshot version `0L`.
- **Read-only `StateFlow` exposure:**
  - `NatsuyumeEngine.playbackSnapshot` exposes a read-only `StateFlow<PlaybackSnapshot>` backed by an internal `SnapshotStateFlow` adapter wrapping `StateFlow<VersionedSnapshot>`.
  - `@OptIn(ExperimentalForInheritanceCoroutinesApi::class)` is confined solely to the private `SnapshotStateFlow` class (no `InternalCoroutinesApi` or `SharedFlow` usage, no `MutableStateFlow` leakage).
  - `SnapshotStateFlow` preserves immediate initial delivery, `replayCache = listOf(value)`, equality-based conflation, independent multi-collector delivery, and cooperative cancellation via the underlying `MutableStateFlow.collect`.
- **Versioned CAS publication:**
  - Snapshot versions increment strictly under `monitor` and only when the snapshot actually changes (`nextSnapshot != latestSnapshot.snapshot`).
  - `publishLatest()` runs strictly **outside** `monitor` using `MutableStateFlow.compareAndSet` on `VersionedSnapshot(version, snapshot)`, preventing ABA and ensuring an older snapshot can never overwrite a newer one.
  - Because `monitor` is never held during publication and no extra publication lock or mutable `publishing` flag exists, reentrant `Unconfined` collectors cannot deadlock or lose nested `N+1` publications.
  - Explicit `check(...)` guards prevent `Long.MAX_VALUE` overflow before mutating `activeGeneration`, `latestSnapshot`, or `playbackState`.
  - Normal coroutine collector exceptions and cancellations are isolated inside the collector coroutine by `kotlinx.coroutines`; genuine publication-side failures surface without speculative suppression wrappers, while `try/finally` keeps `releaseAll()` and `finalizeAfterCleanupLocked()` running.
- **Generation-token semantics & lifecycle integration:**
  - `activeGeneration` identifies a playback session rather than a `TrackId`.
  - `beginLoading(track)` requires `Ready`, validates M1 `canTransitionTo(Loading)`, allocates a new generation even for the same `TrackId`, and returns `EngineResult<Long>`.
  - `transitionTo(expectedGeneration, next)` returns `StateUpdateResult` (`Applied`, `IgnoredStale`, `Rejected`), rejects direct `Loading`, validates M1 `canTransitionTo` and track identity, and increments generation when ending a non-`Idle` session via `PlaybackState.Idle`.
  - `updatePosition(expectedGeneration, position)` allows non-clamped same-state data updates only in `Ready`, `Playing`, and `Paused` without changing the state kind or generation.
  - When lifecycle leaves `Ready`, `onLifecycleChangedLocked(next)` resets non-`Idle` playback state to `Idle` and increments generation once (never repeatedly across consecutive already-idle transitions or repeated `shutdown()` calls). Init failure before playback begins leaves generation at `0L`.
  - M4 excludes playback commands, queues, native event polling/callbacks, `SharedFlow`, persistence, scanning, Compose UI, and Android NDK integration.

## Android API 25 Compatibility Analysis

Android API 25 (Android 7.1, Nougat) is the intended minimum compatibility target (`minSdk = 25`).

| Component | API 25 Feasibility | Notes & Evidence |
|---|---|---|
| **Kotlin (2.1.20)** | Supported | Kotlin targets JVM bytecode (1.8+); compatible with API 25. |
| **kotlinx.coroutines (1.10.1)** | Supported | Core coroutines require Java 8 bytecode; compatible with API 25. |
| **JNI / CMake / NDK** | Supported | NDK supports API 21+ for `arm64-v8a` (and API 19+/21+ for other ABIs). |
| **Java 8+ APIs (`java.time`, etc.)** | Requires desugaring | `coreLibraryDesugaring` must be enabled in Android Gradle config if `java.time` or newer `java.util` APIs are used. |
| **Compose Multiplatform / Material 3** | Supported (with `minSdk = 24+` / `21+`) | Compose UI & Material 3 support API 21+ / 24+, though not yet added in Milestone 0. |

> **Current Environment Gap:** `ANDROID_HOME` (`/home/isaac/Android/Sdk`) has `platforms/android-37.0`, but no Android NDK is currently installed under `$ANDROID_HOME/ndk`, and `androidTarget()` is not yet enabled in `build.gradle.kts` until AGP and NDK are configured.
