package com.natsuyume.engine

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.internal.JvmMpvBootstrapSession
import com.natsuyume.engine.internal.LifecycleMonitor
import com.natsuyume.engine.internal.MpvEventReader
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
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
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

    private fun withSession(
        extraOptions: List<Pair<String, String>> = emptyList(),
        waitForInitialPause: Boolean = false,
        onRawEvent: ((com.natsuyume.engine.internal.MpvEventSnapshot) -> Unit)? = null,
        onEventProcessed: ((com.natsuyume.engine.internal.MpvEventSnapshot) -> Unit)? = null,
        block: (JvmMpvBootstrapSession, PlaybackStateStore, MpvPlaybackEventInterpreter) -> Unit,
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
            onTerminated = interpreter::onReaderTerminated,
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
            block(session, store, interpreter)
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
            withSession { session, store, interpreter ->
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
                        s is PlaybackState.Playing && s.track.id == validTrack.id && s.track.duration != null
                    },
                    "Expected Playing with real duration; got ${store.currentContext().playbackState}",
                )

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
                    assertEquals(PlaybackState.Ended(shortTrack), store.currentContext().playbackState)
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
}
