# Development Guide

## Prerequisites

- **JDK 21** (e.g., `/usr/lib/jvm/java-21-openjdk`). Note: Gradle 8.x/9.x may fail on newer JDKs such as JDK 27; set `JAVA_HOME=/usr/lib/jvm/java-21-openjdk` if your default `java` is newer.
- **CMake 3.20+**, `pkg-config`, and a C++17 compiler (for `native/CMakeLists.txt`).
- **libmpv development package** (`mpv.pc` and `mpv/client.h`; verified with `libmpv` 2.6.0 / `mpv` v0.42.0 on Linux).
- **Android SDK & NDK** (optional; required when enabling `androidTarget()` — not yet installed in this environment).

## Host Locale Requirement (`LC_NUMERIC=C`)

> **Important (Accepted Architectural Restriction):** `libmpv` requires the process-global C `LC_NUMERIC` locale to be `"C"` (or `"POSIX"`). Empirical testing on `libmpv` 2.6.0 (`mpv` v0.42.0) confirmed that thread-local `newlocale()`/`uselocale()` does not satisfy `mpv_create()` (and `libmpv` spawns internal threads via `pthread_create`). Because `natsuyume_jni` deliberately does **not** mutate process-wide locale state via `setlocale()`, any Linux JVM host process initializing `NatsuyumeEngine` with the real `libmpv` backend must be launched with `LC_NUMERIC=C`:
>
> ```bash
> LC_NUMERIC=C JAVA_HOME=/usr/lib/jvm/java-21-openjdk java -Djava.library.path=native/build-linux ...
> ```
>
> Setting `LC_NUMERIC=C` preserves Java's `Locale.getDefault()` (e.g., `en_US`).

## Test Suites

- **`jvmTest`** (executed by `./gradlew check`): runs JVM unit and concurrency tests, excluding `**/*IntegrationTest.class`. Does not require `libnatsuyume_jni.so` or a system `libmpv` installation.
- **`nativeIntegrationTest`**: runs real native/`libmpv` integration tests (`**/*IntegrationTest.class`), including bootstrap, JNI primitives, behavior experiments, event reader, and event interpreter integration suites. Requires the built `libnatsuyume_jni.so` shared library and a compatible `libmpv` installation. The Gradle task automatically sets `LC_NUMERIC=C` and `java.library.path`; pass `-Dnatsuyume.native.dir=<dir>` to override the default `native/build-linux` directory.

See [README.md](README.md) for current verified test totals.

## Build & Test Commands

### Build and run pure Kotlin unit tests (no native library required)

```bash
JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew check
```

If using the system `gradle` directly:

```bash
JAVA_HOME=/usr/lib/jvm/java-21-openjdk gradle check
```

### Build the Linux JNI library (`libnatsuyume_jni.so`)

Use a fresh build directory (`native/build-linux/`) with JDK 21 selected:

```bash
JAVA_HOME=/usr/lib/jvm/java-21-openjdk cmake -S native -B native/build-linux
cmake --build native/build-linux
```

### Run Linux native integration tests against real `libmpv`

The `nativeIntegrationTest` task configures `LC_NUMERIC=C` and `java.library.path` automatically, and fails explicitly if `libnatsuyume_jni.so` has not been built:

```bash
JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew nativeIntegrationTest
```

To point at a different native build directory:

```bash
JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew nativeIntegrationTest -Dnatsuyume.native.dir=/path/to/dir
```

### Inspect compiled JNI method descriptors

```bash
/usr/lib/jvm/java-21-openjdk/bin/javap -s -p build/classes/kotlin/jvm/main/com/natsuyume/engine/internal/MpvNativeBridge.class
```
