package com.natsuyume.engine

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.internal.EngineResource
import com.natsuyume.engine.logging.EngineLogger
import com.natsuyume.engine.logging.LogLevel
import com.natsuyume.engine.logging.StdoutLogger
import com.natsuyume.engine.model.EngineConfig
import com.natsuyume.engine.model.Volume
import com.natsuyume.engine.state.EngineLifecycleState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class NatsuyumeEngineTest {
    private data class LogEntry(
        val level: LogLevel,
        val tag: String,
        val message: String,
        val throwable: Throwable?,
    )

    private class RecordingLogger(
        private val throwOnLog: Boolean = false,
    ) : EngineLogger {
        val entries = mutableListOf<LogEntry>()

        override fun log(level: LogLevel, tag: String, message: String, throwable: Throwable?) {
            entries.add(LogEntry(level, tag, message, throwable))
            if (throwOnLog) {
                throw RuntimeException("logger failure")
            }
        }
    }

    private class FakeResource(
        override val name: String,
        private val events: MutableList<String>,
        private val onInit: () -> EngineResult<Unit> = { EngineResult.Success(Unit) },
        private val onRelease: () -> EngineResult<Unit> = { EngineResult.Success(Unit) },
    ) : EngineResource {
        var initCount = 0
        var releaseCount = 0

        override fun initialize(): EngineResult<Unit> {
            initCount++
            events.add("init:$name")
            return onInit()
        }

        override fun release(): EngineResult<Unit> {
            releaseCount++
            events.add("release:$name")
            return onRelease()
        }
    }

    private fun testConfig(
        logger: EngineLogger = RecordingLogger(),
        minimumLogLevel: LogLevel = LogLevel.DEBUG,
    ) = EngineConfig(
        initialVolume = Volume.DEFAULT,
        logger = logger,
        minimumLogLevel = minimumLogLevel,
    )

    @Test
    fun defaultConfigAndInitialState() {
        val engine = NatsuyumeEngine()

        assertEquals(Volume.DEFAULT, engine.config.initialVolume)
        assertSame(StdoutLogger, engine.config.logger)
        assertEquals(LogLevel.INFO, engine.config.minimumLogLevel)
        assertEquals(EngineLifecycleState.Uninitialized, engine.lifecycleState)
    }

    @Test
    fun successfulOrderedInitializationAndLifoShutdown() {
        val events = mutableListOf<String>()
        val resources = listOf(
            FakeResource("A", events),
            FakeResource("B", events),
            FakeResource("C", events),
        )
        val engine = NatsuyumeEngine(testConfig(), resources)

        assertEquals(EngineResult.Success(Unit), engine.initialize())
        assertEquals(EngineLifecycleState.Ready, engine.lifecycleState)
        assertEquals(listOf("init:A", "init:B", "init:C"), events)

        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
        assertEquals(
            listOf("init:A", "init:B", "init:C", "release:C", "release:B", "release:A"),
            events,
        )
    }

    @Test
    fun initializationFailureRollsBackAttemptedResourcesIncludingFailingOneInLifoOrder() {
        val events = mutableListOf<String>()
        val initError = EngineError.Resource("B", "failed to acquire B")
        val a = FakeResource("A", events)
        val b = FakeResource("B", events, onInit = { EngineResult.Failure(initError) })
        val c = FakeResource("C", events)
        val engine = NatsuyumeEngine(testConfig(), listOf(a, b, c))

        val result = engine.initialize()
        val failure = assertIs<EngineResult.Failure>(result)
        assertSame(initError, failure.error)
        assertEquals(EngineLifecycleState.Failed(initError), engine.lifecycleState)

        // C was never initialized; B (failing resource) and A are rolled back in LIFO order
        assertEquals(listOf("init:A", "init:B", "release:B", "release:A"), events)
        assertEquals(0, c.initCount)
        assertEquals(0, c.releaseCount)
        assertEquals(1, b.releaseCount)
        assertEquals(1, a.releaseCount)
    }

    @Test
    fun repeatedInitializationIsRejectedInReadyFailedAndShutdown() {
        val readyEngine = NatsuyumeEngine(testConfig(), emptyList())
        assertEquals(EngineResult.Success(Unit), readyEngine.initialize())
        val readyRetry = assertIs<EngineResult.Failure>(readyEngine.initialize())
        assertIs<EngineError.InvalidState>(readyRetry.error)
        assertEquals(EngineLifecycleState.Ready, readyEngine.lifecycleState)

        val failedError = EngineError.Initialization("boom")
        val failedEngine = NatsuyumeEngine(
            testConfig(),
            listOf(FakeResource("A", mutableListOf(), onInit = { EngineResult.Failure(failedError) })),
        )
        assertIs<EngineResult.Failure>(failedEngine.initialize())
        val failedRetry = assertIs<EngineResult.Failure>(failedEngine.initialize())
        assertIs<EngineError.InvalidState>(failedRetry.error)
        assertEquals(EngineLifecycleState.Failed(failedError), failedEngine.lifecycleState)

        assertEquals(EngineResult.Success(Unit), readyEngine.shutdown())
        val shutdownRetry = assertIs<EngineResult.Failure>(readyEngine.initialize())
        assertIs<EngineError.InvalidState>(shutdownRetry.error)
        assertEquals(EngineLifecycleState.Shutdown, readyEngine.lifecycleState)
    }

    @Test
    fun shutdownBeforeInitializationTransitionsDirectlyToShutdown() {
        val events = mutableListOf<String>()
        val a = FakeResource("A", events)
        val engine = NatsuyumeEngine(testConfig(), listOf(a))

        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
        assertTrue(events.isEmpty())
        assertEquals(0, a.initCount)
        assertEquals(0, a.releaseCount)
        assertIs<EngineResult.Failure>(engine.initialize())
    }

    @Test
    fun repeatedShutdownIsIdempotentWithoutDoubleRelease() {
        val events = mutableListOf<String>()
        val a = FakeResource("A", events)
        val engine = NatsuyumeEngine(testConfig(), listOf(a))

        assertEquals(EngineResult.Success(Unit), engine.initialize())
        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(EngineResult.Success(Unit), engine.shutdown())

        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
        assertEquals(1, a.releaseCount)
    }

    @Test
    fun shutdownAfterInitializationFailureTransitionsToShutdownWithoutDoubleRelease() {
        val events = mutableListOf<String>()
        val a = FakeResource("A", events, onInit = { EngineResult.Failure(EngineError.Initialization("fail")) })
        val engine = NatsuyumeEngine(testConfig(), listOf(a))

        assertIs<EngineResult.Failure>(engine.initialize())
        assertEquals(1, a.releaseCount)

        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
        assertEquals(1, a.releaseCount)
    }

    @Test
    fun cleanupFailuresAreLoggedAndDoNotStopRemainingReleases() {
        val events = mutableListOf<String>()
        val logger = RecordingLogger()
        val errC = EngineError.Resource("C", "release C failed")
        val errA = EngineError.Resource("A", "release A failed")
        val resources = listOf(
            FakeResource("A", events, onRelease = { EngineResult.Failure(errA) }),
            FakeResource("B", events),
            FakeResource("C", events, onRelease = { EngineResult.Failure(errC) }),
        )
        val engine = NatsuyumeEngine(testConfig(logger), resources)
        assertEquals(EngineResult.Success(Unit), engine.initialize())

        val result = assertIs<EngineResult.Failure>(engine.shutdown())
        assertSame(errC, result.error)
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
        assertEquals(listOf("release:C", "release:B", "release:A"), events.drop(3))
        assertEquals(2, logger.entries.count { it.level == LogLevel.ERROR })
        // Subsequent shutdown is idempotent success
        assertEquals(EngineResult.Success(Unit), engine.shutdown())
    }

    @Test
    fun unexpectedInitializationExceptionRollsBackAndPropagatesWithSuppressedCleanupExceptions() {
        val events = mutableListOf<String>()
        val logger = RecordingLogger()
        val primary = IllegalStateException("init exploded")
        val cleanupExB = IllegalArgumentException("release B exploded")
        val cleanupExA = UnsupportedOperationException("release A exploded")

        val resources = listOf(
            FakeResource("A", events, onRelease = { throw cleanupExA }),
            FakeResource("B", events, onInit = { throw primary }, onRelease = { throw cleanupExB }),
            FakeResource("C", events),
        )
        val engine = NatsuyumeEngine(testConfig(logger), resources)

        val thrown = assertFailsWith<IllegalStateException> {
            engine.initialize()
        }
        assertSame(primary, thrown)
        assertEquals(listOf(cleanupExB, cleanupExA), thrown.suppressedExceptions)
        assertEquals(listOf("init:A", "init:B", "release:B", "release:A"), events)

        val finalState = assertIs<EngineLifecycleState.Failed>(engine.lifecycleState)
        assertSame(primary, finalState.error.cause)
        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
    }

    @Test
    fun selfSuppressionIsAvoidedWhenCleanupThrowsSameExceptionInstance() {
        val shared = IllegalStateException("same instance")
        val resources = listOf(
            FakeResource("A", mutableListOf(), onRelease = { throw shared }),
            FakeResource("B", mutableListOf(), onInit = { throw shared }, onRelease = { throw shared }),
        )
        val engine = NatsuyumeEngine(testConfig(), resources)

        val thrown = assertFailsWith<IllegalStateException> {
            engine.initialize()
        }
        assertSame(shared, thrown)
        assertTrue(thrown.suppressedExceptions.isEmpty())
    }

    @Test
    fun initErrorSupersededByCleanupExceptionLogsInitErrorAndPropagatesCleanupException() {
        val logger = RecordingLogger()
        val initError = EngineError.Initialization("init failed")
        val cleanupEx1 = IllegalStateException("release B failed")
        val cleanupEx2 = IllegalArgumentException("release A failed")

        val resources = listOf(
            FakeResource("A", mutableListOf(), onRelease = { throw cleanupEx2 }),
            FakeResource("B", mutableListOf(), onInit = { EngineResult.Failure(initError) }, onRelease = { throw cleanupEx1 }),
        )
        val engine = NatsuyumeEngine(testConfig(logger), resources)

        val thrown = assertFailsWith<IllegalStateException> {
            engine.initialize()
        }
        assertSame(cleanupEx1, thrown)
        assertEquals(listOf(cleanupEx2), thrown.suppressedExceptions)
        assertEquals(EngineLifecycleState.Failed(initError), engine.lifecycleState)
        assertTrue(logger.entries.any { it.level == LogLevel.ERROR && it.message.contains("init failed") })
    }

    @Test
    fun directShutdownCleanupExceptionPropagatesFirstAndSuppressesSubsequentWhileReachingShutdown() {
        val events = mutableListOf<String>()
        val exC = IllegalStateException("release C boom")
        val exA = IllegalArgumentException("release A boom")
        val resources = listOf(
            FakeResource("A", events, onRelease = { throw exA }),
            FakeResource("B", events),
            FakeResource("C", events, onRelease = { throw exC }),
        )
        val engine = NatsuyumeEngine(testConfig(), resources)
        assertEquals(EngineResult.Success(Unit), engine.initialize())

        val thrown = assertFailsWith<IllegalStateException> {
            engine.shutdown()
        }
        assertSame(exC, thrown)
        assertEquals(listOf(exA), thrown.suppressedExceptions)
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
        assertEquals(listOf("release:C", "release:B", "release:A"), events.drop(3))
        assertEquals(EngineResult.Success(Unit), engine.shutdown())
    }

    @Test
    fun loggerFailureDoesNotInterruptResourceCleanup() {
        val events = mutableListOf<String>()
        val throwingLogger = RecordingLogger(throwOnLog = true)
        val errB = EngineError.Resource("B", "release B failed")
        val resources = listOf(
            FakeResource("A", events),
            FakeResource("B", events, onRelease = { EngineResult.Failure(errB) }),
        )
        val engine = NatsuyumeEngine(testConfig(throwingLogger), resources)

        assertEquals(EngineResult.Success(Unit), engine.initialize())
        val result = assertIs<EngineResult.Failure>(engine.shutdown())
        assertSame(errB, result.error)
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
        assertEquals(listOf("init:A", "init:B", "release:B", "release:A"), events)
    }

    @Test
    fun minimumLogLevelFiltersLowerSeverityEntries() {
        val logger = RecordingLogger()
        val engine = NatsuyumeEngine(
            config = testConfig(logger = logger, minimumLogLevel = LogLevel.WARN),
            resources = emptyList(),
        )

        assertEquals(EngineResult.Success(Unit), engine.initialize())
        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertTrue(logger.entries.isEmpty())

        val infoLogger = RecordingLogger()
        val infoEngine = NatsuyumeEngine(
            config = testConfig(logger = infoLogger, minimumLogLevel = LogLevel.INFO),
            resources = emptyList(),
        )
        assertEquals(EngineResult.Success(Unit), infoEngine.initialize())
        assertEquals(EngineResult.Success(Unit), infoEngine.shutdown())
        assertEquals(2, infoLogger.entries.count { it.level == LogLevel.INFO })
    }

    @Test
    fun independentEngineInstancesDoNotAffectEachOther() {
        val eventsA = mutableListOf<String>()
        val eventsB = mutableListOf<String>()
        val engineA = NatsuyumeEngine(testConfig(), listOf(FakeResource("A", eventsA)))
        val engineB = NatsuyumeEngine(testConfig(), listOf(FakeResource("B", eventsB)))

        assertEquals(EngineResult.Success(Unit), engineA.initialize())
        assertEquals(EngineResult.Success(Unit), engineB.initialize())
        assertEquals(EngineResult.Success(Unit), engineA.shutdown())

        assertEquals(EngineLifecycleState.Shutdown, engineA.lifecycleState)
        assertEquals(EngineLifecycleState.Ready, engineB.lifecycleState)
        assertEquals(listOf("init:A", "release:A"), eventsA)
        assertEquals(listOf("init:B"), eventsB)
    }

    @Test
    fun reentrantCallsFromInitializeAndReleaseCallbacksReturnInvalidState() {
        lateinit var engine: NatsuyumeEngine
        var reentrantInitFromInit: EngineResult<Unit>? = null
        var reentrantShutdownFromInit: EngineResult<Unit>? = null
        var reentrantInitFromRelease: EngineResult<Unit>? = null
        var reentrantShutdownFromRelease: EngineResult<Unit>? = null

        val resource = FakeResource(
            name = "R",
            events = mutableListOf(),
            onInit = {
                reentrantInitFromInit = engine.initialize()
                reentrantShutdownFromInit = engine.shutdown()
                EngineResult.Success(Unit)
            },
            onRelease = {
                reentrantInitFromRelease = engine.initialize()
                reentrantShutdownFromRelease = engine.shutdown()
                EngineResult.Success(Unit)
            },
        )
        engine = NatsuyumeEngine(testConfig(), listOf(resource))

        assertEquals(EngineResult.Success(Unit), engine.initialize())
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(reentrantInitFromInit).error)
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(reentrantShutdownFromInit).error)

        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(reentrantInitFromRelease).error)
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(reentrantShutdownFromRelease).error)
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
    }
}
