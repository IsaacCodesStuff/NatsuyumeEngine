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
│   └── natsuyume_jni.cpp         # Thin JNI-to-libmpv bootstrap, async command, property, event & wakeup bridge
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
- Internal playback backend boundary and serialized command coordinator (`PlaybackBackend`, `PlaybackCommand`, `BackendEvent`, `EndReason`, `BackendEventListener`, `PlaybackCoordinator`).
- Backend bootstrap resource (`LibmpvBackendResource`, `MpvBootstrapSession`), locale-independent volume formatting, and ASCII validation. No raw native pointers cross into `commonMain`.
- Queue orchestration and future platform-independent business logic (not yet started).

### Platform-Specific (`jvmMain` / future `androidMain`)

- `expect`/`actual` platform implementations (`platformName()`, `LifecycleMonitor`, `createDefaultEngineResources()`).
- Native library loading (`System.loadLibrary("natsuyume_jni")`) and `internal` JNI bridge declarations (`MpvNativeBridge`).
- Single-instance native handle ownership (`JvmMpvBootstrapSession` delegating to `MpvHandleGate` with creation reservation, operation leases, and single destruction-owner protocol).
- JVM/`libmpv`-specific event reading (`MpvEventReader`) and standalone event interpretation (`MpvPlaybackEventInterpreter`) in `jvmMain/internal/` — neither is wired into `NatsuyumeEngine` yet.
- Platform-specific audio focus, media session, or filesystem integration (future milestones).

### Native (`native/`)

- CMake-built C++17 JNI shared library (`libnatsuyume_jni.so`) exposing `JNI_OnLoad` and registering native methods explicitly via `RegisterNatives` (`JNI_VERSION_1_6`).
- Performs thin synchronous calls: bootstrap (`mpv_client_api_version()`, read-only `setlocale(LC_NUMERIC, nullptr)`, `mpv_create()`, `mpv_set_option_string()`, `mpv_initialize()`, `mpv_terminate_destroy()`, `mpv_error_string()`) and M5.2.2/M5.4a primitives (`mpv_command_async()`, `mpv_set_property_async()`, `mpv_get_property_async()`, `mpv_abort_async_command()`, `mpv_observe_property()`, `mpv_wait_event()`, `mpv_wakeup()`).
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

- Bootstrap option names/values, property names, and `nativeCommandAsync` keywords/arguments remain validated as non-NUL 7-bit ASCII (`0x01..0x7F`) on both Kotlin and C++ sides, where JNI modified UTF-8 and standard UTF-8 are byte-for-byte identical.
- Media paths use separate `nativeLoadFileAsync(handle, requestId, utf8Path, flag)`: Kotlin encodes with strict `encodeToByteArray(throwOnInvalidSequence = true)` (rejecting blank paths, embedded NUL, and malformed UTF-16 surrogates as `EngineError.InvalidArgument`), and C++ copies `jbyteArray` via `GetByteArrayRegion`, checks pending JNI exceptions, scans for embedded `0x00`, and null-terminates before calling `mpv_command_async`.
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
  - `updateDuration(expectedGeneration, duration)` allows same-state `TrackRef.duration` updates in `Loading`, `Ready`, `Playing`, and `Paused` without changing the state kind or generation, and skips snapshot version bumps and publication when the duration is unchanged.
  - `currentContext()` reads `lifecycleState`, `playbackState`, and `activeGeneration` atomically under `monitor`.
  - When lifecycle leaves `Ready`, `onLifecycleChangedLocked(next)` resets non-`Idle` playback state to `Idle` and increments generation once (never repeatedly across consecutive already-idle transitions or repeated `shutdown()` calls). Init failure before playback begins leaves generation at `0L`.

## Playback Backend Contract & Command Coordinator (Milestone 5.1)

