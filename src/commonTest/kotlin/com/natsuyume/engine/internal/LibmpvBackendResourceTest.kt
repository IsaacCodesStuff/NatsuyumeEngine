package com.natsuyume.engine.internal

import com.natsuyume.engine.NatsuyumeEngine
import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.logging.EngineLogger
import com.natsuyume.engine.logging.LogLevel
import com.natsuyume.engine.model.EngineConfig
import com.natsuyume.engine.model.Volume
import com.natsuyume.engine.state.EngineLifecycleState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LibmpvBackendResourceTest {
    private object SilentLogger : EngineLogger {
        override fun log(level: LogLevel, tag: String, message: String, throwable: Throwable?) = Unit
    }

    private fun testConfig(volume: Volume = Volume.DEFAULT) = EngineConfig(
        initialVolume = volume,
        logger = SilentLogger,
        minimumLogLevel = LogLevel.DEBUG,
    )

    private class FakeMpvSession(
        private val onLoad: () -> EngineResult<Unit> = { EngineResult.Success(Unit) },
        private val onCreate: () -> EngineResult<Unit> = { EngineResult.Success(Unit) },
        private val onSetOption: (String, String) -> EngineResult<Unit> = { _, _ -> EngineResult.Success(Unit) },
        private val onInitialize: () -> EngineResult<Unit> = { EngineResult.Success(Unit) },
        private val onDestroy: () -> Unit = {},
    ) : MpvBootstrapSession {
        val events = mutableListOf<String>()
        val appliedOptions = mutableListOf<Pair<String, String>>()
        var destroyCount = 0

        override fun load(): EngineResult<Unit> {
            events.add("load")
            return onLoad()
        }

        override fun create(): EngineResult<Unit> {
            events.add("create")
            return onCreate()
        }

        override fun setOption(name: String, value: String): EngineResult<Unit> {
            events.add("setOption:$name=$value")
            appliedOptions.add(name to value)
            return onSetOption(name, value)
        }

        override fun initialize(): EngineResult<Unit> {
            events.add("initialize")
            return onInitialize()
        }

        override fun destroy() {
            destroyCount++
            events.add("destroy")
            onDestroy()
        }
    }

    @Test
    fun successfulBootstrapAppliesAudioOnlyOptionsAndInitialVolumeThenDestroysOnce() {
        val session = FakeMpvSession()
        val backend = LibmpvBackendResource(testConfig(Volume(0.375f)), session)
        val engine = NatsuyumeEngine(testConfig(Volume(0.375f)), listOf(backend))

        assertEquals(EngineResult.Success(Unit), engine.initialize())
        assertEquals(EngineLifecycleState.Ready, engine.lifecycleState)
        assertEquals(
            listOf(
                "vo" to "null",
                "vid" to "no",
                "audio-display" to "no",
                "volume" to "37.5",
            ),
            session.appliedOptions,
        )
        assertEquals(
            listOf(
                "load",
                "create",
                "setOption:vo=null",
                "setOption:vid=no",
                "setOption:audio-display=no",
                "setOption:volume=37.5",
                "initialize",
            ),
            session.events,
        )
        assertEquals(0, session.destroyCount)

        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
        assertEquals(1, session.destroyCount)

        // Repeated shutdown and direct release must not double-destroy
        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(EngineResult.Success(Unit), backend.release())
        assertEquals(1, session.destroyCount)
    }

    @Test
    fun initialVolumeFormattingIsLocaleIndependentAndExact() {
        assertEquals("0", formatMpvVolume(Volume.MUTED))
        assertEquals("80", formatMpvVolume(Volume.DEFAULT))
        assertEquals("100", formatMpvVolume(Volume.MAX))
        assertEquals("29", formatMpvVolume(Volume(0.29f)))
        assertEquals("37.5", formatMpvVolume(Volume(0.375f)))
        assertEquals("12.345", formatMpvVolume(Volume(0.12345f)))
        assertEquals("0.0001", formatMpvVolume(Volume(0.000001f)))
        assertTrue(formatMpvVolume(Volume(0.55f)).all { it in '0'..'9' || it == '.' })
    }

    @Test
    fun loadFailureReturnsPlatformErrorWithoutCreateOrDestroy() {
        val loadError = EngineError.Platform("JVM", "libnatsuyume_jni missing")
        val session = FakeMpvSession(onLoad = { EngineResult.Failure(loadError) })
        val backend = LibmpvBackendResource(testConfig(), session)
        val engine = NatsuyumeEngine(testConfig(), listOf(backend))

        val failure = assertIs<EngineResult.Failure>(engine.initialize())
        assertSame(loadError, failure.error)
        assertEquals(EngineLifecycleState.Failed(loadError), engine.lifecycleState)
        assertEquals(listOf("load"), session.events)
        assertEquals(0, session.destroyCount)

        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(0, session.destroyCount)
    }

    @Test
    fun createFailureReturnsInitializationErrorAndRollsBackSafely() {
        val createError = EngineError.Initialization("LC_NUMERIC incompatible")
        val session = FakeMpvSession(onCreate = { EngineResult.Failure(createError) })
        val backend = LibmpvBackendResource(testConfig(), session)
        val engine = NatsuyumeEngine(testConfig(), listOf(backend))

        val failure = assertIs<EngineResult.Failure>(engine.initialize())
        assertSame(createError, failure.error)
        assertEquals(EngineLifecycleState.Failed(createError), engine.lifecycleState)
        assertEquals(listOf("load", "create", "destroy"), session.events)
        assertEquals(1, session.destroyCount)

        // Shutdown after failed init must not double-destroy
        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
        assertEquals(1, session.destroyCount)
    }

    @Test
    fun optionFailureStopsConfigurationSkipsInitializeAndDestroysHandleOnce() {
        val optionError = EngineError.Backend(code = -5, operation = "mpv_set_option_string:vid", message = "option not found")
        val session = FakeMpvSession(
            onSetOption = { name, _ ->
                if (name == "vid") EngineResult.Failure(optionError) else EngineResult.Success(Unit)
            },
        )
        val backend = LibmpvBackendResource(testConfig(), session)
        val engine = NatsuyumeEngine(testConfig(), listOf(backend))

        val failure = assertIs<EngineResult.Failure>(engine.initialize())
        assertSame(optionError, failure.error)
        assertEquals(
            listOf("load", "create", "setOption:vo=null", "setOption:vid=no", "destroy"),
            session.events,
        )
        assertEquals(1, session.destroyCount)
        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(1, session.destroyCount)
    }

    @Test
    fun initializeFailureReturnsBackendErrorAndDestroysHandleOnce() {
        val initError = EngineError.Backend(code = -14, operation = "mpv_initialize", message = "audio init failed")
        val session = FakeMpvSession(onInitialize = { EngineResult.Failure(initError) })
        val backend = LibmpvBackendResource(testConfig(), session)
        val engine = NatsuyumeEngine(testConfig(), listOf(backend))

        val failure = assertIs<EngineResult.Failure>(engine.initialize())
        assertSame(initError, failure.error)
        assertEquals(1, session.destroyCount)
        assertEquals("destroy", session.events.last())
        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(1, session.destroyCount)
    }

    @Test
    fun nonAsciiAndNulOptionsAreRejectedBeforeReachingNativeSession() {
        val session = FakeMpvSession()
        val nonAsciiBackend = LibmpvBackendResource(
            config = testConfig(),
            session = session,
            options = listOf("vo" to "nüll"),
        )
        val engine1 = NatsuyumeEngine(testConfig(), listOf(nonAsciiBackend))
        val fail1 = assertIs<EngineResult.Failure>(engine1.initialize())
        assertIs<EngineError.InvalidArgument>(fail1.error)
        assertTrue(session.appliedOptions.isEmpty())
        assertEquals(1, session.destroyCount)

        val nulSession = FakeMpvSession()
        val nulBackend = LibmpvBackendResource(
            config = testConfig(),
            session = nulSession,
            options = listOf("vo\u0000x" to "null"),
        )
        val engine2 = NatsuyumeEngine(testConfig(), listOf(nulBackend))
        val fail2 = assertIs<EngineResult.Failure>(engine2.initialize())
        assertIs<EngineError.InvalidArgument>(fail2.error)
        assertTrue(nulSession.appliedOptions.isEmpty())
        assertEquals(1, nulSession.destroyCount)
    }

    @Test
    fun unexpectedExceptionDuringBootstrapRollsBackAndPropagatesWithSuppressedDestroyException() {
        val primary = IllegalStateException("unexpected create error")
        val cleanupEx = RuntimeException("unexpected destroy error")
        val session = FakeMpvSession(
            onCreate = { throw primary },
            onDestroy = { throw cleanupEx },
        )
        val backend = LibmpvBackendResource(testConfig(), session)
        val engine = NatsuyumeEngine(testConfig(), listOf(backend))

        val thrown = assertFailsWith<IllegalStateException> {
            engine.initialize()
        }
        assertSame(primary, thrown)
        assertEquals(listOf(cleanupEx), thrown.suppressedExceptions)
        assertEquals(1, session.destroyCount)
        assertIs<EngineLifecycleState.Failed>(engine.lifecycleState)
        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(1, session.destroyCount)
    }

    @Test
    fun repeatedDirectReleaseIsIdempotent() {
        val session = FakeMpvSession()
        val backend = LibmpvBackendResource(testConfig(), session)

        assertEquals(EngineResult.Success(Unit), backend.initialize())
        assertEquals(EngineResult.Success(Unit), backend.release())
        assertEquals(EngineResult.Success(Unit), backend.release())
        assertEquals(1, session.destroyCount)
    }

    @Test
    fun releaseBeforeInitializePreventsLibraryLoadAndCreation() {
        val session = FakeMpvSession()
        val backend = LibmpvBackendResource(testConfig(), session)

        assertEquals(EngineResult.Success(Unit), backend.release())
        val failure = assertIs<EngineResult.Failure>(backend.initialize())
        val stateError = assertIs<EngineError.InvalidState>(failure.error)
        assertEquals("Released", stateError.currentState)
        assertTrue(session.events.isEmpty())
        assertEquals(0, session.destroyCount)
    }

    @Test
    fun lcNumericCompatibilityAcceptsOnlyCAndPosix() {
        assertTrue(isCompatibleLcNumeric("C"))
        assertTrue(isCompatibleLcNumeric("POSIX"))
        assertFalse(isCompatibleLcNumeric(null))
        assertFalse(isCompatibleLcNumeric(""))
        assertFalse(isCompatibleLcNumeric("en_US.UTF-8"))
        assertFalse(isCompatibleLcNumeric("C.UTF-8"))
    }
}
