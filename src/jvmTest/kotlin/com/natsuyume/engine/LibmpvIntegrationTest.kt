package com.natsuyume.engine

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.internal.LibmpvBackendResource
import com.natsuyume.engine.internal.JvmMpvBootstrapSession
import com.natsuyume.engine.internal.MpvBootstrapSession
import com.natsuyume.engine.internal.MpvNativeBridge
import com.natsuyume.engine.logging.EngineLogger
import com.natsuyume.engine.logging.LogLevel
import com.natsuyume.engine.model.EngineConfig
import com.natsuyume.engine.model.Volume
import com.natsuyume.engine.state.EngineLifecycleState
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LibmpvIntegrationTest {
    private object SilentLogger : EngineLogger {
        override fun log(level: LogLevel, tag: String, message: String, throwable: Throwable?) = Unit
    }

    private fun testConfig(volume: Volume = Volume.DEFAULT) = EngineConfig(
        initialVolume = volume,
        logger = SilentLogger,
        minimumLogLevel = LogLevel.DEBUG,
    )

    @Test
    fun nativeLibraryLoadsAndReportsCompatibleMpvClientApiVersion() {
        val loaded = MpvNativeBridge.ensureLoaded()
        assertIs<EngineResult.Success<Unit>>(loaded)

        val apiVersion = MpvNativeBridge.nativeClientApiVersion()
        val major = (apiVersion ushr 16) and 0xFFFF
        assertEquals(2L, major, "Expected libmpv client API major version 2, got $major (raw=$apiVersion)")

        val lcNumeric = MpvNativeBridge.nativeGetLcNumeric()
        assertTrue(
            lcNumeric == "C" || lcNumeric == "POSIX",
            "Expected LC_NUMERIC=C or POSIX for native integration tests, got '$lcNumeric'",
        )
    }

    @Test
    fun publicEngineInitializesRealLibmpvAndShutsDownDeterministically() {
        val localeBefore = Locale.getDefault()
        val engine = NatsuyumeEngine(testConfig(Volume(0.5f)))
        assertEquals(EngineLifecycleState.Uninitialized, engine.lifecycleState)

        assertEquals(EngineResult.Success(Unit), engine.initialize())
        assertEquals(EngineLifecycleState.Ready, engine.lifecycleState)
        assertEquals(localeBefore, Locale.getDefault(), "Java default locale must remain preserved")

        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)

        // Repeated shutdown is idempotent
        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)

        // Re-initialization after shutdown is rejected
        val retry = assertIs<EngineResult.Failure>(engine.initialize())
        assertIs<EngineError.InvalidState>(retry.error)
    }

    @Test
    fun repeatedSequentialEngineInitAndShutdownCyclesSucceed() {
        repeat(20) { cycle ->
            val engine = NatsuyumeEngine(testConfig(Volume((cycle % 11) / 10f)))
            assertEquals(EngineResult.Success(Unit), engine.initialize(), "Cycle $cycle initialize failed")
            assertEquals(EngineLifecycleState.Ready, engine.lifecycleState)
            assertEquals(EngineResult.Success(Unit), engine.shutdown(), "Cycle $cycle shutdown failed")
            assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
        }
    }

    @Test
    fun twoIndependentEngineInstancesOwnIndependentHandles() {
        val engineA = NatsuyumeEngine(testConfig(Volume(0.25f)))
        val engineB = NatsuyumeEngine(testConfig(Volume(0.75f)))

        assertEquals(EngineResult.Success(Unit), engineA.initialize())
        assertEquals(EngineResult.Success(Unit), engineB.initialize())
        assertEquals(EngineLifecycleState.Ready, engineA.lifecycleState)
        assertEquals(EngineLifecycleState.Ready, engineB.lifecycleState)

        assertEquals(EngineResult.Success(Unit), engineA.shutdown())
        assertEquals(EngineLifecycleState.Shutdown, engineA.lifecycleState)
        assertEquals(EngineLifecycleState.Ready, engineB.lifecycleState)

        assertEquals(EngineResult.Success(Unit), engineB.shutdown())
        assertEquals(EngineLifecycleState.Shutdown, engineB.lifecycleState)
    }

    @Test
    fun concurrentShutdownOfRealLibmpvEngineIsSafeAndWaitsForCompletion() {
        val engine = NatsuyumeEngine(testConfig())
        assertEquals(EngineResult.Success(Unit), engine.initialize())

        val callers = 4
        val startGate = CountDownLatch(1)
        val done = CountDownLatch(callers)
        val results = Collections.synchronizedList(mutableListOf<EngineResult<Unit>>())
        val observedStates = Collections.synchronizedList(mutableListOf<EngineLifecycleState>())
        val thrown = AtomicReference<Throwable?>()

        val threads = (0 until callers).map {
            Thread {
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    results.add(engine.shutdown())
                    observedStates.add(engine.lifecycleState)
                } catch (t: Throwable) {
                    thrown.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
        }
        threads.forEach { it.start() }
        startGate.countDown()

        assertTrue(done.await(10, TimeUnit.SECONDS))
        threads.forEach { it.join(5000) }

        assertEquals(null, thrown.get())
        assertEquals(List(callers) { EngineResult.Success(Unit) }, results.toList())
        assertEquals(List(callers) { EngineLifecycleState.Shutdown }, observedStates.toList())
    }

    @Test
    fun invalidOptionFailureDuringBootstrapRollsBackNativeHandleCleanly() {
        val config = testConfig()
        val backend = LibmpvBackendResource(
            config = config,
            session = JvmMpvBootstrapSession(),
            options = listOf(
                "vo" to "null",
                "vid" to "no",
                "audio-display" to "no",
                "natsuyume-nonexistent-option" to "invalid",
            ),
        )
        val engine = NatsuyumeEngine(config, listOf(backend))

        val failure = assertIs<EngineResult.Failure>(engine.initialize())
        val backendError = assertIs<EngineError.Backend>(failure.error)
        assertEquals(-5, backendError.code, "Expected MPV_ERROR_OPTION_NOT_FOUND (-5), got ${backendError.code}: ${backendError.message}")
        assertEquals("mpv_set_option_string:natsuyume-nonexistent-option", backendError.operation)
        assertIs<EngineLifecycleState.Failed>(engine.lifecycleState)

        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
    }

    @Test
    fun concurrentShutdownDuringActiveBackendInitializeWaitsAndDestroysOnceWithoutOverlap() {
        val delegate = JvmMpvBootstrapSession()
        val initEntered = CountDownLatch(1)
        val allowInitProceed = CountDownLatch(1)
        val shutdownWaiting = CountDownLatch(1)
        val shutdownReturned = CountDownLatch(1)
        val inInitialize = AtomicBoolean(false)
        val overlapDetected = AtomicBoolean(false)
        val destroyCount = AtomicInteger(0)

        val trackedSession = object : MpvBootstrapSession {
            override fun load(): EngineResult<Unit> = delegate.load()
            override fun create(): EngineResult<Unit> = delegate.create()
            override fun setOption(name: String, value: String): EngineResult<Unit> =
                delegate.setOption(name, value)

            override fun initialize(): EngineResult<Unit> {
                inInitialize.set(true)
                try {
                    initEntered.countDown()
                    check(allowInitProceed.await(5, TimeUnit.SECONDS))
                    return delegate.initialize()
                } finally {
                    inInitialize.set(false)
                }
            }

            override fun destroy() {
                if (inInitialize.get()) {
                    overlapDetected.set(true)
                }
                destroyCount.incrementAndGet()
                delegate.destroy()
            }
        }

        val config = testConfig()
        val engine = NatsuyumeEngine(config, listOf(LibmpvBackendResource(config, trackedSession)))
        engine.onShutdownWaiting = { shutdownWaiting.countDown() }

        val initResult = AtomicReference<EngineResult<Unit>>()
        val shutdownResult = AtomicReference<EngineResult<Unit>>()
        val shutdownSawState = AtomicReference<EngineLifecycleState>()

        val initThread = Thread { initResult.set(engine.initialize()) }
        val shutdownThread = Thread {
            shutdownResult.set(engine.shutdown())
            shutdownSawState.set(engine.lifecycleState)
            shutdownReturned.countDown()
        }

        try {
            initThread.start()
            assertTrue(initEntered.await(5, TimeUnit.SECONDS))

            shutdownThread.start()
            assertTrue(shutdownWaiting.await(5, TimeUnit.SECONDS))
            assertEquals(0, destroyCount.get(), "destroy() must not run while initialize() is active")

            allowInitProceed.countDown()
            assertTrue(shutdownReturned.await(10, TimeUnit.SECONDS))
        } finally {
            allowInitProceed.countDown()
            initThread.join(5000)
            shutdownThread.join(5000)
        }

        assertEquals(false, overlapDetected.get(), "release()/destroy() overlapped active initialize()")
        assertEquals(1, destroyCount.get())
        assertEquals(EngineResult.Success(Unit), shutdownResult.get())
        assertEquals(EngineLifecycleState.Shutdown, shutdownSawState.get())
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(initResult.get()).error)
    }

    @Test
    fun incompatibleLcNumericInRealChildJvmReturnsInitializationError() {
        val loaded = MpvNativeBridge.ensureLoaded()
        assertIs<EngineResult.Success<Unit>>(loaded)

        val nativeDir = System.getProperty("java.library.path")
        val javaHome = System.getProperty("java.home")
        val javaBin = "$javaHome/bin/java"
        val classpath = System.getProperty("java.class.path")

        val processBuilder = ProcessBuilder(
            javaBin,
            "-Djava.library.path=$nativeDir",
            "-cp",
            classpath,
            "com.natsuyume.engine.LcNumericCheckMainKt",
        )
        processBuilder.environment()["LC_NUMERIC"] = "en_US.UTF-8"
        processBuilder.redirectErrorStream(true)

        val process = processBuilder.start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()

        assertEquals(0, exitCode, "Child JVM check failed (exit=$exitCode):\n$output")
        assertTrue(output.contains("OK_LC_NUMERIC_REJECTED"), "Unexpected child output:\n$output")
    }
}