- **Implemented & Verified (`commonMain/internal/` & `commonTest/internal/`):**
  - `PlaybackBackend` exposes a minimal synchronous submission contract (`submit(requestId, command): EngineResult<Unit>`) and single-listener observation registration (`setEventListener(listener: BackendEventListener?)`). It exposes zero native handles, pointers, or JNI types.
  - `PlaybackCommand` encodes approved M5 defaults: `Load(generation, track, autoPlay = true)`, `Play(generation)`, `Pause(generation)`, `Stop(generation)`, and `Seek(generation, position, exact = true)`.
  - `BackendEvent` models typed observations and async replies honestly: `CommandCompleted` carries the caller-assigned positive `requestId` (never `0L`); `FileStarted` and `FileEnded` carry an optional opaque backend-assigned `entryId` (without assuming `loadfile` synchronously returns one); property/lifecycle events without backend entry IDs carry none. `FileEnded(EndReason.ERROR, ...)` requires a non-null `EngineError`.
  - `PlaybackCoordinator` provides non-suspending serialized command submission (`load`, `play`, `pause`, `stop`, `seek`) plus idempotent `close()` against M4's `PlaybackStateStore`:
    - Uses a leaf-lock (`commandLock`) single-owner slot (`commandInFlight` / `commandOwner` / `closing` / `closed`) so **zero locks** are held while invoking `PlaybackStateStore`, `NatsuyumeEngine.monitor`, `StateFlow` publication callbacks, or `PlaybackBackend.submit()`.
    - Preserves strict ordering between `beginLoading()` generation allocation and `PlaybackBackend.submit()`, allocates positive `requestId`s only for submissions reaching the backend, and guards `Long.MAX_VALUE` overflow before mutating M4 state.
    - Submission success never fabricates playback state transitions. Failed `load()` submission after generation allocation transitions that generation to `PlaybackState.Failed(track, error)` (safely ignored if shutdown raced or generation moved on); unexpected thrown exceptions attempt rollback to `PlaybackState.Idle` without fabricating an `EngineError` and rethrow untouched (with self-suppression protection).
    - `pause()` while `PlaybackState.Ready` returns `EngineError.InvalidState` without submitting; `stop()` while `PlaybackState.Idle` returns `EngineResult.Success(Unit)` without submitting; non-`Ready` lifecycle states reject all commands with `EngineError.InvalidState`.
    - Reentrant command or `close()` calls from the active command owner thread return `EngineError.InvalidState` without deadlocking.
  - `FakePlaybackBackend` (in `commonTest`) provides thread-safe command recording, configurable submission results, and immediate or queued delayed event delivery without mutating `PlaybackStateStore`.
- **Deferred / Not yet implemented:**
  - Concrete `libmpv` `PlaybackBackend` implementation, `keep-open=yes` bootstrap option, `NatsuyumeEngine` playback lifecycle wiring, public playback API, and pause-reset policy for `autoPlay = true` replacement.
  - Original M5 Queue System, original M6 public Event Infrastructure, runtime volume mutation, `SharedFlow`, persistence, scanning, gapless playback, crossfade, Compose UI, and Android NDK integration.

## Native Handle Gate & JNI Playback Primitives (Milestone 5.2.1–5.2.2)

