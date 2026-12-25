package com.natsuyume.engine

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.internal.JvmMpvBootstrapSession
import com.natsuyume.engine.internal.MpvNativeBridge
import com.natsuyume.engine.internal.MpvRawEvent
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MpvNativePrimitivesIntegrationTest {
    private fun createInitializedSession(): JvmMpvBootstrapSession {
        val session = JvmMpvBootstrapSession()
        try {
            assertEquals(EngineResult.Success(Unit), session.load())
            assertEquals(EngineResult.Success(Unit), session.create())
            assertEquals(EngineResult.Success(Unit), session.setOption("vo", "null"))
            assertEquals(EngineResult.Success(Unit), session.setOption("vid", "no"))
            assertEquals(EngineResult.Success(Unit), session.setOption("audio-display", "no"))
            assertEquals(EngineResult.Success(Unit), session.setOption("ao", "null"))
            assertEquals(EngineResult.Success(Unit), session.initialize())
            return session
        } catch (primary: Throwable) {
            try {
                session.destroy()
            } catch (cleanup: Throwable) {
                if (primary !== cleanup) {
                    primary.addSuppressed(cleanup)
                }
            }
            throw primary
        }
    }

    @Test
    fun jniGuardsRejectReservedRequestIdsNullHandlesAndEmbeddedNulBytes() {
        assertEquals(EngineResult.Success(Unit), MpvNativeBridge.ensureLoaded())
        val event = MpvRawEvent().apply { eventId = MpvNativeBridge.MPV_EVENT_FILE_LOADED }

        assertEquals(-4, MpvNativeBridge.nativeLoadFileAsync(0L, 1L, "/music/a.wav".encodeToByteArray(), "replace"))
        assertEquals(-4, MpvNativeBridge.nativeCommandAsync(0L, 1L, arrayOf("stop")))
        assertEquals(-4, MpvNativeBridge.nativeSetPropertyFlagAsync(0L, 1L, "pause", true))
        assertEquals(-4, MpvNativeBridge.nativeObserveProperty(0L, 1L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG))
        assertEquals(-4, MpvNativeBridge.nativeWaitEvent(0L, 0.0, event))
        assertEquals(MpvNativeBridge.MPV_EVENT_NONE, event.eventId)

        // Direct JNI rejects negative (infinite) and over-max timeouts
        event.eventId = MpvNativeBridge.MPV_EVENT_FILE_LOADED
        assertEquals(-4, MpvNativeBridge.nativeWaitEvent(0L, -1.0, event))
        assertEquals(MpvNativeBridge.MPV_EVENT_NONE, event.eventId)
        event.eventId = MpvNativeBridge.MPV_EVENT_FILE_LOADED
        assertEquals(
            -4,
            MpvNativeBridge.nativeWaitEvent(0L, MpvNativeBridge.MAX_WAIT_TIMEOUT_SECONDS + 1.0, event),
        )
        assertEquals(MpvNativeBridge.MPV_EVENT_NONE, event.eventId)

        // Safe no-ops for void primitives with null handle / zero requestId
        MpvNativeBridge.nativeWakeup(0L)
        MpvNativeBridge.nativeAbortAsyncCommand(0L, 1L)

        val session = createInitializedSession()
        try {
            val bad = assertIs<EngineResult.Failure>(
                session.loadFileAsync(1L, "/music/bad\u0000.wav"),
            )
            assertIs<EngineError.InvalidArgument>(bad.error)

            // Every accepted observe format succeeds against real libmpv
            assertEquals(
                EngineResult.Success(Unit),
                session.observeProperty(1L, "pause", MpvNativeBridge.MPV_FORMAT_NONE),
            )
            assertEquals(
                EngineResult.Success(Unit),
                session.observeProperty(2L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG),
            )
            assertEquals(
                EngineResult.Success(Unit),
                session.observeProperty(3L, "volume", MpvNativeBridge.MPV_FORMAT_DOUBLE),
            )

            // Unsupported observe formats are rejected
            for (format in listOf(
                MpvNativeBridge.MPV_FORMAT_INT64,
                MpvNativeBridge.MPV_FORMAT_STRING,
                MpvNativeBridge.MPV_FORMAT_NODE_MAP,
            )) {
                val unsupported = assertIs<EngineResult.Failure>(
                    session.observeProperty(4L, "pause", format),
                )
                assertIs<EngineError.InvalidArgument>(unsupported.error)
            }
        } finally {
            session.destroy()
        }
    }

    @Test
    fun observeDoubleAndNonePropertiesCopyExpectedFieldsIntoRawEvent() {
        val session = createInitializedSession()
        val event = MpvRawEvent()
        try {
            assertEquals(
                EngineResult.Success(Unit),
                session.observeProperty(11L, "pause", MpvNativeBridge.MPV_FORMAT_NONE),
            )
            assertEquals(
                EngineResult.Success(Unit),
                session.observeProperty(12L, "volume", MpvNativeBridge.MPV_FORMAT_DOUBLE),
            )

            var sawNone = false
            var sawDouble = false
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline && !(sawNone && sawDouble)) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, event))
                if (event.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE) {
                    when (event.replyUserdata) {
                        11L -> {
                            assertEquals("pause", event.propertyName)
                            assertEquals(MpvNativeBridge.MPV_FORMAT_NONE, event.propertyFormat)
                            assertEquals(0.0, event.doubleValue)
                            assertFalse(event.flagValue)
                            sawNone = true
                        }

                        12L -> {
                            assertEquals("volume", event.propertyName)
                            assertEquals(MpvNativeBridge.MPV_FORMAT_DOUBLE, event.propertyFormat)
                            assertEquals(100.0, event.doubleValue)
                            sawDouble = true
                        }
                    }
                }
            }
            assertTrue(sawNone, "Expected initial MPV_FORMAT_NONE observation for pause")
            assertTrue(sawDouble, "Expected initial MPV_FORMAT_DOUBLE observation for volume")
        } finally {
            session.destroy()
        }
    }

    @Test
    fun preEntryWakeupIsPreservedByLibmpvAndReturnsPromptly() {
        val session = createInitializedSession()
        val event = MpvRawEvent()
        try {
            // Drain initial startup events so queue is empty.
            while (true) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.0, event))
                if (event.eventId == MpvNativeBridge.MPV_EVENT_NONE) break
            }

            // Issue wakeup BEFORE entering waitEvent() (deterministic pre-entry race check).
            assertTrue(session.wakeup())

            val startNs = System.nanoTime()
            assertEquals(EngineResult.Success(Unit), session.waitEvent(MpvNativeBridge.MAX_WAIT_TIMEOUT_SECONDS, event))
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            assertTrue(
                elapsedMs < 1_000L,
                "Expected pre-entry wakeup to return promptly (<1000ms), took ${elapsedMs}ms",
            )
        } finally {
            session.destroy()
        }
    }

    /**
     * Verifies that a concurrent `waitEvent()` loop and `destroy()` complete cleanly, the reader
     * thread exits within a bounded join, and post-destroy operations are rejected.
     *
     * Note: Without production-only hooks or sleeps, this integration test does not prove that the
     * reader had already entered native `mpv_wait_event()` when `destroy()` ran; deterministic
     * lease ordering and pre-entry wakeup handling are covered by `MpvHandleGateTest`.
     */
    @Test
    fun concurrentWaitEventLoopAndDestroyCompleteCleanly() {
        val session = createInitializedSession()
        val loopEntered = CountDownLatch(1)
        val loopFinished = CountDownLatch(1)
        val stopping = java.util.concurrent.atomic.AtomicBoolean(false)
        val lastResult = AtomicReference<EngineResult<Unit>>()
        val observedEvent = MpvRawEvent()
        val thrown = AtomicReference<Throwable?>()

        val readerThread = Thread {
            try {
                // Drain initial async startup events before starting the bounded wait loop.
                while (!stopping.get()) {
                    val res = session.waitEvent(0.0, observedEvent)
                    lastResult.set(res)
                    if (res is EngineResult.Failure || observedEvent.eventId == MpvNativeBridge.MPV_EVENT_NONE) {
                        break
                    }
                }
                loopEntered.countDown()
                // Handle any delayed async startup events until stopping is set and wakeup()/destroy() returns.
                while (!stopping.get()) {
                    val res = session.waitEvent(MpvNativeBridge.MAX_WAIT_TIMEOUT_SECONDS, observedEvent)
                    lastResult.set(res)
                    if (res is EngineResult.Failure) {
                        break
                    }
                }
            } catch (t: Throwable) {
                thrown.compareAndSet(null, t)
            } finally {
                loopFinished.countDown()
            }
        }

        var primaryFailure: Throwable? = null
        try {
            readerThread.start()
            assertTrue(loopEntered.await(5, TimeUnit.SECONDS))

            // Trigger shutdown: destroy() transitions Active -> Closing, invokes nativeWakeup()
            // via a closing-capable lease, waits for any active waitEvent() lease to exit,
            // and destroys the native handle once.
            stopping.set(true)
            session.destroy()
            assertTrue(loopFinished.await(5, TimeUnit.SECONDS))
        } catch (t: Throwable) {
            primaryFailure = t
            throw t
        } finally {
            stopping.set(true)
            try {
                session.destroy()
            } catch (cleanup: Throwable) {
                if (primaryFailure == null) {
                    primaryFailure = cleanup
                    throw cleanup
                } else if (primaryFailure !== cleanup) {
                    primaryFailure.addSuppressed(cleanup)
                }
            } finally {
                readerThread.join(5_000)
                if (readerThread.isAlive) {
                    val aliveError = IllegalStateException(
                        "Reader thread remained alive after session.destroy() and 5000ms join",
                    )
                    if (primaryFailure == null) {
                        throw aliveError
                    } else if (primaryFailure !== aliveError) {
                        primaryFailure.addSuppressed(aliveError)
                    }
                }
            }
        }

        assertNull(thrown.get())
        assertEquals(EngineResult.Success(Unit), lastResult.get())
        assertFalse(observedEvent.hasEntryId)
        assertFalse(readerThread.isAlive)

        // Post-destroy operations are rejected cleanly
        assertIs<EngineError.InvalidState>(
            assertIs<EngineResult.Failure>(session.waitEvent(0.0, observedEvent)).error,
        )
        assertFalse(session.wakeup())
    }

    @Test
    fun observeSetPropertyAndCommandAsyncCopyFieldsIntoReusableRawEventWithoutCarryover() {
        val session = createInitializedSession()
        val event = MpvRawEvent()
        try {
            assertEquals(
                EngineResult.Success(Unit),
                session.observeProperty(10L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG),
            )
            assertEquals(
                EngineResult.Success(Unit),
                session.setPropertyFlagAsync(20L, "pause", true),
            )
            assertEquals(
                EngineResult.Success(Unit),
                session.commandAsync(30L, arrayOf("stop")),
            )

            var sawPauseProp = false
            var sawSetPropReply = false
            var sawCommandReply = false
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline && !(sawPauseProp && sawSetPropReply && sawCommandReply)) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, event))
                when (event.eventId) {
                    MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE -> {
                        if (event.replyUserdata == 10L && event.propertyName == "pause") {
                            assertEquals(MpvNativeBridge.MPV_FORMAT_FLAG, event.propertyFormat)
                            assertFalse(event.hasEntryId)
                            if (event.flagValue) {
                                sawPauseProp = true
                            }
                        }
                    }

                    MpvNativeBridge.MPV_EVENT_SET_PROPERTY_REPLY -> {
                        if (event.replyUserdata == 20L) {
                            assertEquals(0, event.errorCode)
                            assertFalse(event.hasEntryId)
                            assertNull(event.propertyName)
                            sawSetPropReply = true
                        }
                    }

                    MpvNativeBridge.MPV_EVENT_COMMAND_REPLY -> {
                        if (event.replyUserdata == 30L) {
                            assertEquals(0, event.errorCode)
                            assertFalse(event.hasEntryId)
                            assertNull(event.propertyName)
                            sawCommandReply = true
                        }
                    }
                }
            }

            assertTrue(sawPauseProp, "Expected observed pause=true property change event")
            assertTrue(sawSetPropReply, "Expected SET_PROPERTY_REPLY matching requestId=20")
            assertTrue(sawCommandReply, "Expected COMMAND_REPLY matching requestId=30")

            // Verify reusing the same DTO resets all fields when polling an empty queue
            event.eventId = MpvNativeBridge.MPV_EVENT_FILE_LOADED
            event.propertyName = "stale"
            event.hasEntryId = true
            event.entryId = 999L
            event.commandResultSummary = "stale"
            assertEquals(EngineResult.Success(Unit), session.waitEvent(0.0, event))
            if (event.eventId == MpvNativeBridge.MPV_EVENT_NONE) {
                assertNull(event.propertyName)
                assertFalse(event.hasEntryId)
                assertEquals(0L, event.entryId)
                assertNull(event.commandResultSummary)
            }
        } finally {
            session.destroy()
        }
    }

    @Test
    fun loadFileAsyncAcceptsNonAsciiUtf8PathAndCopiesReply() {
        val tempDir = Files.createTempDirectory("natsuyume-m522-")
        val missingUnicodePath = tempDir.resolve("夏夢_missing_🎵.wav").toAbsolutePath().toString()
        val session = createInitializedSession()
        val event = MpvRawEvent()
        try {
            // Submission accepts valid strict UTF-8 path (file existence is checked asynchronously by libmpv)
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(40L, missingUnicodePath, "replace"))

            var sawReply = false
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline && !sawReply) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, event))
                if (event.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && event.replyUserdata == 40L) {
                    assertEquals(0, event.errorCode)
                    sawReply = true
                }
            }
            assertTrue(sawReply, "Expected COMMAND_REPLY for loadfile requestId=40")
        } finally {
            session.destroy()
            Files.deleteIfExists(tempDir)
        }
    }
}
