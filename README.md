# NatsuyumeEngine-Kotlin

Kotlin-first rewrite of **NatsuyumeEngine**, the local-first audio engine for Natsuyume.

## Status

**Playback Backend Series Complete Through M5.4d (Linux JVM)** — Original **M5 Queue System** has not started.

### Original Roadmap

| Milestone | Scope | Status |
|---|---|---|
| M0 | Project foundation | Accepted / Verified |
| M1 | Core domain, errors, results, and state contracts | Verified |
| M2 | Engine lifecycle and configuration | Verified |
| M3 | `libmpv` backend bootstrap and lifecycle | Verified within Linux JVM scope |
| M4 | Playback state and snapshots | Implemented and Verified |
| M5 | Queue System | Not started |
| M6 | Event Infrastructure | Not completed |
| M7 | Persistence | Not started |
| M8 | Media library and scanning | Not started |
| M9 | CLI and platform integration | Not started |

### Separate Playback Backend Implementation Series

All sub-milestones below are implemented and verified within Linux JVM scope (complete through commit `235ea9c`). They do **not** implement the original **M5 Queue System** or **M6 public Event Infrastructure**.

- M5.1 — Backend contract and command coordinator.
- M5.2.1 — Native handle gate.
- M5.2.2 — JNI primitives.
- M5.2.3 — Real `libmpv` behavior experiments.
- M5.3 — Kotlin-owned event reader.
- M5.4a — Native prerequisites.
- M5.4b — Playback event interpretation and synchronization.
- M5.4c.1 — Event overflow hardening.
- M5.4d — Duration synchronization and real `libmpv` integration verification.

### Implemented Components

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
- Playback state and snapshots (Milestone 4, preserved with M5.1 `updateDuration` / `currentContext` additions):
  - `state/PlaybackSnapshot.kt`: immutable `data class` containing `lifecycleState` and `playbackState` only (no redundant track, position, duration, volume, or generation fields).
  - `internal/PlaybackStateStore.kt`: single authoritative owner of `playbackState`, session generation tokens (`Long`), and versioned snapshot publication (`VersionedSnapshot` + `MutableStateFlow.compareAndSet` loop executed strictly outside `NatsuyumeEngine.monitor`).
  - `NatsuyumeEngine.state` remains the sole authoritative `EngineLifecycleState`; `NatsuyumeEngine.playbackSnapshot` exposes a read-only `StateFlow<PlaybackSnapshot>` through an internal adapter (`@OptIn(ExperimentalForInheritanceCoroutinesApi::class)` scoped solely to `SnapshotStateFlow`).
  - Internal generation-aware mutation API (`beginLoading`, `transitionTo`, `updatePosition`, `updateDuration`) and atomic read helper (`currentContext`) with explicit `StateUpdateResult` (`Applied`, `IgnoredStale`, `Rejected`), M1 transition enforcement, track-identity validation, and `Long.MAX_VALUE` overflow guards.
  - Leaving `EngineLifecycleState.Ready` resets playback state to `Idle` and invalidates an active generation once (never repeatedly across already-idle transitions or repeated `shutdown()` calls).
- Playback backend contract, fake backend, and command coordinator (Milestone 5.1):
  - `commonMain/internal/PlaybackBackend.kt`: minimal `internal` playback boundary defining `PlaybackCommand` (`Load` defaulting to `autoPlay = true`, `Play`, `Pause`, `Stop`, `Seek` defaulting to `exact = true`), `EndReason`, typed `BackendEvent` observations (with honest `requestId` and optional opaque `entryId` correlation; no assumption that `loadfile` returns an entry ID), `BackendEventListener`, and `PlaybackBackend`. No raw native pointers, `Long` handles, or JNI types cross this boundary.
  - `commonMain/internal/PlaybackCoordinator.kt`: non-suspending `internal` command coordinator serializing `load`/`play`/`pause`/`stop`/`seek` submissions and `close()` against M4's `PlaybackStateStore` via a leaf-lock single-owner slot (`commandLock` is never held across `PlaybackStateStore`, `Engine` monitor, `StateFlow` publication, or `PlaybackBackend.submit`). Submission success never fabricates playback state transitions; `pause()` in `Ready` returns `EngineError.InvalidState`; `stop()` in `Idle` is an idempotent no-op.
  - `commonTest/internal/FakePlaybackBackend.kt`: deterministic test double recording submitted commands, simulating failures/delays, and injecting `BackendEvent`s explicitly without mutating `PlaybackStateStore`.
  - No public playback methods are exposed on `NatsuyumeEngine` yet; the standalone event reader and interpreter are not yet wired into the public Engine playback path.
