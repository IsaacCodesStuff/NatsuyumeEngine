package com.natsuyume.engine

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.internal.InterpreterHealth
import com.natsuyume.engine.internal.JvmMpvBootstrapSession
import com.natsuyume.engine.internal.LifecycleMonitor
import com.natsuyume.engine.internal.MpvEventReader
import com.natsuyume.engine.internal.MpvEventReaderExit
import com.natsuyume.engine.internal.MpvEventReaderState
import com.natsuyume.engine.internal.MpvEventSnapshot
import com.natsuyume.engine.internal.MpvNativeBridge
import com.natsuyume.engine.internal.MpvPlaybackEventInterpreter
import com.natsuyume.engine.internal.PlaybackStateStore
import com.natsuyume.engine.model.MediaLocation
import com.natsuyume.engine.model.TrackId
import com.natsuyume.engine.model.TrackRef
import com.natsuyume.engine.state.EngineLifecycleState
import com.natsuyume.engine.state.PlaybackState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MpvPlaybackEventInterpreterIntegrationTest {
    private fun writeSilentWav(path: Path, durationMs: Int, sampleRate: Int = 8000) {
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val frameCount = (sampleRate.toLong() * durationMs) / 1000L
        val dataSize = (frameCount * blockAlign).toInt()
        val buffer = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
        buffer.putInt(36 + dataSize)
        buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
        buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
        buffer.putInt(16)
        buffer.putShort(1)
        buffer.putShort(channels.toShort())
        buffer.putInt(sampleRate)
        buffer.putInt(byteRate)
        buffer.putShort(blockAlign.toShort())
        buffer.putShort(bitsPerSample.toShort())
        buffer.put("data".toByteArray(Charsets.US_ASCII))
        buffer.putInt(dataSize)
        Files.write(path, buffer.array())
    }

    private fun withTempDir(prefix: String, block: (Path) -> Unit) {
        val dir = Files.createTempDirectory(prefix)
        var primary: Throwable? = null
        try {
            block(dir)
        } catch (t: Throwable) {
            primary = t
            throw t
        } finally {
            try {
                Files.walk(dir).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            } catch (cleanup: Throwable) {
                if (primary == null) {
                    throw cleanup
                } else if (primary !== cleanup) {
                    primary.addSuppressed(cleanup)
                }
            }
        }
    }

    private fun withSession(
        extraOptions: List<Pair<String, String>> = emptyList(),
        waitForInitialPause: Boolean = false,
        onRawEvent: ((MpvEventSnapshot) -> Unit)? = null,
        onEventProcessed: ((MpvEventSnapshot) -> Unit)? = null,
        block: (JvmMpvBootstrapSession, PlaybackStateStore, MpvPlaybackEventInterpreter) -> Unit,
    ) = withSessionAndReader(
        extraOptions = extraOptions,
        waitForInitialPause = waitForInitialPause,
        onRawEvent = onRawEvent,
        onEventProcessed = onEventProcessed,
    ) { session, store, interpreter, _ ->
        block(session, store, interpreter)
    }

    private fun withSessionAndReader(
        extraOptions: List<Pair<String, String>> = emptyList(),
        waitForInitialPause: Boolean = false,
        onRawEvent: ((MpvEventSnapshot) -> Unit)? = null,
        onEventProcessed: ((MpvEventSnapshot) -> Unit)? = null,
        onTerminated: ((MpvEventReaderExit) -> Unit)? = null,
        block: (JvmMpvBootstrapSession, PlaybackStateStore, MpvPlaybackEventInterpreter, MpvEventReader) -> Unit,
    ) {
        val session = JvmMpvBootstrapSession()
        val monitor = LifecycleMonitor()
        val store = PlaybackStateStore(monitor, { EngineLifecycleState.Ready })
        val queryReqIds = AtomicLong(10_000L)
        val interpreter = MpvPlaybackEventInterpreter(
            stateStore = store,
            errorStringProvider = MpvNativeBridge::nativeErrorString,
            requestIdProvider = { queryReqIds.getAndIncrement() },
            propertyQuerySubmitter = { reqId, name, format -> session.getPropertyAsync(reqId, name, format) },
        )
        val initialPauseSeen = CountDownLatch(1)
        val reader = MpvEventReader(
            source = session,
            onEvent = { ev ->
                onRawEvent?.invoke(ev)
                interpreter.onEvent(ev)
                onEventProcessed?.invoke(ev)
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE &&
                    ev.propertyName == "pause" &&
                    ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG
                ) {
                    initialPauseSeen.countDown()
                }
            },
            onTerminated = { exit ->
                interpreter.onReaderTerminated(exit)
                onTerminated?.invoke(exit)
            },
        )
        var primary: Throwable? = null
        try {
            assertEquals(EngineResult.Success(Unit), session.load())
            assertEquals(EngineResult.Success(Unit), session.create())
            assertEquals(EngineResult.Success(Unit), session.setOption("vo", "null"))
            assertEquals(EngineResult.Success(Unit), session.setOption("vid", "no"))
            assertEquals(EngineResult.Success(Unit), session.setOption("audio-display", "no"))
            assertEquals(EngineResult.Success(Unit), session.setOption("ao", "null"))
            for ((k, v) in extraOptions) {
                assertEquals(EngineResult.Success(Unit), session.setOption(k, v))
            }
            assertEquals(EngineResult.Success(Unit), session.initialize())
            assertEquals(EngineResult.Success(Unit), session.observeProperty(1L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG))
            assertEquals(EngineResult.Success(Unit), session.observeProperty(2L, "eof-reached", MpvNativeBridge.MPV_FORMAT_FLAG))
            assertEquals(EngineResult.Success(Unit), session.observeProperty(3L, "duration", MpvNativeBridge.MPV_FORMAT_DOUBLE))
            assertEquals(EngineResult.Success(Unit), session.observeProperty(4L, "time-pos", MpvNativeBridge.MPV_FORMAT_DOUBLE))
            assertEquals(EngineResult.Success(Unit), reader.start())
            if (waitForInitialPause) {
                assertTrue(
                    initialPauseSeen.await(5, TimeUnit.SECONDS),
                    "Expected initial observeProperty('pause') event before first load",
                )
            }
            block(session, store, interpreter, reader)
        } catch (t: Throwable) {
            primary = t
            throw t
        } finally {
            try {
                reader.stop()
            } catch (cleanup: Throwable) {
                if (primary == null) primary = cleanup else if (primary !== cleanup) primary.addSuppressed(cleanup)
            } finally {
                try {
                    session.destroy()
                } catch (cleanup: Throwable) {
                    if (primary == null) primary = cleanup else if (primary !== cleanup) primary.addSuppressed(cleanup)
                }
            }
            if (primary != null) throw primary
        }
    }

    private fun awaitCondition(timeoutMs: Long, predicate: () -> Boolean): Boolean {
        val latch = CountDownLatch(1)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (predicate()) return true
            latch.await(10, TimeUnit.MILLISECONDS)
        }
        return predicate()
    }

    @Test
    fun realLibmpvLoadPlayAndMissingFileFailure() {
        val dir = Files.createTempDirectory("natsuyume-m54b-")
        val validWav = dir.resolve("valid.wav")
        val missingWav = dir.resolve("missing.wav")
        writeSilentWav(validWav, durationMs = 1500)
        try {
            val durationReplySeen = CountDownLatch(1)
            val durationReplyError = AtomicInteger(Int.MIN_VALUE)
            val durationReqId = 101L
            withSession(
                onEventProcessed = { ev ->
                    if (ev.eventId == MpvNativeBridge.MPV_EVENT_GET_PROPERTY_REPLY &&
                        ev.replyUserdata == durationReqId
                    ) {
                        durationReplyError.set(ev.errorCode)
                        durationReplySeen.countDown()
                    }
                },
            ) { session, store, interpreter ->
                val validTrack = TrackRef(TrackId("valid"), MediaLocation(validWav.toAbsolutePath().toString()))
                val gen1 = assertIs<EngineResult.Success<Long>>(store.beginLoading(validTrack)).value
                interpreter.registerPendingLoad(10L, gen1, validTrack)
                assertEquals(EngineResult.Success(Unit), session.loadFileAsync(10L, validTrack.location.value, "replace"))

                // Wait for confirmed entry, then synchronize pause via a correlated GET_PROPERTY_REPLY.
                assertTrue(
                    awaitCondition(5_000L) { interpreter.diagnostics().confirmedEntryId != null },
                    "Expected confirmed START_FILE entryId for valid track",
                )
                interpreter.registerPendingGetProperty(100L, gen1, "pause")
                assertEquals(
                    EngineResult.Success(Unit),
                    session.getPropertyAsync(100L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG),
                )

                assertTrue(
                    awaitCondition(5_000L) {
                        val s = store.currentContext().playbackState
                        s is PlaybackState.Playing && s.track.id == validTrack.id
                    },
                    "Expected Playing for valid track; got ${store.currentContext().playbackState}",
                )

                // Query duration via correlated GET_PROPERTY_REPLY so verification does not depend on
                // whether unkeyed PROPERTY_CHANGE("duration") arrived before or after FILE_LOADED.
                interpreter.registerPendingGetProperty(durationReqId, gen1, "duration")
                assertEquals(
                    EngineResult.Success(Unit),
                    session.getPropertyAsync(durationReqId, "duration", MpvNativeBridge.MPV_FORMAT_DOUBLE),
                )
                assertTrue(durationReplySeen.await(5, TimeUnit.SECONDS), "Expected correlated GET_PROPERTY_REPLY(duration)")
                assertEquals(0, durationReplyError.get())
                val playing = assertIs<PlaybackState.Playing>(store.currentContext().playbackState)
                assertEquals(validTrack.id, playing.track.id)
                assertNotNull(playing.track.duration)

                val missingTrack = TrackRef(TrackId("missing"), MediaLocation(missingWav.toAbsolutePath().toString()))
                val gen2 = assertIs<EngineResult.Success<Long>>(store.beginLoading(missingTrack)).value
                interpreter.registerPendingLoad(11L, gen2, missingTrack)
                assertEquals(EngineResult.Success(Unit), session.loadFileAsync(11L, missingTrack.location.value, "replace"))

                assertTrue(
                    awaitCondition(5_000L) { store.currentContext().playbackState is PlaybackState.Failed },
                    "Expected Failed for missing file; got ${store.currentContext().playbackState}",
                )
                val failed = assertIs<PlaybackState.Failed>(store.currentContext().playbackState)
                assertEquals(missingTrack.id, failed.track?.id)
                val err = assertIs<EngineError.Backend>(failed.error)
                assertEquals(-13, err.code)
                assertEquals("mpv_end_file", err.operation)
            }
        } finally {
            Files.deleteIfExists(validWav)
            Files.deleteIfExists(dir)
        }
    }

    @Test
    fun realLibmpvKeepOpenEofReachesEndedAndIgnoresTrailingPause() {
        val dir = Files.createTempDirectory("natsuyume-m54b-eof-")
        val shortWav = dir.resolve("short.wav")
        val longWav = dir.resolve("long.wav")
        writeSilentWav(shortWav, durationMs = 300)
        writeSilentWav(longWav, durationMs = 3000)
        try {
            repeat(5) { iter ->
                val observed = Collections.synchronizedList(mutableListOf<String>())
                val eofQueryReplies = Collections.synchronizedList(mutableListOf<String>())
                val trailingPauseReqId = 200L + iter
                val trailingPauseProcessed = CountDownLatch(1)
                val trailingPauseValue = java.util.concurrent.atomic.AtomicReference<Boolean?>()
                withSession(
                    extraOptions = listOf(
                        "ao-null-untimed" to "yes",
                        "keep-open" to "yes",
                    ),
                    // Establish initial observeProperty("pause") while Idle before untimed EOF finishes.
                    waitForInitialPause = true,
                    onRawEvent = { ev ->
                        observed.add(
                            "ev=${ev.eventId} prop=${ev.propertyName} fmt=${ev.propertyFormat} " +
                                "flag=${ev.flagValue} dbl=${ev.doubleValue} entry=${ev.entryId}",
                        )
                        if (ev.eventId == MpvNativeBridge.MPV_EVENT_GET_PROPERTY_REPLY &&
                            ev.propertyName == "eof-reached"
                        ) {
                            eofQueryReplies.add("req=${ev.replyUserdata} err=${ev.errorCode} val=${ev.flagValue}")
                        }
                    },
                    onEventProcessed = { ev ->
                        if (ev.eventId == MpvNativeBridge.MPV_EVENT_GET_PROPERTY_REPLY &&
                            ev.replyUserdata == trailingPauseReqId &&
                            ev.errorCode == 0 &&
                            ev.propertyName == "pause" &&
                            ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG
                        ) {
                            trailingPauseValue.set(ev.flagValue)
                            trailingPauseProcessed.countDown()
                        }
                    },
                ) { session, store, interpreter ->
                    val shortTrack = TrackRef(TrackId("short-$iter"), MediaLocation(shortWav.toAbsolutePath().toString()))
                    val gen = assertIs<EngineResult.Success<Long>>(store.beginLoading(shortTrack)).value
                    interpreter.registerPendingLoad(20L, gen, shortTrack)
                    assertEquals(EngineResult.Success(Unit), session.loadFileAsync(20L, shortTrack.location.value, "replace"))

                    assertTrue(
                        awaitCondition(5_000L) { store.currentContext().playbackState is PlaybackState.Ended },
                        "Iter $iter: expected Ended via keep-open=yes eof-reached; got ${store.currentContext().playbackState}; " +
                            "eofObserved=${interpreter.diagnostics().eofObserved}; queries=$eofQueryReplies; events=${observed.toList()}",
                    )
                    val ended = assertIs<PlaybackState.Ended>(store.currentContext().playbackState)
                    assertEquals(shortTrack.id, ended.track.id)
                    assertTrue(interpreter.diagnostics().eofObserved)

                    // Explicitly query pause=true AFTER Ended is reached and wait until interpreter.onEvent()
                    // has finished processing that reply (order-independent proof that trailing pause=true
                    // cannot regress Ended).
                    interpreter.registerPendingGetProperty(trailingPauseReqId, gen, "pause")
                    assertEquals(
                        EngineResult.Success(Unit),
                        session.getPropertyAsync(trailingPauseReqId, "pause", MpvNativeBridge.MPV_FORMAT_FLAG),
                    )
                    assertTrue(
                        trailingPauseProcessed.await(5, TimeUnit.SECONDS),
                        "Iter $iter: expected post-EOF pause reply to be processed",
                    )
                    assertEquals(true, trailingPauseValue.get(), "Iter $iter: expected keep-open pause=true after EOF")
                    assertEquals(ended, store.currentContext().playbackState)
                }
            }

            // Confirm ordinary user pause (non-EOF) still resolves to Paused via eof-reached=false query.
            val userPauseQueryReplies = Collections.synchronizedList(mutableListOf<Boolean>())
            withSession(
                extraOptions = listOf("keep-open" to "yes"),
                waitForInitialPause = true,
                onRawEvent = { ev ->
                    if (ev.eventId == MpvNativeBridge.MPV_EVENT_GET_PROPERTY_REPLY &&
                        ev.propertyName == "eof-reached" &&
                        ev.errorCode == 0 &&
                        ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG
                    ) {
                        userPauseQueryReplies.add(ev.flagValue)
                    }
                },
            ) { session, store, interpreter ->
                val longTrack = TrackRef(TrackId("long"), MediaLocation(longWav.toAbsolutePath().toString()))
                val gen = assertIs<EngineResult.Success<Long>>(store.beginLoading(longTrack)).value
                interpreter.registerPendingLoad(30L, gen, longTrack)
                assertEquals(EngineResult.Success(Unit), session.loadFileAsync(30L, longTrack.location.value, "replace"))

                assertTrue(
                    awaitCondition(5_000L) { store.currentContext().playbackState is PlaybackState.Playing },
                    "Expected Playing for long track; got ${store.currentContext().playbackState}",
                )
                assertEquals(EngineResult.Success(Unit), session.setPropertyFlagAsync(31L, "pause", true))
                assertTrue(
                    awaitCondition(5_000L) { store.currentContext().playbackState is PlaybackState.Paused },
                    "Expected Paused for ordinary user pause; got ${store.currentContext().playbackState}",
                )
                assertTrue(userPauseQueryReplies.contains(false), "Expected correlated eof-reached=false query reply")
            }
        } finally {
            Files.deleteIfExists(shortWav)
            Files.deleteIfExists(longWav)
            Files.deleteIfExists(dir)
        }
    }

    @Test
    fun realLibmpvPauseResumeAndPositionUpdates() = withTempDir("natsuyume-m54d-pause-") { dir ->
        val wav = dir.resolve("long.wav")
        writeSilentWav(wav, durationMs = 4000)

        val durationReplySeen = CountDownLatch(1)
        val durationReplyError = AtomicInteger(Int.MIN_VALUE)
        val timePosReplySeen = CountDownLatch(1)
        val timePosReplyValue = AtomicReference<Double?>()
        val timePosReplyError = AtomicInteger(Int.MIN_VALUE)
        val eofQueryFalseSeen = CountDownLatch(1)
        val timePosPropertyAdvanced = CountDownLatch(1)
        val durationReqId = 499L
        val timePosReqId = 500L

        withSession(
            extraOptions = listOf("keep-open" to "yes"),
            waitForInitialPause = true,
            onEventProcessed = { ev ->
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_GET_PROPERTY_REPLY &&
                    ev.replyUserdata == durationReqId
                ) {
                    durationReplyError.set(ev.errorCode)
                    durationReplySeen.countDown()
                }
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_GET_PROPERTY_REPLY &&
                    ev.replyUserdata == timePosReqId
                ) {
                    timePosReplyError.set(ev.errorCode)
                    if (ev.errorCode == 0 && ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_DOUBLE) {
                        timePosReplyValue.set(ev.doubleValue)
                    }
                    timePosReplySeen.countDown()
                }
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_GET_PROPERTY_REPLY &&
                    ev.propertyName == "eof-reached" &&
                    ev.errorCode == 0 &&
                    ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG &&
                    !ev.flagValue
                ) {
                    eofQueryFalseSeen.countDown()
                }
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE &&
                    ev.propertyName == "time-pos" &&
                    ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_DOUBLE &&
                    ev.doubleValue > 0.0
                ) {
                    timePosPropertyAdvanced.countDown()
                }
            },
        ) { session, store, interpreter ->
            val track = TrackRef(TrackId("pause-resume"), MediaLocation(wav.toAbsolutePath().toString()))
            val gen = assertIs<EngineResult.Success<Long>>(store.beginLoading(track)).value
            interpreter.registerPendingLoad(100L, gen, track)
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(100L, track.location.value, "replace"))

            assertTrue(
                awaitCondition(5_000L) {
                    val s = store.currentContext().playbackState
                    s is PlaybackState.Playing && s.track.id == track.id
                },
                "Expected Playing; got ${store.currentContext().playbackState}",
            )
            val entryId = assertNotNull(interpreter.diagnostics().confirmedEntryId)

            // Query duration via correlated GET_PROPERTY_REPLY so verification does not depend on
            // whether libmpv delivered unkeyed PROPERTY_CHANGE("duration") before or after FILE_LOADED.
            interpreter.registerPendingGetProperty(durationReqId, gen, "duration")
            assertEquals(
                EngineResult.Success(Unit),
                session.getPropertyAsync(durationReqId, "duration", MpvNativeBridge.MPV_FORMAT_DOUBLE),
            )
            assertTrue(durationReplySeen.await(5, TimeUnit.SECONDS), "Expected correlated GET_PROPERTY_REPLY(duration)")
            assertEquals(0, durationReplyError.get())

            assertTrue(
                timePosPropertyAdvanced.await(5, TimeUnit.SECONDS),
                "Expected real time-pos PROPERTY_CHANGE > 0.0 while playing",
            )

            // Pause through real libmpv and verify Paused after correlated eof-reached=false.
            assertEquals(EngineResult.Success(Unit), session.setPropertyFlagAsync(101L, "pause", true))
            assertTrue(
                eofQueryFalseSeen.await(5, TimeUnit.SECONDS),
                "Expected correlated eof-reached=false reply while pausing",
            )
            assertTrue(
                awaitCondition(5_000L) { store.currentContext().playbackState is PlaybackState.Paused },
                "Expected Paused; got ${store.currentContext().playbackState}",
            )
            val paused = assertIs<PlaybackState.Paused>(store.currentContext().playbackState)
            assertEquals(track.id, paused.track.id)
            assertEquals(gen, store.currentContext().activeGeneration)
            assertEquals(entryId, interpreter.diagnostics().confirmedEntryId)
            val duration = assertNotNull(paused.track.duration)
            assertTrue(duration.millis in 3_500L..4_500L, "Expected ~4000ms duration, got ${duration.millis}ms")

            // Correlated time-pos query while paused confirms real position updates.
            interpreter.registerPendingGetProperty(timePosReqId, gen, "time-pos")
            assertEquals(
                EngineResult.Success(Unit),
                session.getPropertyAsync(timePosReqId, "time-pos", MpvNativeBridge.MPV_FORMAT_DOUBLE),
            )
            assertTrue(timePosReplySeen.await(5, TimeUnit.SECONDS), "Expected correlated GET_PROPERTY_REPLY(time-pos)")
            assertEquals(0, timePosReplyError.get())
            val reportedSeconds = assertNotNull(timePosReplyValue.get())
            assertTrue(reportedSeconds >= 0.0 && reportedSeconds < 4.5, "Unexpected paused time-pos: $reportedSeconds")
            val pausedAfterQuery = assertIs<PlaybackState.Paused>(store.currentContext().playbackState)
            assertTrue(
                kotlin.math.abs(pausedAfterQuery.position.millis - (reportedSeconds * 1_000.0).toLong()) <= 2L,
                "Expected stored position ${pausedAfterQuery.position.millis}ms to match reply ${reportedSeconds}s",
            )

            // Resume through real libmpv and verify Playing with unchanged track identity, entryId, and generation.
            assertEquals(EngineResult.Success(Unit), session.setPropertyFlagAsync(102L, "pause", false))
            assertTrue(
                awaitCondition(5_000L) { store.currentContext().playbackState is PlaybackState.Playing },
                "Expected resumed Playing; got ${store.currentContext().playbackState}",
            )
            val resumed = assertIs<PlaybackState.Playing>(store.currentContext().playbackState)
            assertEquals(track.id, resumed.track.id)
            assertEquals(gen, store.currentContext().activeGeneration)
            assertEquals(entryId, interpreter.diagnostics().confirmedEntryId)
            assertNotNull(resumed.track.duration)
        }
    }

    @Test
    fun realLibmpvExplicitStopTransitionsToIdle() = withTempDir("natsuyume-m54d-stop-") { dir ->
        val wav = dir.resolve("stop.wav")
        writeSilentWav(wav, durationMs = 4000)

        val activeEntryId = AtomicLong(-1L)
        val stopReplySeen = CountDownLatch(1)
        val endFileStopSeen = CountDownLatch(1)
        val stopReqId = 201L

        withSession(
            extraOptions = listOf("keep-open" to "yes"),
            waitForInitialPause = true,
            onEventProcessed = { ev ->
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && ev.replyUserdata == stopReqId) {
                    assertEquals(0, ev.errorCode)
                    stopReplySeen.countDown()
                }
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_END_FILE &&
                    ev.endReason == MpvNativeBridge.MPV_END_FILE_REASON_STOP &&
                    ev.hasEntryId &&
                    ev.entryId == activeEntryId.get()
                ) {
                    endFileStopSeen.countDown()
                }
            },
        ) { session, store, interpreter ->
            val track = TrackRef(TrackId("explicit-stop"), MediaLocation(wav.toAbsolutePath().toString()))
            val gen = assertIs<EngineResult.Success<Long>>(store.beginLoading(track)).value
            interpreter.registerPendingLoad(200L, gen, track)
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(200L, track.location.value, "replace"))

            assertTrue(
                awaitCondition(5_000L) { store.currentContext().playbackState is PlaybackState.Playing },
                "Expected Playing before explicit stop; got ${store.currentContext().playbackState}",
            )
            val entryId = assertNotNull(interpreter.diagnostics().confirmedEntryId)
            activeEntryId.set(entryId)

            interpreter.registerPendingStop(stopReqId, gen)
            assertEquals(EngineResult.Success(Unit), session.commandAsync(stopReqId, arrayOf("stop")))

            assertTrue(stopReplySeen.await(5, TimeUnit.SECONDS), "Expected COMMAND_REPLY for stop")
            assertTrue(endFileStopSeen.await(5, TimeUnit.SECONDS), "Expected END_FILE(STOP) for active entry $entryId")

            assertEquals(PlaybackState.Idle, store.currentContext().playbackState)
            // Per PlaybackStateStore contract, transitioning non-Idle -> Idle increments activeGeneration once.
            assertEquals(gen + 1L, store.currentContext().activeGeneration)
            val diag = interpreter.diagnostics()
            assertNull(diag.confirmedEntryId)
            assertNull(diag.activeGeneration)
            assertEquals(InterpreterHealth.Active, diag.health)
        }
    }

    @Test
    fun realLibmpvReplacementStopDoesNotIdleNewEntry() = withTempDir("natsuyume-m54d-replace-") { dir ->
        val wavA = dir.resolve("a.wav")
        val wavB = dir.resolve("b.wav")
        writeSilentWav(wavA, durationMs = 4000)
        writeSilentWav(wavB, durationMs = 4000)

        val entryARef = AtomicLong(-1L)
        val entryBRef = AtomicLong(-1L)
        val replacementSubmitted = AtomicBoolean(false)
        val sawIdleOrFailedAfterReplacement = AtomicBoolean(false)
        val endFileStopASeen = CountDownLatch(1)
        val startFileBSeen = CountDownLatch(1)
        val replyBSeen = CountDownLatch(1)
        val loadBReqId = 301L
        val storeRef = AtomicReference<PlaybackStateStore?>()

        withSession(
            extraOptions = listOf("keep-open" to "yes"),
            waitForInitialPause = true,
            onEventProcessed = { ev ->
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && ev.replyUserdata == loadBReqId) {
                    assertEquals(0, ev.errorCode)
                    if (ev.hasLoadfileEntryId && ev.loadfileEntryId > 0L) {
                        entryBRef.set(ev.loadfileEntryId)
                    }
                    replyBSeen.countDown()
                }
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_END_FILE &&
                    ev.endReason == MpvNativeBridge.MPV_END_FILE_REASON_STOP &&
                    ev.hasEntryId &&
                    ev.entryId == entryARef.get()
                ) {
                    endFileStopASeen.countDown()
                }
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_START_FILE &&
                    ev.hasEntryId &&
                    ev.entryId > 0L &&
                    ev.entryId == entryBRef.get()
                ) {
                    startFileBSeen.countDown()
                }
                if (replacementSubmitted.get()) {
                    val state = storeRef.get()?.currentContext()?.playbackState
                    if (state === PlaybackState.Idle || state is PlaybackState.Failed) {
                        sawIdleOrFailedAfterReplacement.set(true)
                    }
                }
            },
        ) { session, store, interpreter ->
            storeRef.set(store)
            val trackA = TrackRef(TrackId("replace-a"), MediaLocation(wavA.toAbsolutePath().toString()))
            val trackB = TrackRef(TrackId("replace-b"), MediaLocation(wavB.toAbsolutePath().toString()))

            val genA = assertIs<EngineResult.Success<Long>>(store.beginLoading(trackA)).value
            interpreter.registerPendingLoad(300L, genA, trackA)
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(300L, trackA.location.value, "replace"))
            assertTrue(
                awaitCondition(5_000L) { store.currentContext().playbackState is PlaybackState.Playing },
                "Expected Playing for track A; got ${store.currentContext().playbackState}",
            )
            val entryA = assertNotNull(interpreter.diagnostics().confirmedEntryId)
            entryARef.set(entryA)

            val genB = assertIs<EngineResult.Success<Long>>(store.beginLoading(trackB)).value
            assertTrue(genB > genA)
            replacementSubmitted.set(true)
            interpreter.registerPendingLoad(loadBReqId, genB, trackB)
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(loadBReqId, trackB.location.value, "replace"))

            assertTrue(replyBSeen.await(5, TimeUnit.SECONDS), "Expected COMMAND_REPLY for track B")
            assertTrue(endFileStopASeen.await(5, TimeUnit.SECONDS), "Expected END_FILE(STOP) for track A ($entryA)")
            assertTrue(startFileBSeen.await(5, TimeUnit.SECONDS), "Expected START_FILE for track B")

            val entryB = entryBRef.get()
            assertTrue(entryB > 0L, "Expected positive loadfileEntryId for track B (observed libmpv 2.6.0 behavior)")
            assertNotEquals(entryA, entryB)

            // Wait for track B to reach Playing (or confirm pause state with a correlated query).
            interpreter.registerPendingGetProperty(302L, genB, "pause")
            assertEquals(
                EngineResult.Success(Unit),
                session.getPropertyAsync(302L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG),
            )
            assertTrue(
                awaitCondition(5_000L) {
                    val s = store.currentContext().playbackState
                    s is PlaybackState.Playing && s.track.id == trackB.id
                },
                "Expected Playing for track B; got ${store.currentContext().playbackState}",
            )

            assertFalse(
                sawIdleOrFailedAfterReplacement.get(),
                "Track A's END_FILE(STOP) must not transition track B to Idle or Failed",
            )
            assertEquals(genB, store.currentContext().activeGeneration)
            assertEquals(entryB, interpreter.diagnostics().confirmedEntryId)
            assertEquals(InterpreterHealth.Active, interpreter.diagnostics().health)
        }
    }

    @Test
    fun realLibmpvSeekUpdatesPositionWithoutCorruptingLogicalState() = withTempDir("natsuyume-m54d-seek-") { dir ->
        val wav = dir.resolve("seek.wav")
        writeSilentWav(wav, durationMs = 5000)

        val seekReplySeen = CountDownLatch(1)
        val seekCompleted = AtomicBoolean(false)
        val restartAfterSeek = CountDownLatch(1)
        val timePosReplySeen = CountDownLatch(1)
        val timePosValue = AtomicReference<Double?>()
        val timePosError = AtomicInteger(Int.MIN_VALUE)
        val seekReqId = 401L
        val timePosReqId = 402L

        withSession(
            extraOptions = listOf("keep-open" to "yes"),
            waitForInitialPause = true,
            onEventProcessed = { ev ->
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && ev.replyUserdata == seekReqId) {
                    assertEquals(0, ev.errorCode)
                    seekCompleted.set(true)
                    seekReplySeen.countDown()
                }
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_PLAYBACK_RESTART && seekCompleted.get()) {
                    restartAfterSeek.countDown()
                }
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_GET_PROPERTY_REPLY && ev.replyUserdata == timePosReqId) {
                    timePosError.set(ev.errorCode)
                    if (ev.errorCode == 0 && ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_DOUBLE) {
                        timePosValue.set(ev.doubleValue)
                    }
                    timePosReplySeen.countDown()
                }
            },
        ) { session, store, interpreter ->
            val track = TrackRef(TrackId("seek-playing"), MediaLocation(wav.toAbsolutePath().toString()))
            val gen = assertIs<EngineResult.Success<Long>>(store.beginLoading(track)).value
            interpreter.registerPendingLoad(400L, gen, track)
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(400L, track.location.value, "replace"))

            assertTrue(
                awaitCondition(5_000L) { store.currentContext().playbackState is PlaybackState.Playing },
                "Expected Playing before seek; got ${store.currentContext().playbackState}",
            )

            assertEquals(
                EngineResult.Success(Unit),
                session.commandAsync(seekReqId, arrayOf("seek", "2.0", "absolute")),
            )
            assertTrue(seekReplySeen.await(5, TimeUnit.SECONDS), "Expected COMMAND_REPLY for seek")
            assertTrue(restartAfterSeek.await(5, TimeUnit.SECONDS), "Expected PLAYBACK_RESTART after seek")

            interpreter.registerPendingGetProperty(timePosReqId, gen, "time-pos")
            assertEquals(
                EngineResult.Success(Unit),
                session.getPropertyAsync(timePosReqId, "time-pos", MpvNativeBridge.MPV_FORMAT_DOUBLE),
            )
            assertTrue(timePosReplySeen.await(5, TimeUnit.SECONDS), "Expected correlated GET_PROPERTY_REPLY(time-pos)")
            assertEquals(0, timePosError.get())
            val seconds = assertNotNull(timePosValue.get())
            assertTrue(seconds in 1.5..4.5, "Expected seeked position near 2.0s (1.5..4.5), got ${seconds}s")

            val state = assertIs<PlaybackState.Playing>(store.currentContext().playbackState)
            assertEquals(track.id, state.track.id)
            assertEquals(gen, store.currentContext().activeGeneration)
            assertTrue(
                state.position.millis in 1_500L..4_500L,
                "Expected stored Playing position near 2000ms, got ${state.position.millis}ms",
            )
        }
    }

    @Test
    fun realLibmpvPausedSeekUpdatesPositionAndRemainsPaused() = withTempDir("natsuyume-m54d-pseek-") { dir ->
        val wav = dir.resolve("pseek.wav")
        writeSilentWav(wav, durationMs = 5000)

        val seekReplySeen = CountDownLatch(1)
        val seekCompleted = AtomicBoolean(false)
        val restartAfterSeek = CountDownLatch(1)
        val timePosReplySeen = CountDownLatch(1)
        val timePosValue = AtomicReference<Double?>()
        val timePosError = AtomicInteger(Int.MIN_VALUE)
        val seekReqId = 411L
        val timePosReqId = 412L

        withSession(
            extraOptions = listOf("keep-open" to "yes"),
            waitForInitialPause = true,
            onEventProcessed = { ev ->
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && ev.replyUserdata == seekReqId) {
                    assertEquals(0, ev.errorCode)
                    seekCompleted.set(true)
                    seekReplySeen.countDown()
                }
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_PLAYBACK_RESTART && seekCompleted.get()) {
                    restartAfterSeek.countDown()
                }
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_GET_PROPERTY_REPLY && ev.replyUserdata == timePosReqId) {
                    timePosError.set(ev.errorCode)
                    if (ev.errorCode == 0 && ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_DOUBLE) {
                        timePosValue.set(ev.doubleValue)
                    }
                    timePosReplySeen.countDown()
                }
            },
        ) { session, store, interpreter ->
            val track = TrackRef(TrackId("seek-paused"), MediaLocation(wav.toAbsolutePath().toString()))
            val gen = assertIs<EngineResult.Success<Long>>(store.beginLoading(track)).value
            interpreter.registerPendingLoad(410L, gen, track)
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(410L, track.location.value, "replace"))

            assertTrue(
                awaitCondition(5_000L) { store.currentContext().playbackState is PlaybackState.Playing },
                "Expected Playing before pause; got ${store.currentContext().playbackState}",
            )
            assertEquals(EngineResult.Success(Unit), session.setPropertyFlagAsync(413L, "pause", true))
            assertTrue(
                awaitCondition(5_000L) { store.currentContext().playbackState is PlaybackState.Paused },
                "Expected Paused before seek; got ${store.currentContext().playbackState}",
            )

            assertEquals(
                EngineResult.Success(Unit),
                session.commandAsync(seekReqId, arrayOf("seek", "3.0", "absolute")),
            )
            assertTrue(seekReplySeen.await(5, TimeUnit.SECONDS), "Expected COMMAND_REPLY for paused seek")
            assertTrue(restartAfterSeek.await(5, TimeUnit.SECONDS), "Expected PLAYBACK_RESTART after paused seek")

            interpreter.registerPendingGetProperty(timePosReqId, gen, "time-pos")
            assertEquals(
                EngineResult.Success(Unit),
                session.getPropertyAsync(timePosReqId, "time-pos", MpvNativeBridge.MPV_FORMAT_DOUBLE),
            )
            assertTrue(timePosReplySeen.await(5, TimeUnit.SECONDS), "Expected correlated GET_PROPERTY_REPLY(time-pos)")
            assertEquals(0, timePosError.get())
            val seconds = assertNotNull(timePosValue.get())
            assertTrue(seconds in 2.5..4.5, "Expected paused seek position near 3.0s (2.5..4.5), got ${seconds}s")

            val state = assertIs<PlaybackState.Paused>(store.currentContext().playbackState)
            assertEquals(track.id, state.track.id)
            assertEquals(gen, store.currentContext().activeGeneration)
            assertTrue(
                state.position.millis in 2_500L..4_500L,
                "Expected stored Paused position near 3000ms, got ${state.position.millis}ms",
            )
        }
    }

    @Test
    fun realLibmpvReaderStopDoesNotFabricatePlaybackFailure() = withTempDir("natsuyume-m54d-rstop-") { dir ->
        val wav = dir.resolve("reader-stop.wav")
        writeSilentWav(wav, durationMs = 4000)

        withSessionAndReader(
            extraOptions = listOf("keep-open" to "yes"),
            waitForInitialPause = true,
        ) { session, store, interpreter, reader ->
            val track = TrackRef(TrackId("reader-stop"), MediaLocation(wav.toAbsolutePath().toString()))
            val gen = assertIs<EngineResult.Success<Long>>(store.beginLoading(track)).value
            interpreter.registerPendingLoad(500L, gen, track)
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(500L, track.location.value, "replace"))

            assertTrue(
                awaitCondition(5_000L) { store.currentContext().playbackState is PlaybackState.Playing },
                "Expected Playing before reader.stop(); got ${store.currentContext().playbackState}",
            )

            assertEquals(EngineResult.Success(Unit), reader.stop())
            assertEquals(MpvEventReaderState.Stopped, reader.currentState())
            assertEquals(MpvEventReaderExit.Stopped, reader.terminalExit())
            val diag = interpreter.diagnostics()
            assertEquals(InterpreterHealth.Stopped, diag.health)
            assertEquals(MpvEventReaderExit.Stopped, diag.terminalReaderExit)
            val state = assertIs<PlaybackState.Playing>(store.currentContext().playbackState)
            assertEquals(track.id, state.track.id)
        }
    }

    @Test
    fun realLibmpvQuitTerminatesInterpreterWithoutTrackFailure() = withTempDir("natsuyume-m54d-quit-") { dir ->
        val wav = dir.resolve("quit.wav")
        writeSilentWav(wav, durationMs = 4000)

        val shutdownSeen = CountDownLatch(1)
        val terminated = CountDownLatch(1)

        withSessionAndReader(
            extraOptions = listOf("keep-open" to "yes"),
            waitForInitialPause = true,
            onEventProcessed = { ev ->
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_SHUTDOWN) {
                    shutdownSeen.countDown()
                }
            },
            onTerminated = { terminated.countDown() },
        ) { session, store, interpreter, reader ->
            val track = TrackRef(TrackId("quit-track"), MediaLocation(wav.toAbsolutePath().toString()))
            val gen = assertIs<EngineResult.Success<Long>>(store.beginLoading(track)).value
            interpreter.registerPendingLoad(600L, gen, track)
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(600L, track.location.value, "replace"))

            assertTrue(
                awaitCondition(5_000L) { store.currentContext().playbackState is PlaybackState.Playing },
                "Expected Playing before quit; got ${store.currentContext().playbackState}",
            )

            assertEquals(EngineResult.Success(Unit), session.commandAsync(601L, arrayOf("quit")))
            assertTrue(shutdownSeen.await(5, TimeUnit.SECONDS), "Expected MPV_EVENT_SHUTDOWN")
            assertTrue(terminated.await(5, TimeUnit.SECONDS), "Expected reader termination after quit")
            assertEquals(EngineResult.Success(Unit), reader.stop())

            assertEquals(MpvEventReaderExit.ShutdownEventReceived, reader.terminalExit())
            val diag = interpreter.diagnostics()
            assertEquals(InterpreterHealth.Stopped, diag.health)
            assertEquals(MpvEventReaderExit.ShutdownEventReceived, diag.terminalReaderExit)
            val state = store.currentContext().playbackState
            assertTrue(
                state === PlaybackState.Idle || state is PlaybackState.Playing,
                "Expected Idle or Playing after quit without fabricated Failed; got $state",
            )
        }
    }

    @Test
    fun realLibmpvMissingFileFromIdleProducesAttributedFailure() = withTempDir("natsuyume-m54d-missing-") { dir ->
        val missingWav = dir.resolve("does-not-exist.wav")
        val replySeen = CountDownLatch(1)
        val replyError = AtomicInteger(Int.MIN_VALUE)
        val endErrorSeen = CountDownLatch(1)
        val observedEndError = AtomicInteger(0)
        val loadReqId = 700L

        withSession(
            onEventProcessed = { ev ->
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && ev.replyUserdata == loadReqId) {
                    replyError.set(ev.errorCode)
                    replySeen.countDown()
                }
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_END_FILE &&
                    ev.endReason == MpvNativeBridge.MPV_END_FILE_REASON_ERROR
                ) {
                    observedEndError.set(ev.endErrorCode)
                    endErrorSeen.countDown()
                }
            },
        ) { session, store, interpreter ->
            assertEquals(PlaybackState.Idle, store.currentContext().playbackState)
            val missingTrack = TrackRef(TrackId("missing-from-idle"), MediaLocation(missingWav.toAbsolutePath().toString()))
            val gen = assertIs<EngineResult.Success<Long>>(store.beginLoading(missingTrack)).value
            interpreter.registerPendingLoad(loadReqId, gen, missingTrack)
            assertEquals(
                EngineResult.Success(Unit),
                session.loadFileAsync(loadReqId, missingTrack.location.value, "replace"),
            )

            assertTrue(replySeen.await(5, TimeUnit.SECONDS), "Expected COMMAND_REPLY for missing file")
            // On libmpv 2.6.0, loadfile acceptance returns 0 while failure arrives asynchronously in END_FILE(ERROR).
            assertEquals(0, replyError.get())
            assertTrue(endErrorSeen.await(5, TimeUnit.SECONDS), "Expected END_FILE(ERROR) for missing file")
            assertEquals(-13, observedEndError.get())

            val failed = assertIs<PlaybackState.Failed>(store.currentContext().playbackState)
            assertEquals(missingTrack.id, failed.track?.id)
            assertEquals(missingTrack.location, failed.track?.location)
            val err = assertIs<EngineError.Backend>(failed.error)
            assertEquals(-13, err.code)
            assertEquals("mpv_end_file", err.operation)
        }
    }

    @Test
    fun realLibmpvLoadAfterKeepOpenEofStartsNewGeneration() = withTempDir("natsuyume-m54d-after-eof-") { dir ->
        val shortWav = dir.resolve("short.wav")
        val longWav = dir.resolve("long.wav")
        writeSilentWav(shortWav, durationMs = 300)
        writeSilentWav(longWav, durationMs = 3000)

        val storeRef = AtomicReference<PlaybackStateStore?>()
        val trackBPlayingSeen = CountDownLatch(1)
        val trackBId = TrackId("after-eof-b")

        withSession(
            extraOptions = listOf(
                "ao-null-untimed" to "yes",
                "keep-open" to "yes",
            ),
            waitForInitialPause = true,
            onEventProcessed = { _ ->
                val s = storeRef.get()?.currentContext()?.playbackState
                if (s is PlaybackState.Playing && s.track.id == trackBId) {
                    trackBPlayingSeen.countDown()
                }
            },
        ) { session, store, interpreter ->
            storeRef.set(store)
            val trackA = TrackRef(TrackId("eof-a"), MediaLocation(shortWav.toAbsolutePath().toString()))
            val trackB = TrackRef(trackBId, MediaLocation(longWav.toAbsolutePath().toString()))

            val genA = assertIs<EngineResult.Success<Long>>(store.beginLoading(trackA)).value
            interpreter.registerPendingLoad(800L, genA, trackA)
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(800L, trackA.location.value, "replace"))

            assertTrue(
                awaitCondition(5_000L) { store.currentContext().playbackState is PlaybackState.Ended },
                "Expected Ended for short track A; got ${store.currentContext().playbackState}",
            )
            val entryA = assertNotNull(interpreter.diagnostics().confirmedEntryId)
            assertTrue(interpreter.diagnostics().eofObserved)

            // Replace ended track A with track B.
            val genB = assertIs<EngineResult.Success<Long>>(store.beginLoading(trackB)).value
            assertTrue(genB > genA)
            interpreter.registerPendingLoad(801L, genB, trackB)
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(801L, trackB.location.value, "replace"))

            assertTrue(
                awaitCondition(5_000L) {
                    val d = interpreter.diagnostics()
                    d.confirmedEntryId != null &&
                        d.confirmedEntryId != entryA &&
                        store.currentContext().playbackState is PlaybackState.Ready
                },
                "Expected Ready for track B with new entryId; state=${store.currentContext().playbackState}, diag=${interpreter.diagnostics()}",
            )
            val entryB = assertNotNull(interpreter.diagnostics().confirmedEntryId)
            assertNotEquals(entryA, entryB)
            assertEquals(genB, store.currentContext().activeGeneration)
            assertFalse(
                interpreter.diagnostics().eofObserved,
                "EOF state from track A must not leak into track B",
            )

            // After keep-open=yes EOF, global pause remains true until explicitly resumed.
            // With ao-null-untimed=yes, track B may finish rapidly into Ended after Playing, so
            // observe the Playing transition deterministically via onEventProcessed latch.
            assertEquals(EngineResult.Success(Unit), session.setPropertyFlagAsync(802L, "pause", false))
            assertTrue(
                trackBPlayingSeen.await(5, TimeUnit.SECONDS),
                "Expected Playing transition for track B after unpause; current=${store.currentContext().playbackState}",
            )
            assertEquals(InterpreterHealth.Active, interpreter.diagnostics().health)
            assertEquals(genB, store.currentContext().activeGeneration)
            assertEquals(entryB, interpreter.diagnostics().confirmedEntryId)
        }
    }
}