- **Implemented & Verified (`jvmMain/internal/` & `native/`):**
  - `MpvHandleGate` enforces `NoHandle`, `Creating`, `Active`, `Closing`, `Destroyed`, and terminal `DestroyFailed` states under a leaf lock (`LifecycleMonitor`), with creation reservation (`beginCreate` / `finishCreate` / `abortCreate`), active-only leases, closing-capable leases (`wakeup`, `abortAsyncCommand`), and a single destruction-owner protocol that never holds locks across JNI calls and never marks failed teardown as `Destroyed`.
  - `MpvRawEvent` is a caller-owned reusable DTO reset before every `nativeWaitEvent` call (not safe for concurrent access while `nativeWaitEvent` runs). All fields are copied out of borrowed `mpv_event` memory with explicit absence markers (`hasEntryId`, `endErrorCode`, `propertyFormat`, `propertyName`, `flagValue`, `int64Value`, `doubleValue`, `commandResultFormat`, `commandResultSummary`, `commandResultTruncated`, `hasLoadfileEntryId`) and pending JNI exception checks. `endErrorCode` carries `mpv_event_end_file.error` for `MPV_EVENT_END_FILE` and remains strictly distinct from `errorCode` (`mpv_event.error` for async replies). Zero native pointers or borrowed `mpv_node` memory escape JNI.
  - `MpvEventReader` (`jvmMain/internal/`, M5.3) owns a single daemon reader thread (`DEFAULT_WAIT_TIMEOUT_SECONDS = 1.0`) delivering immutable `MpvEventSnapshot` copies (including `endErrorCode` and `int64Value`) without interpreting events.
  - Command-result diagnostic summaries are bounded (max 256 bytes, max 16 top-level map entries, non-printable/non-ASCII bytes escaped as `\xHH` so `NewStringUTF` always receives valid 7-bit ASCII) with no recursive `mpv_node` marshalling.
  - `JvmMpvBootstrapSession` connects `MpvHandleOps.wakeup` to `nativeWakeup`, implements `MpvEventSource`, and exposes gate-leased `internal` methods (`loadFileAsync`, `commandAsync`, `setPropertyFlagAsync`, `getPropertyAsync`, `observeProperty`, `waitEvent`, `abortAsyncCommand`, `wakeup`). All async command/property/observe request IDs must be strictly positive (`> 0L`).
  - Property observation formats are restricted identically on Kotlin and C++ sides to `{MPV_FORMAT_NONE, MPV_FORMAT_FLAG, MPV_FORMAT_INT64, MPV_FORMAT_DOUBLE}`. Async property retrieval (`getPropertyAsync` / `nativeGetPropertyAsync`) accepts `{MPV_FORMAT_FLAG, MPV_FORMAT_INT64, MPV_FORMAT_DOUBLE}` (rejecting `MPV_FORMAT_NONE`).
  - On `libmpv` 2.6.0, `GET_PROPERTY_REPLY` errors (e.g., `err=-8` / `property not found`) echo the requested `propertyFormat` with null data; callers must check `errorCode >= 0` before trusting `propertyFormat` or value fields.
  - `waitEvent` / `nativeWaitEvent` enforce a finite bounded timeout (`0.0..MAX_WAIT_TIMEOUT_SECONDS`, where `MAX_WAIT_TIMEOUT_SECONDS = 5.0`), rejecting negative (infinite) and non-finite timeouts. The finite wait timeout bounds the duration of an entered `mpv_wait_event()` call. `libmpv`'s sticky `mpv_wakeup()` guarantee (`client.h:1722-1731`) also preserves a wakeup issued before wait entry, allowing a subsequently scheduled reader to return promptly. Destruction still depends on outstanding lease holders being scheduled and completing their operations.

## Real `libmpv` Behavior Experiments (Milestone 5.2.3)

Tested on Linux JVM (`LC_NUMERIC=C`, `ao=null`, generated silent PCM WAV fixtures) against **`libmpv` 2.6.0 / `mpv` v0.42.0** (`MpvBehaviorExperimentsIntegrationTest`). Observations below are strictly separated from documented API guarantees:

- **Experiment A — `loadfile <path> replace` command reply & `playlist_entry_id`:**
  - *Observed (`libmpv` 2.6.0):* `MPV_EVENT_COMMAND_REPLY` returned `MPV_FORMAT_NODE_MAP` (`cmdFmt=8`) containing `playlist_entry_id=int64=<id>` (`hasLoadfileEntryId=true`, `cmdTrunc=false`) for valid ASCII (`entryId=1`), missing file (`entryId=2`), and valid non-ASCII UTF-8 with 4-byte emoji `夏夢_🎵.wav` (`entryId=3`). For the valid loads, `COMMAND_REPLY.loadfileEntryId` matched the subsequent `START_FILE.entryId`.
  - *Critical distinction:* For the missing file, `COMMAND_REPLY` still reported `errorCode=0` (command accepted into playlist); failure arrived asynchronously as `END_FILE(entryId=2, reason=4/MPV_END_FILE_REASON_ERROR)`.
  - *Unresolved / caution:* `loadfile`'s `playlist_entry_id` return map is **not** documented in the installed `mpv.1.gz` `loadfile` entry; treat it as an observed `libmpv` 2.6.0 behavior that must be checked defensively across future/Android `libmpv` versions.