- Native handle gate, UTF-8 path encoding, and JNI primitives (Milestone 5.2.1–5.2.2):
  - `jvmMain/internal/MpvHandleGate.jvm.kt`: `MpvHandleGate` (states `NoHandle`, `Creating`, `Active`, `Closing`, `Destroyed`, `DestroyFailed`) with creation reservation, `withActiveHandle` / `withClosingCapableHandle` leases, single destruction-owner protocol, and strict UTF-8 non-NUL `encodeUtf8NonNulPath()` (`encodeToByteArray(throwOnInvalidSequence = true)` rejecting malformed UTF-16).
  - `jvmMain/internal/MpvNativeBridge.jvm.kt`: adds `MpvRawEvent` (caller-owned reusable DTO with explicit `reset()` and absence flags; zero native pointers escape JNI), `nativeLoadFileAsync` (UTF-8 `jbyteArray`), `nativeCommandAsync` (ASCII keywords/args), `nativeSetPropertyFlagAsync`, `nativeAbortAsyncCommand`, `nativeObserveProperty`, `nativeWaitEvent`, and `nativeWakeup` (connected to `MpvHandleOps.wakeup`).
  - `native/natsuyume_jni.cpp`: thin synchronous JNI wrappers using `GetByteArrayRegion`, pending-exception checks, `RegisterNatives` (`javap`-verified descriptors), observe formats restricted consistently to `{NONE, FLAG, INT64, DOUBLE}`, bounded event-wait timeouts (`0.0..5.0s`, infinite `< 0.0` rejected — bounds an entered `mpv_wait_event()` call; sticky `mpv_wakeup()` preserves pre-entry wakeups, while destruction still depends on lease holders being scheduled and completing), and bounded ASCII-sanitized diagnostic command-result summaries (max 256 bytes, max 16 top-level map keys, no recursive `mpv_node` marshalling).
- **Verification & status:** **Implemented & Verified on Linux JVM** (JDK 21, Gradle 8.13, CMake 4.5.2, `libmpv` 2.6.0 / `mpv` v0.42.0):
  - `./gradlew check` (`jvmTest`): **160/160** passed (0 failures, 0 errors, 0 skipped).
  - `./gradlew nativeIntegrationTest`: **36/36** passed against real `libnatsuyume_jni.so` and `libmpv` (8 bootstrap + 9 primitives + 5 behavior experiments + 3 event reader + 11 interpreter integration; 0 failures, 0 errors, 0 skipped).
  - `cmake --build native/build-linux`: `[100%] Built target natsuyume_jni` (zero warnings with `-Wall -Wextra -Wpedantic -Wconversion -Wshadow`).
  - Android API 25 runtime compatibility remains **unverified** (no Android NDK or `androidTarget()` configured).
  - **Key M5.2.3 observations (`libmpv` 2.6.0 / `mpv` v0.42.0; details in `ARCHITECTURE.md`):** `loadfile replace` returned `playlist_entry_id` in `MPV_EVENT_COMMAND_REPLY` (not documented in `mpv.1.gz`, treat defensively); back-to-back `loadfile replace` skipped an unstarted entry ID; `keep-open=yes` emitted `eof-reached:true` + `pause:true` without `END_FILE`; replacing a paused file left `pause=true`.
