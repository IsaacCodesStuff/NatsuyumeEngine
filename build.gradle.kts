plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

group = "com.natsuyume.engine"
version = "0.1.0-SNAPSHOT"

kotlin {
    jvmToolchain(21)

    jvm {
        testRuns["test"].executionTask.configure {
            useJUnitPlatform()
            exclude("**/*IntegrationTest.class")
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

val nativeBuildDir = providers.systemProperty("natsuyume.native.dir")
    .map { file(it) }
    .orElse(layout.projectDirectory.dir("native/build-linux").asFile)

tasks.register<Test>("nativeIntegrationTest") {
    group = "verification"
    description = "Runs Linux JVM integration tests against the built libnatsuyume_jni shared library."
    useJUnitPlatform()

    val jvmTestTask = tasks.named<Test>("jvmTest")
    testClassesDirs = jvmTestTask.get().testClassesDirs
    classpath = jvmTestTask.get().classpath
    include("**/*IntegrationTest.class")

    environment("LC_NUMERIC", "C")
    inputs.property("natsuyume.native.dir", nativeBuildDir.map { it.absolutePath })
    inputs.files(nativeBuildDir.map { it.resolve("libnatsuyume_jni.so") })

    doFirst {
        val dir = nativeBuildDir.get()
        val library = dir.resolve("libnatsuyume_jni.so")
        if (!library.isFile) {
            throw GradleException(
                "Missing native library '${library.absolutePath}'. " +
                    "Build it first with:\n" +
                    "  JAVA_HOME=/usr/lib/jvm/java-21-openjdk cmake -S native -B native/build-linux && " +
                    "cmake --build native/build-linux\n" +
                    "Or override with -Dnatsuyume.native.dir=<dir>.",
            )
        }
        systemProperty("java.library.path", dir.absolutePath)
    }
}