- **Experiment B — Event ordering & rapid replacement:**
  - *Documented (`mpv.1.gz` / `client.h`):* `loadfile replace` returns before the previous file stops; `START_FILE` and `END_FILE` carry `playlist_entry_id`; `FILE_LOADED`, `PLAYBACK_RESTART`, `AUDIO_RECONFIG`, and `PROPERTY_CHANGE` do **not** carry `playlist_entry_id` or command `requestId`.
  - *Observed (5/5 active replacements):* `COMMAND_REPLY` for B arrived before `END_FILE(STOP, entryA)` and before `START_FILE(entryB)`.
  - *Observed (back-to-back `loadfile A` → `loadfile B` without waiting):* `COMMAND_REPLY` returned `entryId=11` (A) and `entryId=12` (B); libmpv emitted `END_FILE(STOP, entryId=10)` then `START_FILE(entryId=12)` — **`entryId=11` was skipped completely with no `START_FILE` or `END_FILE`**. A naive FIFO queue binding `START_FILE` events to submitted loads would mis-correlate `entryId=12` to load A.
- **Experiment C — `keep-open=yes` and EOF (`ao-null-untimed=yes`, 400ms WAV):**
  - *Observed (`keep-open=yes`):* Emitted `START_FILE(1)` → `pause:false` → `FILE_LOADED` → `PLAYBACK_RESTART` → `core-idle:true` → `idle-active:false` → `eof-reached:true` → `duration:0.4` → `pause:true`. **No `END_FILE` was emitted at EOF.** Loading track B afterward succeeded cleanly (`END_FILE(STOP, entryId=1)` → `eof-reached:<none>` → `duration:<none>` → `START_FILE(2)` → `FILE_LOADED`).
  - *Observed (`keep-open=no`, contrast):* Emitted `END_FILE(EOF, entryId=1)` instead of holding the file open.
  - *Implication for M5.4:* Under `keep-open=yes`, EOF is observed via `eof-reached:true` (a `PROPERTY_CHANGE` without `entryId`), not `END_FILE(EOF)`.
- **Experiment D — `pause` behavior during replacement (3/3 iterations):**
  - *Observed:* Replacing paused file A (`pause=true`) with `loadfile B replace` left `pause` at `true` across all 3 runs (`pauseChanged=false`, `pauseAfterB=true`). `FILE_LOADED` fired while paused.
  - *Implication for M5.4:* Because M5's approved contract defaults `Load(autoPlay = true)`, M5.4 must explicitly address clearing `pause` when replacing a paused track.
- **Experiment E — `pause`-reset approaches & `INT64` entry-ID properties (M5.4a, `libmpv` 2.6.0 / `mpv` v0.42.0):**
  - *`mpv_event_end_file.error`:* Missing file returned `COMMAND_REPLY(errorCode=0)` followed by `END_FILE(reason=4/ERROR, errorCode=0, endErrorCode=-13 / "loading failed")`, confirming `mpv_event.error` and `mpv_event_end_file.error` are distinct fields.
  - *`playlist-entry-id` vs `playlist/0/id` (`MPV_FORMAT_INT64`):* `getPropertyAsync("playlist-entry-id", INT64)` returned `errorCode=-8 ("property not found")` with echoed `propertyFormat=4` (`MPV_FORMAT_INT64`) and null data. By contrast, `getPropertyAsync("playlist/0/id", INT64)` succeeded (`errorCode=0`) and matched `START_FILE.entryId`.
  - *Per-file `loadfile <path> replace -1 pause=no` (E1/E2):* Replacing a paused track never emitted `pause=false` before `END_FILE(STOP, entryA)` (`pauseFalseBeforeEndA=false` in 3/3 runs), and track B started unpaused (`pauseAfterB=false`). However, per-file options restore when the file ends/stops (documented in `mpv.1.gz`, observed directly when `END_FILE(entryB)` preceded `GET_PROPERTY_REPLY("pause")`). Replacing a playing track (E2) also stayed unpaused.
  - *Separate `setPropertyFlagAsync("pause", false)` (E3 before `loadfile`, E4 after `loadfile`):* Both orderings unpaused the outgoing paused track A before `END_FILE(STOP, entryA)` in 2/3 iterations (`pauseFalseBeforeEndA=true`, `unpauseReplyBeforeEndA=true` in 3/3 runs).
  - *Conclusion:* Neither approach is completely free of trade-offs on its own: separate `pause=false` risks briefly resuming the outgoing track, while per-file `pause=no` avoids resuming A but restores the prior global `pause=true` after the file stops/ends unless handled explicitly. No `loadfile` options JNI change was added in M5.4a; the M5.4 interpreter / M5.5 backend policy remains open for explicit approval.

