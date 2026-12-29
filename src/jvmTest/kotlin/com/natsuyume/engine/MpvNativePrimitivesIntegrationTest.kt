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
        assertEquals(-4, MpvNativeBridge.nativeGetPropertyAsync(0L, 1L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG))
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
            assertEquals(
                EngineResult.Success(Unit),
                session.observeProperty(4L, "playlist-count", MpvNativeBridge.MPV_FORMAT_INT64),
            )

            // Unsupported observe formats are rejected
            for (format in listOf(
                MpvNativeBridge.MPV_FORMAT_STRING,
                MpvNativeBridge.MPV_FORMAT_NODE_MAP,
            )) {
                val unsupported = assertIs<EngineResult.Failure>(
                    session.observeProperty(5L, "pause", format),
                )
                assertIs<EngineError.InvalidArgument>(unsupported.error)
            }

            // getPropertyAsync rejects MPV_FORMAT_NONE and unsupported formats
            for (format in listOf(
                MpvNativeBridge.MPV_FORMAT_NONE,
                MpvNativeBridge.MPV_FORMAT_STRING,
                MpvNativeBridge.MPV_FORMAT_NODE_MAP,
            )) {
                val unsupported = assertIs<EngineResult.Failure>(
                    session.getPropertyAsync(6L, "pause", format),
                )
                assertIs<EngineError.InvalidArgument>(unsupported.error)
            }

            // Direct JNI guard rejects reserved requestId=0 and MPV_FORMAT_NONE on getPropertyAsync
            assertEquals(-4, MpvNativeBridge.nativeGetPropertyAsync(0L, 0L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG))
            assertEquals(-4, MpvNativeBridge.nativeGetPropertyAsync(0L, 1L, "pause", MpvNativeBridge.MPV_FORMAT_NONE))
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

    @Test
    fun endFileErrorCodeIsCopiedSeparatelyFromEventErrorAndResetOnReuse() {
        val tempDir = Files.createTempDirectory("natsuyume-m54a-enderr-")
        val missingPath = tempDir.resolve("definitely_missing.wav").toAbsolutePath().toString()
        val session = createInitializedSession()
        val event = MpvRawEvent()
        try {
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(50L, missingPath, "replace"))

            var sawReply = false
            var sawEndFileError = false
            var observedEndErrorCode = 0
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline && !(sawReply && sawEndFileError)) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, event))
                when (event.eventId) {
                    MpvNativeBridge.MPV_EVENT_COMMAND_REPLY -> {
                        if (event.replyUserdata == 50L) {
                            assertEquals(0, event.errorCode)
                            assertEquals(0, event.endErrorCode)
                            sawReply = true
                        }
                    }

                    MpvNativeBridge.MPV_EVENT_END_FILE -> {
                        if (event.endReason == MpvNativeBridge.MPV_END_FILE_REASON_ERROR) {
                            assertEquals(0, event.errorCode, "mpv_event.error must remain distinct from mpv_event_end_file.error")
                            assertTrue(
                                event.endErrorCode < 0,
                                "Expected negative mpv_error in endErrorCode, got ${event.endErrorCode}",
                            )
                            observedEndErrorCode = event.endErrorCode
                            sawEndFileError = true
                        }
                    }
                }
            }
            assertTrue(sawReply, "Expected COMMAND_REPLY for missing file")
            assertTrue(sawEndFileError, "Expected END_FILE(ERROR) for missing file")
            println("[M5.4a END_FILE] endErrorCode=$observedEndErrorCode (${MpvNativeBridge.nativeErrorString(observedEndErrorCode)})")

            // Drain any remaining queued events, then verify DTO reuse resets endErrorCode & int64Value
            event.endErrorCode = -13
            event.int64Value = 999L
            var sawNone = false
            val drainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < drainDeadline) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.0, event))
                if (event.eventId == MpvNativeBridge.MPV_EVENT_NONE) {
                    assertEquals(0, event.endErrorCode)
                    assertEquals(0L, event.int64Value)
                    sawNone = true
                    break
                }
                event.endErrorCode = -13
                event.int64Value = 999L
            }
            assertTrue(sawNone, "Expected MPV_EVENT_NONE while verifying DTO reset")
        } finally {
            session.destroy()
            Files.deleteIfExists(tempDir)
        }
    }

    @Test
    fun getPropertyAsyncPreservesRequestIdsSupportsInt64AndReportsPlaylistEntryIdAvailability() {
        val tempDir = Files.createTempDirectory("natsuyume-m54a-getprop-")
        val wavPath = tempDir.resolve("tone.wav")
        // Write minimal 200ms silent PCM WAV (8000 Hz, mono, 16-bit)
        val dataSize = 8000 * 2 * 200 / 1000
        val wav = java.nio.ByteBuffer.allocate(44 + dataSize).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(8000)
            putInt(16000)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
        }
        Files.write(wavPath, wav.array())

        val session = createInitializedSession()
        val event = MpvRawEvent()
        try {
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(60L, wavPath.toAbsolutePath().toString(), "replace"))
            var loaded = false
            var startEntryId = -1L
            val dlLoad = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < dlLoad && !loaded) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, event))
                if (event.eventId == MpvNativeBridge.MPV_EVENT_START_FILE && event.hasEntryId) {
                    startEntryId = event.entryId
                } else if (event.eventId == MpvNativeBridge.MPV_EVENT_FILE_LOADED) {
                    loaded = true
                }
            }
            assertTrue(loaded && startEntryId > 0L, "Expected WAV file to load with positive startEntryId")

            assertEquals(EngineResult.Success(Unit), session.getPropertyAsync(101L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG))
            assertEquals(EngineResult.Success(Unit), session.getPropertyAsync(102L, "volume", MpvNativeBridge.MPV_FORMAT_DOUBLE))
            assertEquals(EngineResult.Success(Unit), session.getPropertyAsync(103L, "playlist-count", MpvNativeBridge.MPV_FORMAT_INT64))
            assertEquals(EngineResult.Success(Unit), session.getPropertyAsync(104L, "playlist-entry-id", MpvNativeBridge.MPV_FORMAT_INT64))
            assertEquals(EngineResult.Success(Unit), session.getPropertyAsync(105L, "playlist/0/id", MpvNativeBridge.MPV_FORMAT_INT64))
            assertEquals(EngineResult.Success(Unit), session.getPropertyAsync(106L, "nonexistent-natsuyume-prop", MpvNativeBridge.MPV_FORMAT_INT64))

            // Also verify observeProperty with INT64 works on real libmpv
            assertEquals(EngineResult.Success(Unit), session.observeProperty(201L, "playlist-count", MpvNativeBridge.MPV_FORMAT_INT64))

            val seenReplies = mutableSetOf<Long>()
            var sawObservedCount = false
            var playlistEntryIdReplyErr: Int? = null
            var playlistEntryIdReplyVal: Long? = null
            var playlist0IdVal: Long? = null
            val dl = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < dl && (seenReplies.size < 6 || !sawObservedCount)) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, event))
                if (event.eventId == MpvNativeBridge.MPV_EVENT_GET_PROPERTY_REPLY) {
                    when (event.replyUserdata) {
                        101L -> {
                            assertEquals(0, event.errorCode)
                            assertEquals("pause", event.propertyName)
                            assertEquals(MpvNativeBridge.MPV_FORMAT_FLAG, event.propertyFormat)
                            assertFalse(event.flagValue)
                            assertEquals(0L, event.int64Value)
                            seenReplies.add(101L)
                        }

                        102L -> {
                            assertEquals(0, event.errorCode)
                            assertEquals("volume", event.propertyName)
                            assertEquals(MpvNativeBridge.MPV_FORMAT_DOUBLE, event.propertyFormat)
                            assertEquals(100.0, event.doubleValue)
                            assertEquals(0L, event.int64Value)
                            seenReplies.add(102L)
                        }

                        103L -> {
                            assertEquals(0, event.errorCode)
                            assertEquals("playlist-count", event.propertyName)
                            assertEquals(MpvNativeBridge.MPV_FORMAT_INT64, event.propertyFormat)
                            assertEquals(1L, event.int64Value)
                            assertEquals(0.0, event.doubleValue)
                            seenReplies.add(103L)
                        }

                        104L -> {
                            playlistEntryIdReplyErr = event.errorCode
                            playlistEntryIdReplyVal = if (event.propertyFormat == MpvNativeBridge.MPV_FORMAT_INT64) event.int64Value else null
                            println(
                                "[M5.4a playlist-entry-id] err=${event.errorCode} (${MpvNativeBridge.nativeErrorString(event.errorCode)}) " +
                                    "fmt=${event.propertyFormat} int64=${event.int64Value}",
                            )
                            seenReplies.add(104L)
                        }

                        105L -> {
                            assertEquals(0, event.errorCode)
                            assertEquals("playlist/0/id", event.propertyName)
                            assertEquals(MpvNativeBridge.MPV_FORMAT_INT64, event.propertyFormat)
                            playlist0IdVal = event.int64Value
                            assertEquals(startEntryId, event.int64Value)
                            seenReplies.add(105L)
                        }

                        106L -> {
                            assertTrue(event.errorCode < 0, "Expected error for nonexistent property")
                            // Verified on libmpv 2.6.0: GET_PROPERTY_REPLY errors echo the requested format
                            // with null data, so callers must check errorCode >= 0 before trusting propertyFormat.
                            assertEquals(MpvNativeBridge.MPV_FORMAT_INT64, event.propertyFormat)
                            assertEquals(0L, event.int64Value)
                            seenReplies.add(106L)
                        }
                    }
                } else if (event.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && event.replyUserdata == 201L) {
                    assertEquals("playlist-count", event.propertyName)
                    assertEquals(MpvNativeBridge.MPV_FORMAT_INT64, event.propertyFormat)
                    assertEquals(1L, event.int64Value)
                    sawObservedCount = true
                }
            }
            assertEquals(setOf(101L, 102L, 103L, 104L, 105L, 106L), seenReplies)
            assertTrue(sawObservedCount, "Expected observed playlist-count INT64 property change")
            println(
                "[M5.4a summary] startEntryId=$startEntryId playlist/0/id=$playlist0IdVal " +
                    "playlist-entry-id(err=$playlistEntryIdReplyErr val=$playlistEntryIdReplyVal)",
            )
        } finally {
            session.destroy()
            Files.deleteIfExists(wavPath)
            Files.deleteIfExists(tempDir)
        }
    }

    @Test
    fun concurrentGetPropertyAsyncAndDestroyCompleteCleanlyWithoutCrashing() {
        val session = createInitializedSession()
        val done = CountDownLatch(1)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val thrown = AtomicReference<Throwable?>()
        val worker = Thread {
            try {
                var reqId = 1L
                while (!stop.get() && reqId < 10_000L) {
                    val res = session.getPropertyAsync(reqId++, "playlist-count", MpvNativeBridge.MPV_FORMAT_INT64)
                    if (res is EngineResult.Failure) {
                        assertIs<EngineError.InvalidState>(res.error)
                        break
                    }
                }
            } catch (t: Throwable) {
                thrown.compareAndSet(null, t)
            } finally {
                done.countDown()
            }
        }
        try {
            worker.start()
            session.destroy()
            stop.set(true)
            assertTrue(done.await(5, TimeUnit.SECONDS))
        } finally {
            stop.set(true)
            session.destroy()
            worker.join(5_000L)
        }
        assertNull(thrown.get())
        assertFalse(worker.isAlive)
        assertIs<EngineError.InvalidState>(
            assertIs<EngineResult.Failure>(session.getPropertyAsync(1L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG)).error,
        )
    }
}
