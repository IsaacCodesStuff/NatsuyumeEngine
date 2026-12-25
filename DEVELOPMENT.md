# Development Guide

## Prerequisites

- **JDK 21** (e.g., `/usr/lib/jvm/java-21-openjdk`). Note: Gradle 8.x/9.x may fail on newer JDKs such as JDK 27; set `JAVA_HOME=/usr/lib/jvm/java-21-openjdk` if your default `java` is newer.
- **CMake 3.20+** and a C++17 compiler (for `native/CMakeLists.txt`).
- **Android SDK & NDK** (optional in Milestone 0; required when enabling `androidTarget()`).

## Build & Test Commands

### Build and run all Kotlin tests (JVM / Common)

```bash
JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew check
```

If using the system `gradle` directly:

```bash
JAVA_HOME=/usr/lib/jvm/java-21-openjdk gradle check
```

### Configure CMake JNI stub (Linux desktop)

```bash
cmake -S native -B native/build
```