- **Milestones 5.3–5.4d — Event Reader, Native Prerequisites, Interpreter, Overflow Hardening & Duration Sync (Linux JVM):**
  - `jvmMain/internal/MpvEventReader.jvm.kt` (M5.3, **Verified**): single-shot Kotlin-owned daemon event reader (`DEFAULT_WAIT_TIMEOUT_SECONDS = 1.0`) delivering immutable `MpvEventSnapshot` copies without interpreting playback state.
  - M5.4a native prerequisites (**Verified**): `mpv_event_end_file.error` copied separately as `endErrorCode` (distinct from `errorCode` / `mpv_event.error`), gate-leased `getPropertyAsync` / `nativeGetPropertyAsync` (`{FLAG, INT64, DOUBLE}`), and `MPV_FORMAT_INT64` support across `observeProperty`, `getPropertyAsync`, `MpvRawEvent.int64Value`, and `MpvEventSnapshot.int64Value`.
  - M5.4a `libmpv` 2.6.0 findings: `playlist-entry-id` is not a property (`err=-8 / property not found`, echoing requested `propertyFormat=4`), whereas `playlist/0/id` (`INT64`) succeeded and matched `START_FILE.entryId`. In pause-reset Experiment E, separate `setPropertyFlagAsync("pause", false)` (before or after `loadfile`) resumed outgoing paused track A in 2/3 iterations each; per-file `loadfile <path> replace -1 pause=no` avoided resuming A (3/3), but restores prior global `pause=true` when the file ends/stops (see `ARCHITECTURE.md`).
  - `jvmMain/internal/MpvPlaybackEventInterpreter.jvm.kt` (M5.4b–M5.4d, **Implemented & Verified on Linux JVM — standalone, not yet wired into `NatsuyumeEngine`**):
    - **M5.4b:** generation-aware event interpreter updating M4 `PlaybackStateStore` outside its leaf lock; refuses FIFO guesses and unique-candidate inference when `playlist_entry_id` is missing; quarantines entry-ID-less events before entry confirmation; preserves M1 transition rules; disambiguates `pause=true` while `Playing` from `keep-open=yes` EOF via correlated `getPropertyAsync("eof-reached")`; uses `endErrorCode` for `END_FILE(ERROR)`; validates numeric `time-pos`/`duration`; checks `GET_PROPERTY_REPLY.errorCode`; keeps reader termination failures separate from playback failures (full design in `ARCHITECTURE.md`).
    - **M5.4c.1 (overflow hardening):** monotonic `overflowEpoch` and generation invalidation on `MPV_EVENT_QUEUE_OVERFLOW`, `DegradedOverflow` health state, `StoreAction` lease/drain barrier preventing post-overflow stale store mutations, and no automatic resynchronization from uncorrelated events (verified by synthetic unit tests; real native overflow remains unverified).
    - **M5.4d (duration synchronization & integration verification):** `ActiveEntry.track` updated only after `PlaybackStateStore.updateDuration(...)` returns `StateUpdateResult.Applied`, guarded by matching `generation`, `overflowEpoch`, and healthy reader state inside the active `StoreAction` lease so subsequent transitions preserve known duration; verified with 11 real `libmpv` tests in `MpvPlaybackEventInterpreterIntegrationTest`.
  - **Deferred / Not yet implemented:** concrete `libmpv` `PlaybackBackend`, `keep-open=yes` bootstrap option, `NatsuyumeEngine` playback lifecycle wiring, public playback API, pause-reset policy for `autoPlay = true` replacement, the original **M5 Queue System**, original **M6 public Event Infrastructure**, runtime volume mutation, library scanning, SQLite, TagLib, persistence, gapless playback, crossfade, UI, and Android API 25 runtime verification.

## Legacy Reference

The legacy C++ implementation lives in the parent repository (`../core/`, `../android/`, `../build-desktop/`) and is kept strictly as a historical reference.

## Documentation

- [ARCHITECTURE.md](ARCHITECTURE.md) — Module boundaries, source sets, and Android API 25 compatibility analysis.
- [DEVELOPMENT.md](DEVELOPMENT.md) — Prerequisites, build commands, and test commands.
- [AGENTS.md](AGENTS.md) — Development rules for this rewrite.
