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
- Backend bootstrap resource (`LibmpvBackendResource`, `MpvBootstrapSession`), locale-independent volume formatting, and ASCII validation. No raw native pointers cross into `commonMain`.
- Playback/queue/library business logic (future milestones).

### Platform-Specific (`jvmMain` / future `androidMain`)

- `expect`/`actual` platform implementations (`platformName()`, `LifecycleMonitor`, `createDefaultEngineResources()`).
- Native library loading (`System.loadLibrary("natsuyume_jni")`) and `internal` JNI bridge declarations (`MpvNativeBridge`).
- Single-instance native handle ownership (`JvmMpvBootstrapSession`, private `Long` handle cleared before calling `mpv_terminate_destroy()`).
- Platform-specific audio focus, media session, or filesystem integration (future milestones).

### Native (`native/`)

- CMake-built C++17 JNI shared library (`libnatsuyume_jni.so`) exposing only `JNI_OnLoad` and registering native methods explicitly via `RegisterNatives` (`JNI_VERSION_1_6`).
- Performs synchronous bootstrap calls only: `mpv_client_api_version()`, read-only `setlocale(LC_NUMERIC, nullptr)`, `mpv_create()`, `mpv_set_property_string()`, `mpv_initialize()`, `mpv_terminate_destroy()`, and `mpv_error_string()`.
- Zero native threads, zero callbacks across JNI, zero retained Kotlin references, and zero global mutable state.

## Host Locale Contract (`LC_NUMERIC`)

`libmpv` requires the process-global C `LC_NUMERIC` locale category to be `"C"` (or `"POSIX"`). On Linux, OpenJDK initializes native `LC_NUMERIC` from the host environment (e.g., `en_US.UTF-8`), and empirical verification on `libmpv` 2.6.0 (`mpv` v0.42.0) confirmed that thread-local `newlocale()`/`uselocale()` does **not** satisfy `mpv_create()`.

- `natsuyume_jni` **never** calls `setlocale()` to mutate process-wide locale state.
- Before calling `mpv_create()`, both Kotlin (`JvmMpvBootstrapSession`) and C++ (`nativeCreate`) perform a read-only `LC_NUMERIC` check and reject any locale other than `"C"` or `"POSIX"`.
- Incompatible locales return `EngineError.Initialization` explaining that the host process must be launched with `LC_NUMERIC=C`.
- Launching with `LC_NUMERIC=C` preserves Java's `Locale.getDefault()` (e.g., `en_US`).

## JNI String Encoding & Registration

- Bootstrap option names and values (`vo=null`, `vid=no`, `audio-display=no`, `volume=<0..100 ASCII decimal>`) are validated as non-NUL 7-bit ASCII (`0x01..0x7F`) on both Kotlin and C++ sides, where JNI modified UTF-8 and standard UTF-8 are byte-for-byte identical. Non-ASCII paths will require explicit UTF-16→UTF-8 conversion in a later milestone.
- Native methods are bound via `RegisterNatives` in `JNI_OnLoad` using descriptors verified with `javap -s -p` against the compiled `MpvNativeBridge` class.

## Backend Ownership & Error Mapping

- Public `NatsuyumeEngine(config)` constructs one `LibmpvBackendResource` via `createDefaultEngineResources(config)`. Native loading is deferred to `initialize()`, never performed during construction.
- Each `NatsuyumeEngine` instance owns its own independent `mpv_handle*`; there is no singleton/global handle.
- `EngineConfig.initialVolume` (`0.0..1.0`) is converted to libmpv's `0..100` scale using locale-independent ASCII decimal formatting.
- Only minimal audio-only bootstrap options are applied (`vo=null`, `vid=no`, `audio-display=no`, `volume=<0..100>`). Playback-behavior options (`keep-open`, `gapless-audio`, `hr-seek`, `audio-stream-silence`) are deferred.
- Error mapping:
  - Library loading failure → `EngineError.Platform`
  - Incompatible `LC_NUMERIC` or `mpv_create()` returning `NULL` → `EngineError.Initialization`
  - Option validation failure → `EngineError.InvalidArgument`
  - Option setting or `mpv_initialize()` failure → `EngineError.Backend` (preserving exact `mpv_error` code and `mpv_error_string`)
  - `mpv_terminate_destroy()` returns `void`; no fabricated teardown error code
  - Unexpected JNI/JVM exceptions propagate under M2's lifecycle precedence rules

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
