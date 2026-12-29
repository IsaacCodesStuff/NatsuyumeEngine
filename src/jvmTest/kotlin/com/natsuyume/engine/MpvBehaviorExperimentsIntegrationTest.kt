package com.natsuyume.engine

import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.internal.JvmMpvBootstrapSession
import com.natsuyume.engine.internal.MpvNativeBridge
import com.natsuyume.engine.internal.MpvRawEvent
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * M5.2.3 real-libmpv behavior experiments (diagnostic evidence for M5.3/M5.4 design).
 *
 * Uses `ao=null` and generated temporary PCM WAV fixtures so experiments run headlessly
 * without audio hardware. Asserts only documented or reliably reproducible facts; logs full
 * observed event sequences without treating single-run event ordering as a universal guarantee.
 */
class MpvBehaviorExperimentsIntegrationTest {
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
        block: (JvmMpvBootstrapSession) -> Unit,
    ) {
        val session = JvmMpvBootstrapSession()
        var primary: Throwable? = null
        try {
            assertEquals(EngineResult.Success(Unit), session.load())
            assertEquals(EngineResult.Success(Unit), session.create())
            assertEquals(EngineResult.Success(Unit), session.setOption("vo", "null"))
            assertEquals(EngineResult.Success(Unit), session.setOption("vid", "no"))
            assertEquals(EngineResult.Success(Unit), session.setOption("audio-display", "no"))
            assertEquals(EngineResult.Success(Unit), session.setOption("ao", "null"))
            for ((name, value) in extraOptions) {
                assertEquals(EngineResult.Success(Unit), session.setOption(name, value))
            }
            assertEquals(EngineResult.Success(Unit), session.initialize())
            block(session)
        } catch (t: Throwable) {
            primary = t
            throw t
        } finally {
            try {
                session.destroy()
            } catch (cleanup: Throwable) {
                if (primary == null) {
                    throw cleanup
                } else if (primary !== cleanup) {
                    primary.addSuppressed(cleanup)
                }
            }
        }
    }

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
        buffer.putShort(1) // PCM
        buffer.putShort(channels.toShort())
        buffer.putInt(sampleRate)
        buffer.putInt(byteRate)
        buffer.putShort(blockAlign.toShort())
        buffer.putShort(bitsPerSample.toShort())
        buffer.put("data".toByteArray(Charsets.US_ASCII))
        buffer.putInt(dataSize)
        // Remaining data bytes are already zero (silence).
        Files.write(path, buffer.array())
    }

    private fun formatEvent(ev: MpvRawEvent): String {
        val name = when (ev.eventId) {
            MpvNativeBridge.MPV_EVENT_NONE -> "NONE"
            MpvNativeBridge.MPV_EVENT_SHUTDOWN -> "SHUTDOWN"
            MpvNativeBridge.MPV_EVENT_GET_PROPERTY_REPLY -> "GET_PROPERTY_REPLY"
            MpvNativeBridge.MPV_EVENT_SET_PROPERTY_REPLY -> "SET_PROPERTY_REPLY"
            MpvNativeBridge.MPV_EVENT_COMMAND_REPLY -> "COMMAND_REPLY"
            MpvNativeBridge.MPV_EVENT_START_FILE -> "START_FILE"
            MpvNativeBridge.MPV_EVENT_END_FILE -> "END_FILE"
            MpvNativeBridge.MPV_EVENT_FILE_LOADED -> "FILE_LOADED"
            MpvNativeBridge.MPV_EVENT_SEEK -> "SEEK"
            MpvNativeBridge.MPV_EVENT_PLAYBACK_RESTART -> "PLAYBACK_RESTART"
            MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE -> "PROPERTY_CHANGE"
            MpvNativeBridge.MPV_EVENT_QUEUE_OVERFLOW -> "QUEUE_OVERFLOW"
            else -> "EVENT(${ev.eventId})"
        }
        val parts = mutableListOf(name, "req=${ev.replyUserdata}", "err=${ev.errorCode}")
        if (ev.hasEntryId) {
            parts.add("entryId=${ev.entryId}")
        }
        if (ev.eventId == MpvNativeBridge.MPV_EVENT_END_FILE) {
            parts.add("reason=${ev.endReason}")
        }
        if (ev.propertyName != null || ev.propertyFormat != MpvNativeBridge.MPV_FORMAT_NONE) {
            val valStr = when (ev.propertyFormat) {
                MpvNativeBridge.MPV_FORMAT_FLAG -> ev.flagValue.toString()
                MpvNativeBridge.MPV_FORMAT_DOUBLE -> ev.doubleValue.toString()
                MpvNativeBridge.MPV_FORMAT_NONE -> "<none>"
                else -> "fmt(${ev.propertyFormat})"
            }
            parts.add("prop=${ev.propertyName}:$valStr")
        }
        if (ev.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY) {
            parts.add("cmdFmt=${ev.commandResultFormat}")
            parts.add("cmdSummary=${ev.commandResultSummary}")
            parts.add("cmdTrunc=${ev.commandResultTruncated}")
            parts.add("hasLoadfileEntryId=${ev.hasLoadfileEntryId}")
            if (ev.hasLoadfileEntryId) {
                parts.add("loadfileEntryId=${ev.loadfileEntryId}")
            }
        }
        return parts.joinToString(" ")
    }

    @Test
    fun experimentA_loadFileCommandReplyAndPlaylistEntryId() = withTempDir("natsuyume-expA-") { dir ->
        val validAscii = dir.resolve("valid_a.wav")
        val validUtf8 = dir.resolve("夏夢_🎵.wav")
        val missingFile = dir.resolve("does_not_exist.wav")
        writeSilentWav(validAscii, durationMs = 1500)
        writeSilentWav(validUtf8, durationMs = 1500)

        withSession { session ->
            val ev = MpvRawEvent()

            // Case 1: Valid ASCII file
            val log1 = mutableListOf<String>()
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(101L, validAscii.toString(), "replace"))
            var reply1Seen = false
            var reply1HasEntryId = false
            var reply1EntryId = -1L
            var start1EntryId = -1L
            var loaded1 = false
            val deadline1 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline1 && !(reply1Seen && loaded1)) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, ev))
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) continue
                log1.add(formatEvent(ev))
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && ev.replyUserdata == 101L) {
                    reply1Seen = true
                    assertEquals(0, ev.errorCode)
                    reply1HasEntryId = ev.hasLoadfileEntryId
                    reply1EntryId = ev.loadfileEntryId
                } else if (ev.eventId == MpvNativeBridge.MPV_EVENT_START_FILE) {
                    assertTrue(ev.hasEntryId)
                    start1EntryId = ev.entryId
                } else if (ev.eventId == MpvNativeBridge.MPV_EVENT_FILE_LOADED) {
                    loaded1 = true
                }
            }
            println("[EXP-A valid ASCII] ${log1.joinToString(" | ")}")
            assertTrue(reply1Seen, "Expected COMMAND_REPLY 101")
            assertTrue(loaded1, "Expected FILE_LOADED for valid ASCII WAV")
            if (reply1HasEntryId) {
                assertEquals(start1EntryId, reply1EntryId, "loadfile reply entryId should match START_FILE entryId")
            }

            // Case 2: Missing file
            val log2 = mutableListOf<String>()
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(102L, missingFile.toString(), "replace"))
            var reply2Seen = false
            var end2ErrorSeen = false
            val deadline2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline2 && !(reply2Seen && end2ErrorSeen)) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, ev))
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) continue
                log2.add(formatEvent(ev))
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && ev.replyUserdata == 102L) {
                    reply2Seen = true
                } else if (ev.eventId == MpvNativeBridge.MPV_EVENT_END_FILE &&
                    ev.endReason == MpvNativeBridge.MPV_END_FILE_REASON_ERROR
                ) {
                    end2ErrorSeen = true
                }
            }
            println("[EXP-A missing file] ${log2.joinToString(" | ")}")
            assertTrue(reply2Seen, "Expected COMMAND_REPLY 102")
            assertTrue(end2ErrorSeen, "Expected END_FILE(ERROR) for missing file")

            // Case 3: Valid non-ASCII UTF-8 filename (including surrogate pair emoji)
            val log3 = mutableListOf<String>()
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(103L, validUtf8.toString(), "replace"))
            var reply3Seen = false
            var loaded3 = false
            val deadline3 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline3 && !(reply3Seen && loaded3)) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, ev))
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) continue
                log3.add(formatEvent(ev))
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && ev.replyUserdata == 103L) {
                    reply3Seen = true
                    assertEquals(0, ev.errorCode)
                } else if (ev.eventId == MpvNativeBridge.MPV_EVENT_FILE_LOADED) {
                    loaded3 = true
                }
            }
            println("[EXP-A valid UTF-8] ${log3.joinToString(" | ")}")
            assertTrue(reply3Seen, "Expected COMMAND_REPLY 103")
            assertTrue(loaded3, "Expected FILE_LOADED for valid UTF-8 WAV")
        }
    }

    @Test
    fun experimentB_eventOrderingAndRapidReplacement() = withTempDir("natsuyume-expB-") { dir ->
        val fileA = dir.resolve("a.wav")
        val fileB = dir.resolve("b.wav")
        writeSilentWav(fileA, durationMs = 2000)
        writeSilentWav(fileB, durationMs = 2000)

        withSession { session ->
            val ev = MpvRawEvent()

            // Repeat active replacement 5 times
            repeat(5) { iter ->
                val reqA = (iter * 10 + 1).toLong()
                val reqB = (iter * 10 + 2).toLong()
                val events = mutableListOf<String>()

                assertEquals(EngineResult.Success(Unit), session.loadFileAsync(reqA, fileA.toString(), "replace"))
                var entryA = -1L
                var loadedA = false
                val dlA = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < dlA && !loadedA) {
                    assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, ev))
                    if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) continue
                    events.add(formatEvent(ev))
                    if (ev.eventId == MpvNativeBridge.MPV_EVENT_START_FILE && ev.hasEntryId) {
                        entryA = ev.entryId
                    } else if (ev.eventId == MpvNativeBridge.MPV_EVENT_FILE_LOADED) {
                        loadedA = true
                    }
                }
                assertTrue(loadedA && entryA > 0L, "Iter $iter: A did not load")

                // Replace A while active
                assertEquals(EngineResult.Success(Unit), session.loadFileAsync(reqB, fileB.toString(), "replace"))
                var replyBSeen = false
                var endASeen = false
                var endAIndex = -1
                var replyBIndex = -1
                var loadedB = false
                var startBEntryId = -1L
                val dlB = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < dlB && !(replyBSeen && endASeen && loadedB)) {
                    assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, ev))
                    if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) continue
                    val idx = events.size
                    events.add(formatEvent(ev))
                    when {
                        ev.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && ev.replyUserdata == reqB -> {
                            replyBSeen = true
                            replyBIndex = idx
                        }

                        ev.eventId == MpvNativeBridge.MPV_EVENT_END_FILE && ev.hasEntryId && ev.entryId == entryA -> {
                            endASeen = true
                            endAIndex = idx
                            assertEquals(MpvNativeBridge.MPV_END_FILE_REASON_STOP, ev.endReason)
                        }

                        ev.eventId == MpvNativeBridge.MPV_EVENT_START_FILE && ev.hasEntryId && ev.entryId != entryA -> {
                            startBEntryId = ev.entryId
                        }

                        ev.eventId == MpvNativeBridge.MPV_EVENT_FILE_LOADED -> {
                            loadedB = true
                        }
                    }
                }
                println("[EXP-B iter=$iter replyBIdx=$replyBIndex endAIdx=$endAIndex entryA=$entryA entryB=$startBEntryId] ${events.joinToString(" | ")}")
                assertTrue(replyBSeen, "Iter $iter: expected COMMAND_REPLY for B")
                assertTrue(endASeen, "Iter $iter: expected END_FILE(STOP) for A")
                assertTrue(loadedB, "Iter $iter: expected FILE_LOADED for B")
                assertTrue(startBEntryId > 0L && startBEntryId != entryA, "Iter $iter: distinct entryId expected for B")
            }

            // Back-to-back replacement without waiting for A to load
            val burstEvents = mutableListOf<String>()
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(901L, fileA.toString(), "replace"))
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(902L, fileB.toString(), "replace"))
            var reply901 = false
            var reply902 = false
            var finalLoaded = false
            val dlBurst = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < dlBurst && !(reply901 && reply902 && finalLoaded)) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, ev))
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) continue
                burstEvents.add(formatEvent(ev))
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && ev.replyUserdata == 901L) reply901 = true
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && ev.replyUserdata == 902L) reply902 = true
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_FILE_LOADED) finalLoaded = true
            }
            // Drain trailing events briefly (non-blocking polls)
            while (true) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.0, ev))
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) break
                burstEvents.add(formatEvent(ev))
            }
            println("[EXP-B back-to-back] ${burstEvents.joinToString(" | ")}")
            assertTrue(reply901 && reply902 && finalLoaded)
        }
    }

    @Test
    fun experimentC_keepOpenAndEofBehavior() = withTempDir("natsuyume-expC-") { dir ->
        val shortA = dir.resolve("short_a.wav")
        val shortB = dir.resolve("short_b.wav")
        writeSilentWav(shortA, durationMs = 400)
        writeSilentWav(shortB, durationMs = 400)

        // Part 1: keep-open=yes + ao-null-untimed=yes
        withSession(
            extraOptions = listOf(
                "ao-null-untimed" to "yes",
                "keep-open" to "yes",
            ),
        ) { session ->
            val ev = MpvRawEvent()
            assertEquals(EngineResult.Success(Unit), session.observeProperty(1L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG))
            assertEquals(EngineResult.Success(Unit), session.observeProperty(2L, "core-idle", MpvNativeBridge.MPV_FORMAT_FLAG))
            assertEquals(EngineResult.Success(Unit), session.observeProperty(3L, "idle-active", MpvNativeBridge.MPV_FORMAT_FLAG))
            assertEquals(EngineResult.Success(Unit), session.observeProperty(4L, "eof-reached", MpvNativeBridge.MPV_FORMAT_FLAG))
            assertEquals(EngineResult.Success(Unit), session.observeProperty(5L, "duration", MpvNativeBridge.MPV_FORMAT_DOUBLE))

            val events = mutableListOf<String>()
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(201L, shortA.toString(), "replace"))

            var eofReached = false
            var pausedAtEof = false
            var sawEndFileForA = false
            var entryA = -1L
            val dl = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < dl && !(eofReached && pausedAtEof)) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, ev))
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) continue
                events.add(formatEvent(ev))
                when {
                    ev.eventId == MpvNativeBridge.MPV_EVENT_START_FILE && ev.hasEntryId -> entryA = ev.entryId
                    ev.eventId == MpvNativeBridge.MPV_EVENT_END_FILE -> sawEndFileForA = true
                    ev.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE &&
                        ev.propertyName == "eof-reached" &&
                        ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG &&
                        ev.flagValue -> eofReached = true
                    ev.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE &&
                        ev.propertyName == "pause" &&
                        ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG -> pausedAtEof = ev.flagValue
                }
            }
            println("[EXP-C keep-open=yes A endFile=$sawEndFileForA entryA=$entryA] ${events.joinToString(" | ")}")
            assertTrue(eofReached, "Expected eof-reached=true with keep-open=yes")
            assertTrue(pausedAtEof, "Expected pause=true notification after EOF with keep-open=yes")
            assertFalse(sawEndFileForA, "With keep-open=yes, file should remain open (no END_FILE at EOF)")

            // Confirm player stays usable for another load after EOF
            val events2 = mutableListOf<String>()
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(202L, shortB.toString(), "replace"))
            var loadedB = false
            val dl2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < dl2 && !loadedB) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, ev))
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) continue
                events2.add(formatEvent(ev))
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_FILE_LOADED) loadedB = true
            }
            println("[EXP-C keep-open=yes B after EOF] ${events2.joinToString(" | ")}")
            assertTrue(loadedB, "Expected player to load B after EOF under keep-open=yes")
        }

        // Part 2: keep-open=no (default contrast)
        withSession(
            extraOptions = listOf(
                "ao-null-untimed" to "yes",
                "keep-open" to "no",
            ),
        ) { session ->
            val ev = MpvRawEvent()
            assertEquals(EngineResult.Success(Unit), session.observeProperty(4L, "eof-reached", MpvNativeBridge.MPV_FORMAT_FLAG))
            assertEquals(EngineResult.Success(Unit), session.observeProperty(3L, "idle-active", MpvNativeBridge.MPV_FORMAT_FLAG))

            val events = mutableListOf<String>()
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(203L, shortA.toString(), "replace"))
            var sawEndEof = false
            val dl = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < dl && !sawEndEof) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, ev))
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) continue
                events.add(formatEvent(ev))
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_END_FILE &&
                    ev.endReason == MpvNativeBridge.MPV_END_FILE_REASON_EOF
                ) {
                    sawEndEof = true
                }
            }
            println("[EXP-C keep-open=no] ${events.joinToString(" | ")}")
            assertTrue(sawEndEof, "Expected END_FILE(EOF) with keep-open=no")
        }
    }

    @Test
    fun experimentD_pauseBehaviorDuringTrackReplacement() = withTempDir("natsuyume-expD-") { dir ->
        val fileA = dir.resolve("a.wav")
        val fileB = dir.resolve("b.wav")
        writeSilentWav(fileA, durationMs = 2000)
        writeSilentWav(fileB, durationMs = 2000)

        withSession { session ->
            val ev = MpvRawEvent()
            assertEquals(EngineResult.Success(Unit), session.observeProperty(1L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG))
            assertEquals(EngineResult.Success(Unit), session.observeProperty(2L, "core-idle", MpvNativeBridge.MPV_FORMAT_FLAG))

            val iterations = 3
            var currentPause: Boolean? = null
            var currentCoreIdle: Boolean? = null

            // Establish the initial confirmed unpaused state before iteration 0.
            // observeProperty emits an initial PROPERTY_CHANGE notification for "pause".
            val initEvents = mutableListOf<String>()
            val dlInit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < dlInit && currentPause == null) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, ev))
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) continue
                initEvents.add(formatEvent(ev))
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                    if (ev.propertyName == "pause") currentPause = ev.flagValue
                    if (ev.propertyName == "core-idle") currentCoreIdle = ev.flagValue
                }
            }
            if (currentPause == true) {
                val initResetReq = 900L
                assertEquals(EngineResult.Success(Unit), session.setPropertyFlagAsync(initResetReq, "pause", false))
                var initResetReply = false
                val dlInitReset = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < dlInitReset && !(initResetReply && currentPause == false)) {
                    assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, ev))
                    if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) continue
                    initEvents.add(formatEvent(ev))
                    if (ev.eventId == MpvNativeBridge.MPV_EVENT_SET_PROPERTY_REPLY && ev.replyUserdata == initResetReq) {
                        assertEquals(0, ev.errorCode, "Initial pause=false reset reply failed")
                        initResetReply = true
                    } else if (ev.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                        if (ev.propertyName == "pause") currentPause = ev.flagValue
                        if (ev.propertyName == "core-idle") currentCoreIdle = ev.flagValue
                    }
                }
                assertTrue(initResetReply, "Expected SET_PROPERTY_REPLY for initial pause=false reset")
            }
            assertEquals(false, currentPause, "Expected confirmed initial pause=false before iterations; saw: $initEvents")

            repeat(iterations) { iter ->
                val events = mutableListOf<String>()
                val reqA = (iter * 10 + 1).toLong()
                val reqPause = (iter * 10 + 2).toLong()
                val reqB = (iter * 10 + 3).toLong()
                val reqReset = (iter * 10 + 4).toLong()

                assertEquals(false, currentPause, "Iter $iter: expected confirmed pause=false before loading A")

                assertEquals(EngineResult.Success(Unit), session.loadFileAsync(reqA, fileA.toString(), "replace"))
                var loadedA = false
                val dlA = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < dlA && !loadedA) {
                    assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, ev))
                    if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) continue
                    events.add(formatEvent(ev))
                    if (ev.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                        if (ev.propertyName == "pause") currentPause = ev.flagValue
                        if (ev.propertyName == "core-idle") currentCoreIdle = ev.flagValue
                    } else if (ev.eventId == MpvNativeBridge.MPV_EVENT_FILE_LOADED) {
                        loadedA = true
                    }
                }
                assertTrue(loadedA, "Iter $iter: expected FILE_LOADED for A")

                // Pause A and wait for confirmed pause=true
                assertEquals(EngineResult.Success(Unit), session.setPropertyFlagAsync(reqPause, "pause", true))
                var pauseReply = false
                val dlP = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < dlP && !(pauseReply && currentPause == true)) {
                    assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, ev))
                    if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) continue
                    events.add(formatEvent(ev))
                    if (ev.eventId == MpvNativeBridge.MPV_EVENT_SET_PROPERTY_REPLY && ev.replyUserdata == reqPause) {
                        assertEquals(0, ev.errorCode, "Iter $iter: pause reply failed")
                        pauseReply = true
                    } else if (ev.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                        if (ev.propertyName == "pause") currentPause = ev.flagValue
                        if (ev.propertyName == "core-idle") currentCoreIdle = ev.flagValue
                    }
                }
                assertTrue(pauseReply, "Iter $iter: expected SET_PROPERTY_REPLY for pause=true")
                assertEquals(true, currentPause, "Iter $iter: A should be paused before replacement")

                // Replace A with B WITHOUT resetting pause
                assertEquals(EngineResult.Success(Unit), session.loadFileAsync(reqB, fileB.toString(), "replace"))
                var loadedB = false
                var sawPauseChangeAfterLoadB = false
                val dlB = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < dlB && !loadedB) {
                    assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, ev))
                    if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) continue
                    events.add(formatEvent(ev))
                    if (ev.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                        if (ev.propertyName == "pause") {
                            currentPause = ev.flagValue
                            sawPauseChangeAfterLoadB = true
                        }
                        if (ev.propertyName == "core-idle") currentCoreIdle = ev.flagValue
                    } else if (ev.eventId == MpvNativeBridge.MPV_EVENT_FILE_LOADED) {
                        loadedB = true
                    }
                }
                // Drain any immediately queued events after FILE_LOADED
                while (true) {
                    assertEquals(EngineResult.Success(Unit), session.waitEvent(0.0, ev))
                    if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) break
                    events.add(formatEvent(ev))
                    if (ev.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                        if (ev.propertyName == "pause") {
                            currentPause = ev.flagValue
                            sawPauseChangeAfterLoadB = true
                        }
                        if (ev.propertyName == "core-idle") currentCoreIdle = ev.flagValue
                    }
                }
                println("[EXP-D iter=$iter pauseAfterB=$currentPause coreIdleAfterB=$currentCoreIdle pauseChanged=$sawPauseChangeAfterLoadB] ${events.joinToString(" | ")}")
                assertTrue(loadedB, "Iter $iter: expected FILE_LOADED for B")
                assertEquals(true, currentPause, "Iter $iter: expected B to remain paused after replacing paused A")

                // Reset true -> false before the next iteration only (skip on final iteration).
                if (iter < iterations - 1) {
                    assertEquals(EngineResult.Success(Unit), session.setPropertyFlagAsync(reqReset, "pause", false))
                    var resetReply = false
                    var resetPauseConfirmed = false
                    val dlReset = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (System.nanoTime() < dlReset && !(resetReply && resetPauseConfirmed)) {
                        assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, ev))
                        if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) continue
                        events.add(formatEvent(ev))
                        if (ev.eventId == MpvNativeBridge.MPV_EVENT_SET_PROPERTY_REPLY && ev.replyUserdata == reqReset) {
                            assertEquals(0, ev.errorCode, "Iter $iter: pause=false reset reply failed")
                            resetReply = true
                        } else if (ev.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                            if (ev.propertyName == "pause") {
                                currentPause = ev.flagValue
                                if (!ev.flagValue) {
                                    resetPauseConfirmed = true
                                }
                            }
                            if (ev.propertyName == "core-idle") currentCoreIdle = ev.flagValue
                        }
                    }
                    assertTrue(resetReply, "Iter $iter: expected SET_PROPERTY_REPLY for pause=false reset")
                    assertTrue(resetPauseConfirmed, "Iter $iter: expected PROPERTY_CHANGE confirming pause=false transition")
                    assertEquals(false, currentPause, "Iter $iter: expected currentPause=false after reset")
                }
            }
        }
    }

    @Test
    fun experimentE_pauseResetApproachesForAutoPlayReplacement() = withTempDir("natsuyume-expE-") { dir ->
        val fileA = dir.resolve("a.wav")
        val fileB = dir.resolve("b.wav")
        writeSilentWav(fileA, durationMs = 2000)
        writeSilentWav(fileB, durationMs = 2000)

        fun drainProperties(
            session: JvmMpvBootstrapSession,
            ev: MpvRawEvent,
            timeoutMs: Long,
            onEvent: (MpvRawEvent) -> Unit,
            done: () -> Boolean,
        ): Boolean {
            val dl = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (System.nanoTime() < dl && !done()) {
                assertEquals(EngineResult.Success(Unit), session.waitEvent(0.25, ev))
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) continue
                onEvent(ev)
            }
            return done()
        }

        // E1: Per-file option `loadfile <path> replace -1 pause=no` when replacing a PAUSED track (3 iterations)
        withSession { session ->
            val ev = MpvRawEvent()
            assertEquals(EngineResult.Success(Unit), session.observeProperty(1L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG))
            assertEquals(EngineResult.Success(Unit), session.observeProperty(2L, "core-idle", MpvNativeBridge.MPV_FORMAT_FLAG))
            var currentPause: Boolean? = null
            var currentCoreIdle: Boolean? = null
            assertTrue(
                drainProperties(
                    session,
                    ev,
                    5_000L,
                    onEvent = {
                        if (it.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && it.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                            if (it.propertyName == "pause") currentPause = it.flagValue
                            if (it.propertyName == "core-idle") currentCoreIdle = it.flagValue
                        }
                    },
                    done = { currentPause != null },
                ),
            )

            repeat(3) { iter ->
                val log = mutableListOf<String>()
                val reqA = (iter * 100 + 1).toLong()
                val reqPauseA = (iter * 100 + 2).toLong()
                val reqB = (iter * 100 + 3).toLong()
                val reqStopB = (iter * 100 + 4).toLong()
                val reqGetPauseAfterStop = (iter * 100 + 5).toLong()

                // Ensure unpaused baseline before A (in case previous stop restored pause=true!)
                if (currentPause == true) {
                    val reqUnpause = (iter * 100 + 9).toLong()
                    assertEquals(EngineResult.Success(Unit), session.setPropertyFlagAsync(reqUnpause, "pause", false))
                    var replied = false
                    assertTrue(
                        drainProperties(
                            session,
                            ev,
                            5_000L,
                            onEvent = {
                                log.add(formatEvent(it))
                                if (it.eventId == MpvNativeBridge.MPV_EVENT_SET_PROPERTY_REPLY && it.replyUserdata == reqUnpause) replied = true
                                if (it.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && it.propertyName == "pause" && it.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                                    currentPause = it.flagValue
                                }
                            },
                            done = { replied && currentPause == false },
                        ),
                    )
                }

                // Load A and pause it
                assertEquals(EngineResult.Success(Unit), session.loadFileAsync(reqA, fileA.toString(), "replace"))
                var entryA = -1L
                var loadedA = false
                assertTrue(
                    drainProperties(
                        session,
                        ev,
                        5_000L,
                        onEvent = {
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_START_FILE && it.hasEntryId) entryA = it.entryId
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_FILE_LOADED) loadedA = true
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && it.propertyName == "pause" && it.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                                currentPause = it.flagValue
                            }
                        },
                        done = { loadedA && entryA > 0L },
                    ),
                )

                assertEquals(EngineResult.Success(Unit), session.setPropertyFlagAsync(reqPauseA, "pause", true))
                var pauseAReplied = false
                assertTrue(
                    drainProperties(
                        session,
                        ev,
                        5_000L,
                        onEvent = {
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_SET_PROPERTY_REPLY && it.replyUserdata == reqPauseA) pauseAReplied = true
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && it.propertyName == "pause" && it.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                                currentPause = it.flagValue
                            }
                        },
                        done = { pauseAReplied && currentPause == true },
                    ),
                )

                // Replace paused A with B using per-file option pause=no
                assertEquals(
                    EngineResult.Success(Unit),
                    session.commandAsync(reqB, arrayOf("loadfile", fileB.toString(), "replace", "-1", "pause=no")),
                )
                var replyB = false
                var entryB = -1L
                var endA = false
                var pauseFalseBeforeEndA = false
                var loadedB = false
                var pauseAfterB: Boolean? = currentPause
                var replyBErr = 0
                assertTrue(
                    drainProperties(
                        session,
                        ev,
                        5_000L,
                        onEvent = {
                            log.add(formatEvent(it))
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && it.replyUserdata == reqB) {
                                replyB = true
                                replyBErr = it.errorCode
                            }
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_START_FILE && it.hasEntryId && it.entryId != entryA) {
                                entryB = it.entryId
                            }
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_END_FILE && it.hasEntryId && it.entryId == entryA) {
                                endA = true
                            }
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_FILE_LOADED) {
                                loadedB = true
                            }
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && it.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                                if (it.propertyName == "pause") {
                                    currentPause = it.flagValue
                                    pauseAfterB = it.flagValue
                                    if (!it.flagValue && !endA) pauseFalseBeforeEndA = true
                                }
                                if (it.propertyName == "core-idle") currentCoreIdle = it.flagValue
                            }
                        },
                        done = { replyB && endA && entryB > 0L && loadedB },
                    ),
                )
                // Brief non-blocking drain for coalesced property updates
                while (true) {
                    assertEquals(EngineResult.Success(Unit), session.waitEvent(0.0, ev))
                    if (ev.eventId == MpvNativeBridge.MPV_EVENT_NONE) break
                    log.add(formatEvent(ev))
                    if (ev.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                        if (ev.propertyName == "pause") {
                            currentPause = ev.flagValue
                            pauseAfterB = ev.flagValue
                        }
                        if (ev.propertyName == "core-idle") currentCoreIdle = ev.flagValue
                    }
                }

                // Stop B and wait for END_FILE(entryB) before querying whether libmpv restored global pause=true
                assertEquals(EngineResult.Success(Unit), session.commandAsync(reqStopB, arrayOf("stop")))
                var stopReplied = false
                var endB = false
                assertTrue(
                    drainProperties(
                        session,
                        ev,
                        5_000L,
                        onEvent = {
                            log.add(formatEvent(it))
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && it.replyUserdata == reqStopB) stopReplied = true
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_END_FILE && it.hasEntryId && it.entryId == entryB) endB = true
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && it.propertyName == "pause" && it.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                                currentPause = it.flagValue
                            }
                        },
                        done = { stopReplied && endB },
                    ),
                )
                assertEquals(EngineResult.Success(Unit), session.getPropertyAsync(reqGetPauseAfterStop, "pause", MpvNativeBridge.MPV_FORMAT_FLAG))
                var pauseAfterStop: Boolean? = null
                assertTrue(
                    drainProperties(
                        session,
                        ev,
                        5_000L,
                        onEvent = {
                            log.add(formatEvent(it))
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_GET_PROPERTY_REPLY && it.replyUserdata == reqGetPauseAfterStop) {
                                pauseAfterStop = it.flagValue
                                currentPause = it.flagValue
                            }
                        },
                        done = { pauseAfterStop != null },
                    ),
                )
                println(
                    "[EXP-E1 per-file pause=no (from paused) iter=$iter] replyBErr=$replyBErr " +
                        "pauseFalseBeforeEndA=$pauseFalseBeforeEndA pauseAfterB=$pauseAfterB " +
                        "coreIdleAfterB=$currentCoreIdle pauseAfterStop=$pauseAfterStop | ${log.joinToString(" | ")}",
                )
                assertEquals(0, replyBErr)
            }

            // E2: Per-file option `loadfile <path> replace -1 pause=no` when replacing a PLAYING track
            val logE2 = mutableListOf<String>()
            if (currentPause == true) {
                assertEquals(EngineResult.Success(Unit), session.setPropertyFlagAsync(400L, "pause", false))
                var ok = false
                assertTrue(
                    drainProperties(
                        session,
                        ev,
                        5_000L,
                        onEvent = {
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_SET_PROPERTY_REPLY && it.replyUserdata == 400L) ok = true
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && it.propertyName == "pause") currentPause = it.flagValue
                        },
                        done = { ok && currentPause == false },
                    ),
                )
            }
            assertEquals(EngineResult.Success(Unit), session.loadFileAsync(401L, fileA.toString(), "replace"))
            var loadedA2 = false
            assertTrue(
                drainProperties(
                    session,
                    ev,
                    5_000L,
                    onEvent = {
                        if (it.eventId == MpvNativeBridge.MPV_EVENT_FILE_LOADED) loadedA2 = true
                    },
                    done = { loadedA2 },
                ),
            )
            assertEquals(
                EngineResult.Success(Unit),
                session.commandAsync(402L, arrayOf("loadfile", fileB.toString(), "replace", "-1", "pause=no")),
            )
            var loadedB2 = false
            var reply402 = false
            assertTrue(
                drainProperties(
                    session,
                    ev,
                    5_000L,
                    onEvent = {
                        logE2.add(formatEvent(it))
                        if (it.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && it.replyUserdata == 402L) reply402 = true
                        if (it.eventId == MpvNativeBridge.MPV_EVENT_FILE_LOADED) loadedB2 = true
                        if (it.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && it.propertyName == "pause" && it.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                            currentPause = it.flagValue
                        }
                    },
                    done = { reply402 && loadedB2 },
                ),
            )
            println("[EXP-E2 per-file pause=no (from playing)] pauseAfterB=$currentPause | ${logE2.joinToString(" | ")}")
            assertEquals(false, currentPause)
        }

        // E3: Separate setPropertyFlagAsync("pause", false) THEN loadFileAsync(B, "replace") (3 iterations)
        withSession { session ->
            val ev = MpvRawEvent()
            assertEquals(EngineResult.Success(Unit), session.observeProperty(1L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG))
            assertEquals(EngineResult.Success(Unit), session.observeProperty(2L, "core-idle", MpvNativeBridge.MPV_FORMAT_FLAG))
            var currentPause: Boolean? = null
            assertTrue(
                drainProperties(
                    session,
                    ev,
                    5_000L,
                    onEvent = {
                        if (it.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && it.propertyName == "pause" && it.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                            currentPause = it.flagValue
                        }
                    },
                    done = { currentPause != null },
                ),
            )

            repeat(3) { iter ->
                val log = mutableListOf<String>()
                val reqA = (iter * 100 + 1).toLong()
                val reqPauseA = (iter * 100 + 2).toLong()
                val reqUnpause = (iter * 100 + 3).toLong()
                val reqB = (iter * 100 + 4).toLong()

                assertEquals(EngineResult.Success(Unit), session.loadFileAsync(reqA, fileA.toString(), "replace"))
                var entryA = -1L
                var loadedA = false
                assertTrue(
                    drainProperties(
                        session,
                        ev,
                        5_000L,
                        onEvent = {
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_START_FILE && it.hasEntryId) entryA = it.entryId
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_FILE_LOADED) loadedA = true
                        },
                        done = { loadedA && entryA > 0L },
                    ),
                )
                assertEquals(EngineResult.Success(Unit), session.setPropertyFlagAsync(reqPauseA, "pause", true))
                var pauseAReplied = false
                assertTrue(
                    drainProperties(
                        session,
                        ev,
                        5_000L,
                        onEvent = {
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_SET_PROPERTY_REPLY && it.replyUserdata == reqPauseA) pauseAReplied = true
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && it.propertyName == "pause") currentPause = it.flagValue
                        },
                        done = { pauseAReplied && currentPause == true },
                    ),
                )

                // Issue pause=false THEN loadfile B (back-to-back without waiting)
                assertEquals(EngineResult.Success(Unit), session.setPropertyFlagAsync(reqUnpause, "pause", false))
                assertEquals(EngineResult.Success(Unit), session.loadFileAsync(reqB, fileB.toString(), "replace"))
                var endA = false
                var unpauseReplied = false
                var replyB = false
                var loadedB = false
                var pauseFalseBeforeEndA = false
                var unpauseReplyBeforeEndA = false
                assertTrue(
                    drainProperties(
                        session,
                        ev,
                        5_000L,
                        onEvent = {
                            log.add(formatEvent(it))
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_SET_PROPERTY_REPLY && it.replyUserdata == reqUnpause) {
                                unpauseReplied = true
                                if (!endA) unpauseReplyBeforeEndA = true
                            }
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && it.replyUserdata == reqB) replyB = true
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_END_FILE && it.hasEntryId && it.entryId == entryA) endA = true
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_FILE_LOADED) loadedB = true
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && it.propertyName == "pause" && it.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                                currentPause = it.flagValue
                                if (!it.flagValue && !endA) pauseFalseBeforeEndA = true
                            }
                        },
                        done = { unpauseReplied && replyB && endA && loadedB },
                    ),
                )
                println(
                    "[EXP-E3 pause=false THEN loadfile B iter=$iter] pauseFalseBeforeEndA=$pauseFalseBeforeEndA " +
                        "unpauseReplyBeforeEndA=$unpauseReplyBeforeEndA pauseAfterB=$currentPause | ${log.joinToString(" | ")}",
                )
                assertEquals(false, currentPause)
            }
        }

        // E4: loadFileAsync(B, "replace") THEN setPropertyFlagAsync("pause", false) (3 iterations)
        withSession { session ->
            val ev = MpvRawEvent()
            assertEquals(EngineResult.Success(Unit), session.observeProperty(1L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG))
            var currentPause: Boolean? = null
            assertTrue(
                drainProperties(
                    session,
                    ev,
                    5_000L,
                    onEvent = {
                        if (it.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && it.propertyName == "pause" && it.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                            currentPause = it.flagValue
                        }
                    },
                    done = { currentPause != null },
                ),
            )

            repeat(3) { iter ->
                val log = mutableListOf<String>()
                val reqA = (iter * 100 + 1).toLong()
                val reqPauseA = (iter * 100 + 2).toLong()
                val reqB = (iter * 100 + 3).toLong()
                val reqUnpause = (iter * 100 + 4).toLong()

                assertEquals(EngineResult.Success(Unit), session.loadFileAsync(reqA, fileA.toString(), "replace"))
                var entryA = -1L
                var loadedA = false
                assertTrue(
                    drainProperties(
                        session,
                        ev,
                        5_000L,
                        onEvent = {
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_START_FILE && it.hasEntryId) entryA = it.entryId
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_FILE_LOADED) loadedA = true
                        },
                        done = { loadedA && entryA > 0L },
                    ),
                )
                assertEquals(EngineResult.Success(Unit), session.setPropertyFlagAsync(reqPauseA, "pause", true))
                var pauseAReplied = false
                assertTrue(
                    drainProperties(
                        session,
                        ev,
                        5_000L,
                        onEvent = {
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_SET_PROPERTY_REPLY && it.replyUserdata == reqPauseA) pauseAReplied = true
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && it.propertyName == "pause") currentPause = it.flagValue
                        },
                        done = { pauseAReplied && currentPause == true },
                    ),
                )

                // Issue loadfile B THEN pause=false (back-to-back without waiting)
                assertEquals(EngineResult.Success(Unit), session.loadFileAsync(reqB, fileB.toString(), "replace"))
                assertEquals(EngineResult.Success(Unit), session.setPropertyFlagAsync(reqUnpause, "pause", false))
                var endA = false
                var unpauseReplied = false
                var replyB = false
                var loadedB = false
                var pauseFalseBeforeEndA = false
                var unpauseReplyBeforeEndA = false
                assertTrue(
                    drainProperties(
                        session,
                        ev,
                        5_000L,
                        onEvent = {
                            log.add(formatEvent(it))
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && it.replyUserdata == reqB) replyB = true
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_SET_PROPERTY_REPLY && it.replyUserdata == reqUnpause) {
                                unpauseReplied = true
                                if (!endA) unpauseReplyBeforeEndA = true
                            }
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_END_FILE && it.hasEntryId && it.entryId == entryA) endA = true
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_FILE_LOADED) loadedB = true
                            if (it.eventId == MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE && it.propertyName == "pause" && it.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG) {
                                currentPause = it.flagValue
                                if (!it.flagValue && !endA) pauseFalseBeforeEndA = true
                            }
                        },
                        done = { unpauseReplied && replyB && endA && loadedB },
                    ),
                )
                println(
                    "[EXP-E4 loadfile B THEN pause=false iter=$iter] pauseFalseBeforeEndA=$pauseFalseBeforeEndA " +
                        "unpauseReplyBeforeEndA=$unpauseReplyBeforeEndA pauseAfterB=$currentPause | ${log.joinToString(" | ")}",
                )
                assertEquals(false, currentPause)
            }
        }
    }
}