## Playback Event Interpreter, Overflow Hardening & Duration Sync (Milestones 5.4b–5.4d)

*Note on roadmap identity:* Historical labels `M5.1`–`M5.4d` represent the single-track `libmpv` playback backend series and do **not** implement the original **M5 Queue System** or **M6 public Event Infrastructure**.

- **Implemented & Verified on Linux JVM (`jvmMain/internal/MpvPlaybackEventInterpreter.jvm.kt` — standalone, not yet wired into `NatsuyumeEngine`):**
  - Consumes immutable `MpvEventSnapshot` values from `MpvEventReader` and applies defensible updates to M4's authoritative `PlaybackStateStore` without owning native handles, reader threads, or queue state.
  - Uses a strict leaf lock (`LifecycleMonitor`) guarding correlation tables, `ActiveEntry`, and `InterpreterDiagnostics`; never holds its lock while calling `PlaybackStateStore`, native APIs, or external callbacks.
  - **M5.4b — Correlation, interpretation, EOF/pause disambiguation & error attribution:**
    - Callers must register pending loads (`registerPendingLoad`), explicit stops (`registerPendingStop`), and property queries (`registerPendingGetProperty`) **before** submitting native async commands, and call `discardPending(requestId)` on synchronous submission failure. Reconciles `START_FILE` / `END_FILE` arriving before `COMMAND_REPLY` via bounded `unmatchedStarts` / `unmatchedEnds` (`DEFAULT_MAX_UNMATCHED_ENTRIES = 16`, `DEFAULT_MAX_PENDING_ENTRIES = 64`; oldest-entry FIFO eviction tracked via `evictedRecordCount`). Refuses both FIFO guessing **and** unique-candidate unmatched `START_FILE` inference when `playlist_entry_id` is missing or malformed (even when only one load is pending).
    - Entry-ID-less events (`FILE_LOADED`, `PLAYBACK_RESTART`, `PROPERTY_CHANGE`) are quarantined while the active entry has no confirmed `playlist_entry_id` or while `health === DegradedOverflow`. `PROPERTY_CHANGE("pause")` may seed `initialPauseBeforeAnyLoad` **strictly before** any load has ever been registered or promoted (consumed once on the first `START_FILE`); after any load begins, unkeyed `pause` events during quarantine are dropped rather than cached. Unkeyed `time-pos` and `duration` changes are quarantined before `FILE_LOADED`, and on replacement entries until a correlated `GET_PROPERTY_REPLY` (matching `requestId`, `generation`, and `propertyName`) confirms the new entry. `libmpv` does not carry `playlist_entry_id` on `PROPERTY_CHANGE` events, so post-sync attribution remains a documented limitation of the backend API.
    - **State transitions (M1 preserved):** `COMMAND_REPLY(0)` keeps `Loading`; `START_FILE` confirms entry ID (`Starting`); `FILE_LOADED` transitions `Loading -> Ready` (defaulting to position `0`, never seeded by quarantined pre-`FILE_LOADED` `time-pos`); `pause=false` or `PLAYBACK_RESTART` (only while `Ready`, `!eofObserved`, `lastPause == false`) transitions `Ready -> Playing`. Numeric `time-pos` and `duration` reject `NaN`, infinite, negative, and `Long`-overflowing seconds before calling `PlaybackStateStore.updatePosition()` / `updateDuration()`.
    - **EOF & stop semantics:** Under `keep-open=yes`, `libmpv` 2.6.0 can coalesce and emit `pause=true` **before** `eof-reached=true` when the event queue drains, so `pause=true` alone cannot distinguish user pause from EOF. When `pause=true` arrives while `Playing`, the interpreter reserves a single pending-query guard per `(generation, entryId)` (never held across backend calls or `PlaybackStateStore`) and issues a correlated `getPropertyAsync("eof-reached", MPV_FORMAT_FLAG)` query. If the reply matches `(requestId, generation, entryId, "eof-reached")` with `errorCode >= 0` and `MPV_FORMAT_FLAG`: `true` transitions `Playing -> Ended`; `false` transitions `Playing -> Paused` (only if `!eofObserved`, `!stopRequested`, and `lastPause == true`). Duplicate `pause=true` observations while pending do not spawn extra queries. Query submission failure, reply error, invalid format, mismatched property name, eviction, replacement, stop, overflow, or reader failure clear the guard without guessing `Paused` or `Ended` (diagnostics recorded in `eofQueryFailureCount` / `lastEofQueryFailure`). M1 transition rules remain unchanged (`Ready -> Paused`, `Ready -> Ended`, `Paused -> Ended` remain forbidden). `END_FILE(ERROR)` uses `endErrorCode` (`mpv_event_end_file.error`), never `errorCode` (`mpv_event.error`). `END_FILE(STOP)` transitions to `Idle` only when matching the confirmed active entry (`generation` and `entryId`) and paired with `registerPendingStop()`. `END_FILE(QUIT)` likewise requires matching the confirmed active entry (`generation` and `entryId`); unpromoted or stale entries never transition to `Idle`.
    - `GET_PROPERTY_REPLY` checks `errorCode < 0` before trusting `propertyFormat` or value fields and records `lastPropertyReplyError`. Reader termination failures (`MpvEventReaderExit.Error` / `UnexpectedFailure`) dominate `DegradedOverflow` and transition `health` to `ReaderFailed` without fabricating a track failure or mutating `EngineLifecycleState`.
  - **M5.4c.1 — Overflow hardening:**
    - `MPV_EVENT_QUEUE_OVERFLOW` indicates `libmpv`'s per-handle ringbuffer dropped at least one event; dropped history and missing replies cannot be reconstructed reliably, and independent async property queries are not atomic across a generation.
    - On overflow, the interpreter increments `overflowCount`, advances a monotonic `overflowEpoch` (serialized under `lock` with command registrations and event handling), sets `health` to `DegradedOverflow`, records `overflowGeneration = maxOf(ctx.activeGeneration, latestLoadGeneration)`, clears `initialPauseBeforeAnyLoad`, clears `pendingByEntryId` / `unmatchedStarts` / `unmatchedEnds`, clears `activeEntry.pendingEofQueryRequestId` and `activeEntry.stopRequested`, and removes all `pendingCommands` (`Load`, `Stop`, and `GetProperty` — where `EofDisambiguation` is a `GetPropertyPurpose` value on `PendingCommand.GetProperty`, not a separate subtype) belonging to earlier epochs, recording an `EofQueryFailure` diagnostic when an EOF-disambiguation query or reservation is invalidated.
    - Pre-overflow `COMMAND_REPLY`, `END_FILE`, and `GET_PROPERTY_REPLY` events cannot repopulate mappings, trust stale `stopRequested` flags, or mutate `PlaybackStateStore`.
    - Every store-mutating `StoreAction` (`Transition`, `UpdatePosition`, `UpdateDuration`) acquires an in-flight lease under `lock` that validates `overflowWaiters == 0`, `health`, `overflowEpoch`, and (when degraded) `generation > overflowGeneration` before calling `PlaybackStateStore` strictly outside `lock`. Overflow waits for any already-leased `StoreAction` to drain before advancing `overflowEpoch`, preventing post-overflow stale mutations without holding `lock` across external calls.
    - `PlaybackStateStore` retains the last authoritative snapshot while degraded — this does **not** imply native playback stopped or still matches that snapshot; `DegradedOverflow` signals that attribution may be stale. Normal attribution resumes (`DegradedOverflow -> Active`) **only** when a confirmed `START_FILE` (valid `playlist_entry_id`) matches a `PendingCommand.Load` registered after the overflow boundary (`load.overflowEpoch == overflowEpoch`), with `load.generation > overflowGeneration` and `load.generation == ctx.activeGeneration` — this is **attribution recovery, not playback-history recovery**. Consecutive overflows advance `overflowEpoch` again and invalidate earlier recovery candidates. Active property resync is **not** performed because `playlist-entry-id` is unavailable on `libmpv` 2.6.0.
    - Overflow epoch, drain-barrier, and recovery invariants are verified by synthetic unit tests in `MpvPlaybackEventInterpreterTest`; they do **not** prove real native `libmpv` queue overflow behavior.
  - **M5.4d — Duration synchronization & real `libmpv` integration verification:**
    - `ActiveEntry.track` is a mutable `var` modified strictly under the interpreter's leaf `lock`. `PlaybackStateStore.updateDuration(...)` executes outside `lock`, and `ActiveEntry.track` is updated inside `releaseStoreActionLease` **only** when `updateDuration(...)` returns `StateUpdateResult.Applied`, `health` is neither `ReaderFailed` nor `Stopped`, and the active entry still matches `generation` and `overflowEpoch`.
    - Because the existing `StoreAction` lease remains held across `updateDuration(...)` and the `releaseStoreActionLease` callback, overflow cannot advance between the accepted store update and metadata synchronization. Subsequent state transitions therefore carry the updated `TrackRef` instead of erasing known track duration.
    - Verified against real `libnatsuyume_jni.so` and `libmpv` 2.6.0 (`mpv` v0.42.0) in `MpvPlaybackEventInterpreterIntegrationTest` (covering load/play/missing-file failure, `keep-open=yes` EOF and trailing pause, pause/resume with position updates, explicit stop, replacement stop isolation, playing and paused seek, reader stop without fabricated failure, `quit` without track failure, missing file from `Idle`, and load after `keep-open` EOF starting a new generation).
