# Architecture

## Overview

NatsuyumeEngine-Kotlin is a Natsuyume-specific audio engine where:

- **Kotlin** owns engine business logic, state management, and contracts.
- **libmpv** remains the playback backend (to be integrated in a later milestone).
- **JNI** provides the native integration boundary between Kotlin and `libmpv`.
- **Linux desktop (JVM)** is the initial development and integration-test platform.
- **Android (API 25+)** is the target mobile platform.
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
│   └── CMakeLists.txt            # Future JNI adapter CMake configuration
└── src/
    ├── commonMain/kotlin/        # Shared Kotlin engine logic & contracts
    ├── commonTest/kotlin/        # Shared unit tests
    ├── jvmMain/kotlin/           # JVM / Linux desktop platform implementations
    └── jvmTest/kotlin/           # JVM / Linux desktop integration tests
```

## Source Set Boundaries

### Shared (`commonMain` / `commonTest`)

- Engine identity, domain models, and state contracts.
- Logging interfaces (`EngineLogger`) and platform-agnostic helpers.
- Playback/queue/library business logic (future milestones).

### Platform-Specific (`jvmMain` / future `androidMain`)

- `expect`/`actual` platform implementations (e.g., `platformName()`).
- Native library loading (`System.loadLibrary`) and JNI bridge declarations.
- Platform-specific audio focus, media session, or filesystem integration.

### Native (`native/`)

- CMake-built C++17 JNI adapter (`natsuyume_jni`) that will bridge Kotlin JNI calls to `libmpv`.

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