- **Deferred / Not yet implemented:** Concrete `libmpv` `PlaybackBackend`, `keep-open=yes` bootstrap option, `NatsuyumeEngine` playback lifecycle wiring, pause-reset policy for `autoPlay = true` replacement, public playback API, runtime volume mutation, original M5 Queue System, and original M6 public Event Infrastructure.

## Android API 25 Compatibility Analysis

Android API 25 (Android 7.1, Nougat) is the intended minimum compatibility target (`minSdk = 25`).

| Component | API 25 Feasibility | Notes & Evidence |
|---|---|---|
| **Kotlin (2.1.20)** | Supported | Kotlin targets JVM bytecode (1.8+); compatible with API 25. |
| **kotlinx.coroutines (1.10.1)** | Supported | Core coroutines require Java 8 bytecode; compatible with API 25. |
| **JNI / CMake / NDK** | Supported | NDK supports API 21+ for `arm64-v8a` (and API 19+/21+ for other ABIs). |
| **Java 8+ APIs (`java.time`, etc.)** | Requires desugaring | `coreLibraryDesugaring` must be enabled in Android Gradle config if `java.time` or newer `java.util` APIs are used. |
| **Compose Multiplatform / Material 3** | Supported (with `minSdk = 24+` / `21+`) | Compose UI & Material 3 support API 21+ / 24+, though not yet added to this repository. |

> **Current Environment Gap:** `ANDROID_HOME` (`/home/isaac/Android/Sdk`) has `platforms/android-37.0`, but no Android NDK is currently installed under `$ANDROID_HOME/ndk`, and `androidTarget()` is not yet enabled in `build.gradle.kts` until AGP and NDK are configured.
