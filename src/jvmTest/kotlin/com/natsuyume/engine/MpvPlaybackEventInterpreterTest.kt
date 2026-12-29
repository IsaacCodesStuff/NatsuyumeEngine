package com.natsuyume.engine

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.internal.EntryPhase
import com.natsuyume.engine.internal.InterpreterHealth
import com.natsuyume.engine.internal.LifecycleMonitor
import com.natsuyume.engine.internal.MpvEventReaderExit
import com.natsuyume.engine.internal.MpvEventSnapshot
import com.natsuyume.engine.internal.MpvNativeBridge
import com.natsuyume.engine.internal.MpvPlaybackEventInterpreter
import com.natsuyume.engine.internal.PlaybackStateStore
import com.natsuyume.engine.model.MediaDuration
import com.natsuyume.engine.model.MediaLocation
import com.natsuyume.engine.model.PlaybackPosition
import com.natsuyume.engine.model.TrackId
import com.natsuyume.engine.model.TrackRef
import com.natsuyume.engine.state.EngineLifecycleState
import com.natsuyume.engine.state.PlaybackState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MpvPlaybackEventInterpreterTest {
    private val trackA = TrackRef(TrackId("track-a"), MediaLocation("/music/a.wav"))
    private val trackB = TrackRef(TrackId("track-b"), MediaLocation("/music/b.wav"))
    private val trackC = TrackRef(TrackId("track-c"), MediaLocation("/music/c.wav"))

    private data class SubmittedQuery(
        val requestId: Long,
        val propertyName: String,
        val format: Int,
    )

    private class Harness(
        maxPendingEntries: Int = MpvPlaybackEventInterpreter.DEFAULT_MAX_PENDING_ENTRIES,
        maxUnmatchedEntries: Int = MpvPlaybackEventInterpreter.DEFAULT_MAX_UNMATCHED_ENTRIES,
        private val onQuerySubmit: ((Long, String, Int) -> EngineResult<Unit>)? = null,
    ) {
        val monitor = LifecycleMonitor()
        val submittedQueries = mutableListOf<SubmittedQuery>()
        private var nextQueryRequestId = 10_000L

        @Volatile
        var lifecycle: EngineLifecycleState = EngineLifecycleState.Ready

        val store = PlaybackStateStore(
            monitor = monitor,
            lifecycleStateProvider = { lifecycle },
        )
        val interpreter = MpvPlaybackEventInterpreter(
            stateStore = store,
            errorStringProvider = { code -> "err($code)" },
            maxPendingEntries = maxPendingEntries,
            maxUnmatchedEntries = maxUnmatchedEntries,
            requestIdProvider = { nextQueryRequestId++ },
            propertyQuerySubmitter = { requestId, propertyName, format ->
                submittedQueries.add(SubmittedQuery(requestId, propertyName, format))
                onQuerySubmit?.invoke(requestId, propertyName, format) ?: EngineResult.Success(Unit)
            },
        )

        fun transitionLifecycle(next: EngineLifecycleState) {
            val changed = monitor.withLock {
                val dirty = store.onLifecycleChangedLocked(next)
                lifecycle = next
                dirty
            }
            if (changed) store.publishLatest()
        }

        fun beginLoad(requestId: Long, track: TrackRef, autoPlay: Boolean = true): Long {
            val gen = assertIs<EngineResult.Success<Long>>(store.beginLoading(track)).value
            interpreter.registerPendingLoad(requestId, gen, track, autoPlay)
            return gen
        }

        fun state(): PlaybackState = store.currentContext().playbackState
        fun generation(): Long = store.currentContext().activeGeneration
    }

    private fun event(
        eventId: Int,
        errorCode: Int = 0,
        replyUserdata: Long = 0L,
        hasEntryId: Boolean = false,
        entryId: Long = 0L,
        endReason: Int = 0,
        endErrorCode: Int = 0,
        propertyFormat: Int = MpvNativeBridge.MPV_FORMAT_NONE,
        propertyName: String? = null,
        flagValue: Boolean = false,
        int64Value: Long = 0L,
        doubleValue: Double = 0.0,
        hasLoadfileEntryId: Boolean = false,
        loadfileEntryId: Long = 0L,
    ): MpvEventSnapshot = MpvEventSnapshot(
        eventId = eventId,
        errorCode = errorCode,
        replyUserdata = replyUserdata,
        hasEntryId = hasEntryId,
        entryId = entryId,
        endReason = endReason,
        endErrorCode = endErrorCode,
        propertyFormat = propertyFormat,
        propertyName = propertyName,
        flagValue = flagValue,
        int64Value = int64Value,
        doubleValue = doubleValue,
        commandResultFormat = MpvNativeBridge.MPV_FORMAT_NONE,
        commandResultSummary = null,
        commandResultTruncated = false,
        hasLoadfileEntryId = hasLoadfileEntryId,
        loadfileEntryId = loadfileEntryId,
    )

    private fun commandReply(reqId: Long, errorCode: Int = 0, entryId: Long? = null) = event(
        eventId = MpvNativeBridge.MPV_EVENT_COMMAND_REPLY,
        errorCode = errorCode,
        replyUserdata = reqId,
        hasLoadfileEntryId = entryId != null,
        loadfileEntryId = entryId ?: 0L,
    )

    private fun startFile(entryId: Long) = event(
        eventId = MpvNativeBridge.MPV_EVENT_START_FILE,
        hasEntryId = true,
        entryId = entryId,
    )

    private fun endFile(entryId: Long, reason: Int, endErrorCode: Int = 0, errorCode: Int = 0) = event(
        eventId = MpvNativeBridge.MPV_EVENT_END_FILE,
        errorCode = errorCode,
        hasEntryId = true,
        entryId = entryId,
        endReason = reason,
        endErrorCode = endErrorCode,
    )

    private fun fileLoaded() = event(MpvNativeBridge.MPV_EVENT_FILE_LOADED)
    private fun playbackRestart() = event(MpvNativeBridge.MPV_EVENT_PLAYBACK_RESTART)

    private fun propFlag(name: String, value: Boolean) = event(
        eventId = MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE,
        propertyFormat = MpvNativeBridge.MPV_FORMAT_FLAG,
        propertyName = name,
        flagValue = value,
    )

    private fun propDouble(name: String, value: Double) = event(
        eventId = MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE,
        propertyFormat = MpvNativeBridge.MPV_FORMAT_DOUBLE,
        propertyName = name,
        doubleValue = value,
    )

    private fun getPropertyReply(
        reqId: Long,
        propertyName: String,
        format: Int,
        flagValue: Boolean = false,
        doubleValue: Double = 0.0,
        int64Value: Long = 0L,
        errorCode: Int = 0,
    ) = event(
        eventId = MpvNativeBridge.MPV_EVENT_GET_PROPERTY_REPLY,
        errorCode = errorCode,
        replyUserdata = reqId,
        propertyFormat = format,
        propertyName = propertyName,
        flagValue = flagValue,
        doubleValue = doubleValue,
        int64Value = int64Value,
    )

    private fun startAndLoad(h: Harness, reqId: Long, track: TrackRef, entryId: Long): Long {
        val gen = h.beginLoad(reqId, track)
        h.interpreter.onEvent(commandReply(reqId, entryId = entryId))
        h.interpreter.onEvent(startFile(entryId))
        h.interpreter.onEvent(fileLoaded())
        return gen
    }

    @Test
    fun normalLoadLifecycleTransitionsLoadingToReadyToPlayingToPausedAndBack() {
        val h = Harness()
        val gen = h.beginLoad(10L, trackA)
        assertEquals(PlaybackState.Loading(trackA), h.state())

        // Command acceptance must NOT fabricate Ready or Playing.
        h.interpreter.onEvent(commandReply(10L, entryId = 1L))
        assertEquals(PlaybackState.Loading(trackA), h.state())

        // START_FILE establishes active entry but keeps Loading.
        h.interpreter.onEvent(startFile(1L))
        assertEquals(PlaybackState.Loading(trackA), h.state())
        assertEquals(1L, h.interpreter.diagnostics().confirmedEntryId)

        // FILE_LOADED transitions Loading -> Ready.
        h.interpreter.onEvent(fileLoaded())
        assertEquals(PlaybackState.Ready(trackA, PlaybackPosition.ZERO), h.state())

        // pause=true while Ready must NOT transition to Paused (M1 rule).
        h.interpreter.onEvent(propFlag("pause", true))
        assertEquals(PlaybackState.Ready(trackA, PlaybackPosition.ZERO), h.state())

        // PLAYBACK_RESTART while pause=true must NOT fabricate Playing.
        h.interpreter.onEvent(playbackRestart())
        assertEquals(PlaybackState.Ready(trackA, PlaybackPosition.ZERO), h.state())

        // Confirmed pause=false transitions Ready -> Playing.
        h.interpreter.onEvent(propFlag("pause", false))
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), h.state())

        // Playing -> Paused (ordinary pause confirmed by eof-reached=false) -> Playing.
        h.interpreter.onEvent(propDouble("time-pos", 12.345))
        h.interpreter.onEvent(propFlag("pause", true))
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition(12_345L)), h.state())
        assertEquals(1, h.submittedQueries.size)
        val pauseCheck = h.submittedQueries.single()
        assertEquals("eof-reached", pauseCheck.propertyName)
        assertEquals(MpvNativeBridge.MPV_FORMAT_FLAG, pauseCheck.format)
        h.interpreter.onEvent(
            getPropertyReply(pauseCheck.requestId, "eof-reached", MpvNativeBridge.MPV_FORMAT_FLAG, flagValue = false),
        )
        assertEquals(PlaybackState.Paused(trackA, PlaybackPosition(12_345L)), h.state())

        h.interpreter.onEvent(propFlag("pause", false))
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition(12_345L)), h.state())
        assertEquals(gen, h.generation())
    }

    @Test
    fun startFileArrivingBeforeCommandReplyReconcilesSafely() {
        val h = Harness()
        h.beginLoad(11L, trackA)

        // START_FILE arrives before COMMAND_REPLY.
        h.interpreter.onEvent(startFile(5L))
        assertEquals(1, h.interpreter.diagnostics().unmatchedStartCount)
        assertNull(h.interpreter.diagnostics().confirmedEntryId)

        // Entry-ID-less FILE_LOADED before entry ID is confirmed must be quarantined.
        h.interpreter.onEvent(fileLoaded())
        assertEquals(PlaybackState.Loading(trackA), h.state())

        // COMMAND_REPLY arrives with entryId=5 and reconciles buffered START_FILE(5).
        h.interpreter.onEvent(commandReply(11L, entryId = 5L))
        assertEquals(0, h.interpreter.diagnostics().unmatchedStartCount)
        assertEquals(5L, h.interpreter.diagnostics().confirmedEntryId)
        assertEquals(EntryPhase.Starting, h.interpreter.diagnostics().activePhase)

        // Subsequent FILE_LOADED transitions cleanly to Ready.
        h.interpreter.onEvent(fileLoaded())
        assertEquals(PlaybackState.Ready(trackA, PlaybackPosition.ZERO), h.state())
    }

    @Test
    fun missingPlaylistEntryIdRefusesUnmatchedStartInferenceEvenForSinglePendingLoad() {
        // Case 1: Single pending load with missing playlist_entry_id must NOT infer ownership.
        val single = Harness()
        single.beginLoad(1L, trackA)
        single.interpreter.onEvent(startFile(9L))
        single.interpreter.onEvent(commandReply(1L, entryId = null))
        assertNull(single.interpreter.diagnostics().confirmedEntryId)
        assertEquals(1, single.interpreter.diagnostics().unmatchedStartCount)
        assertTrue(single.interpreter.diagnostics().uncorrelatedEventCount > 0L)
        single.interpreter.onEvent(fileLoaded())
        assertEquals(PlaybackState.Loading(trackA), single.state())

        // Case 2: Stale unmatched START_FILE arriving before a newer load's entry-ID-less reply.
        val stale = Harness()
        stale.beginLoad(1L, trackA)
        stale.interpreter.onEvent(commandReply(1L, entryId = 10L))
        stale.interpreter.onEvent(startFile(10L))
        stale.interpreter.onEvent(fileLoaded())
        stale.beginLoad(2L, trackB)
        stale.interpreter.onEvent(startFile(11L)) // unmatched stale/unknown start
        stale.interpreter.onEvent(commandReply(2L, entryId = null))
        assertNull(stale.interpreter.diagnostics().confirmedEntryId)
        assertEquals(1, stale.interpreter.diagnostics().unmatchedStartCount)
        stale.interpreter.onEvent(fileLoaded())
        assertEquals(PlaybackState.Loading(trackB), stale.state())

        // Case 3: Two unmapped loads in flight -> MUST NOT guess via FIFO.
        val ambiguous = Harness()
        ambiguous.beginLoad(1L, trackA)
        ambiguous.beginLoad(2L, trackB)
        ambiguous.interpreter.onEvent(startFile(12L))
        ambiguous.interpreter.onEvent(commandReply(2L, entryId = null))
        assertNull(ambiguous.interpreter.diagnostics().confirmedEntryId)
        assertTrue(ambiguous.interpreter.diagnostics().uncorrelatedEventCount > 0L)
        ambiguous.interpreter.onEvent(fileLoaded())
        assertEquals(PlaybackState.Loading(trackB), ambiguous.state())
    }

    @Test
    fun rapidReplacementsAndSkippedIntermediateEntryNeverCorruptLatestGeneration() {
        val h = Harness()
        startAndLoad(h, reqId = 1L, track = trackA, entryId = 10L)
        h.interpreter.onEvent(propFlag("pause", false))
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), h.state())

        // Back-to-back B then C (B's entryId=11 will be skipped entirely by libmpv).
        h.beginLoad(2L, trackB)
        val genC = h.beginLoad(3L, trackC)

        // Late COMMAND_REPLY for B and replacement END_FILE(STOP) for A arrive.
        h.interpreter.onEvent(commandReply(2L, entryId = 11L))
        h.interpreter.onEvent(endFile(10L, MpvNativeBridge.MPV_END_FILE_REASON_STOP))
        assertEquals(PlaybackState.Loading(trackC), h.state())

        // Entry-ID-less FILE_LOADED before START_FILE(12) must be quarantined.
        h.interpreter.onEvent(fileLoaded())
        assertEquals(PlaybackState.Loading(trackC), h.state())

        // Even if START_FILE(11) somehow arrived late, it must not promote B over C.
        h.interpreter.onEvent(startFile(11L))
        assertEquals(PlaybackState.Loading(trackC), h.state())
        assertNull(h.interpreter.diagnostics().confirmedEntryId)

        // C's real reply and START_FILE arrive.
        h.interpreter.onEvent(commandReply(3L, entryId = 12L))
        h.interpreter.onEvent(startFile(12L))
        h.interpreter.onEvent(fileLoaded())
        assertEquals(PlaybackState.Ready(trackC, PlaybackPosition.ZERO), h.state())
        assertEquals(genC, h.generation())
        assertEquals(12L, h.interpreter.diagnostics().confirmedEntryId)
    }

    @Test
    fun explicitStopVsReplacementInducedStop() {
        val h = Harness()
        val genA = startAndLoad(h, reqId = 1L, track = trackA, entryId = 20L)
        h.interpreter.onEvent(propFlag("pause", false))

        // Replacement-induced END_FILE(STOP) without registerPendingStop must NOT force Idle.
        h.interpreter.onEvent(endFile(20L, MpvNativeBridge.MPV_END_FILE_REASON_STOP))
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), h.state())

        // Explicit stop transitions to Idle and increments generation.
        h.interpreter.registerPendingStop(requestId = 2L, generation = genA)
        h.interpreter.onEvent(endFile(20L, MpvNativeBridge.MPV_END_FILE_REASON_STOP))
        assertEquals(PlaybackState.Idle, h.state())
        assertTrue(h.generation() > genA)
        assertNull(h.interpreter.diagnostics().activeGeneration)
    }

    @Test
    fun loadCommandErrorAndEndFileErrorUseDistinctErrorFields() {
        // Command reply error (mpv_event.error).
        val h1 = Harness()
        h1.beginLoad(1L, trackA)
        h1.interpreter.onEvent(commandReply(1L, errorCode = -5))
        val cmdFail = assertIs<PlaybackState.Failed>(h1.state())
        assertEquals(trackA, cmdFail.track)
        assertEquals(-5, assertIs<EngineError.Backend>(cmdFail.error).code)

        // END_FILE(ERROR) uses endErrorCode (mpv_event_end_file.error), NOT errorCode (0).
        val h2 = Harness()
        h2.beginLoad(2L, trackA)
        h2.interpreter.onEvent(commandReply(2L, errorCode = 0, entryId = 30L))
        h2.interpreter.onEvent(startFile(30L))
        h2.interpreter.onEvent(endFile(30L, MpvNativeBridge.MPV_END_FILE_REASON_ERROR, endErrorCode = -13, errorCode = 0))
        val endFail = assertIs<PlaybackState.Failed>(h2.state())
        assertEquals(trackA, endFail.track)
        val backendErr = assertIs<EngineError.Backend>(endFail.error)
        assertEquals(-13, backendErr.code)
        assertEquals("mpv_end_file", backendErr.operation)
    }

    @Test
    fun synchronousSubmissionFailureDiscardsPendingRegistration() {
        val h = Harness()
        h.beginLoad(1L, trackA)
        h.interpreter.discardPending(1L)
        assertEquals(0, h.interpreter.diagnostics().pendingCommandCount)
        assertNull(h.interpreter.diagnostics().activeGeneration)

        // Late reply for discarded request is ignored.
        h.interpreter.onEvent(commandReply(1L, entryId = 99L))
        assertEquals(0, h.interpreter.diagnostics().pendingByEntryIdCount)
    }

    @Test
    fun durationPositionAndInvalidNumericValuesAreHandledSafely() {
        val h = Harness()
        startAndLoad(h, 1L, trackA, entryId = 40L)
        h.interpreter.onEvent(propFlag("pause", false))

        h.interpreter.onEvent(propDouble("duration", 123.456))
        h.interpreter.onEvent(propDouble("time-pos", 12.5))
        val playing = assertIs<PlaybackState.Playing>(h.state())
        assertEquals(MediaDuration(123_456L), playing.track.duration)
        assertEquals(PlaybackPosition(12_500L), playing.position)

        // Invalid values must be ignored without throwing or mutating state.
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.5, 1e18)) {
            h.interpreter.onEvent(propDouble("time-pos", bad))
            h.interpreter.onEvent(propDouble("duration", bad))
        }
        val unchanged = assertIs<PlaybackState.Playing>(h.state())
        assertEquals(MediaDuration(123_456L), unchanged.track.duration)
        assertEquals(PlaybackPosition(12_500L), unchanged.position)
    }

    @Test
    fun eofUnderKeepOpenAndTrailingPauseAndDuplicateEofPreserveEnded() {
        val h = Harness()
        startAndLoad(h, 1L, trackA, entryId = 50L)
        h.interpreter.onEvent(propFlag("pause", false))
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), h.state())

        // keep-open=yes reports EOF via eof-reached=true, followed by pause=true.
        h.interpreter.onEvent(propFlag("eof-reached", true))
        assertEquals(PlaybackState.Ended(trackA), h.state())
        h.interpreter.onEvent(propFlag("pause", true))
        assertEquals(PlaybackState.Ended(trackA), h.state())

        // Duplicate EOF is a no-op.
        h.interpreter.onEvent(propFlag("eof-reached", true))
        h.interpreter.onEvent(endFile(50L, MpvNativeBridge.MPV_END_FILE_REASON_EOF))
        assertEquals(PlaybackState.Ended(trackA), h.state())

        // EOF while Ready/Paused must not fabricate Playing or violate M1 transitions.
        val readyHarness = Harness()
        startAndLoad(readyHarness, 1L, trackA, entryId = 51L)
        readyHarness.interpreter.onEvent(propFlag("eof-reached", true))
        assertEquals(PlaybackState.Ready(trackA, PlaybackPosition.ZERO), readyHarness.state())
        assertTrue(readyHarness.interpreter.diagnostics().eofObserved)

        // END_FILE(EOF) when Playing (keep-open=no) transitions Playing -> Ended.
        val noKeepOpen = Harness()
        startAndLoad(noKeepOpen, 1L, trackA, entryId = 52L)
        noKeepOpen.interpreter.onEvent(propFlag("pause", false))
        noKeepOpen.interpreter.onEvent(endFile(52L, MpvNativeBridge.MPV_END_FILE_REASON_EOF))
        assertEquals(PlaybackState.Ended(trackA), noKeepOpen.state())
    }

    @Test
    fun duplicateEventsAndBoundedEvictionNeverCorruptActiveEntry() {
        val h = Harness(maxPendingEntries = 2, maxUnmatchedEntries = 2)
        val gen = h.beginLoad(100L, trackA)
        h.interpreter.onEvent(commandReply(100L, entryId = 1L))
        h.interpreter.onEvent(startFile(1L))
        // Duplicate START_FILE and duplicate COMMAND_REPLY are harmless no-ops.
        h.interpreter.onEvent(startFile(1L))
        h.interpreter.onEvent(commandReply(100L, entryId = 1L))
        h.interpreter.onEvent(fileLoaded())
        // Duplicate FILE_LOADED is a no-op.
        h.interpreter.onEvent(fileLoaded())
        assertEquals(PlaybackState.Ready(trackA, PlaybackPosition.ZERO), h.state())

        // Flood unmatched start/end buffers past maxUnmatchedEntries=2.
        h.interpreter.onEvent(startFile(201L))
        h.interpreter.onEvent(startFile(202L))
        h.interpreter.onEvent(startFile(203L))
        h.interpreter.onEvent(endFile(301L, MpvNativeBridge.MPV_END_FILE_REASON_STOP))
        h.interpreter.onEvent(endFile(302L, MpvNativeBridge.MPV_END_FILE_REASON_STOP))
        h.interpreter.onEvent(endFile(303L, MpvNativeBridge.MPV_END_FILE_REASON_STOP))

        val diag = h.interpreter.diagnostics()
        assertEquals(2, diag.unmatchedStartCount)
        assertEquals(2, diag.unmatchedEndCount)
        assertEquals(2L, diag.evictedRecordCount)
        assertEquals(gen, diag.activeGeneration)
        assertEquals(1L, diag.confirmedEntryId)
        assertEquals(PlaybackState.Ready(trackA, PlaybackPosition.ZERO), h.state())
    }

    @Test
    fun queueOverflowEntersDegradedModeAndIgnoresPropertyTransitionsUntilNewConfirmedEntry() {
        val h = Harness()
        startAndLoad(h, 1L, trackA, entryId = 60L)
        h.interpreter.onEvent(propFlag("pause", false))
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), h.state())

        h.interpreter.onEvent(event(MpvNativeBridge.MPV_EVENT_QUEUE_OVERFLOW))
        assertEquals(InterpreterHealth.DegradedOverflow, h.interpreter.diagnostics().health)
        assertEquals(1L, h.interpreter.diagnostics().overflowCount)

        // While degraded, entry-ID-less updates must not fabricate state transitions.
        h.interpreter.onEvent(propFlag("pause", true))
        h.interpreter.onEvent(propFlag("eof-reached", true))
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), h.state())

        // A strictly newer generation with confirmed START_FILE restores Active health.
        startAndLoad(h, 2L, trackB, entryId = 61L)
        assertEquals(InterpreterHealth.Active, h.interpreter.diagnostics().health)
        assertEquals(PlaybackState.Ready(trackB, PlaybackPosition.ZERO), h.state())
    }

    @Test
    fun getPropertyReplyErrorIsCheckedBeforeTrustingFormatOrValue() {
        val h = Harness()
        val gen = startAndLoad(h, 1L, trackA, entryId = 70L)
        h.interpreter.registerPendingGetProperty(200L, gen, "playlist-entry-id")

        // Mimics verified libmpv 2.6.0 error reply: errorCode=-8 with echoed MPV_FORMAT_INT64.
        h.interpreter.onEvent(
            event(
                eventId = MpvNativeBridge.MPV_EVENT_GET_PROPERTY_REPLY,
                errorCode = -8,
                replyUserdata = 200L,
                propertyFormat = MpvNativeBridge.MPV_FORMAT_INT64,
                propertyName = "playlist-entry-id",
                int64Value = 999L,
            ),
        )
        val diag = h.interpreter.diagnostics()
        assertEquals(-8, diag.lastPropertyReplyError?.errorCode)
        assertEquals(200L, diag.lastPropertyReplyError?.requestId)
        assertEquals(PlaybackState.Ready(trackA, PlaybackPosition.ZERO), h.state())
    }

    @Test
    fun readerFailureDoesNotFailEngineLifecycleOrFabricateTrackError() {
        val h = Harness()
        startAndLoad(h, 1L, trackA, entryId = 80L)
        h.interpreter.onEvent(propFlag("pause", false))

        val readerErr = EngineError.Backend(code = -1, operation = "mpv_wait_event", message = "reader failed")
        val callbackBoom = RuntimeException("callback boom")
        val exit = MpvEventReaderExit.Error(readerErr, callbackBoom)
        h.interpreter.onReaderTerminated(exit)

        val diag = h.interpreter.diagnostics()
        assertEquals(InterpreterHealth.ReaderFailed, diag.health)
        assertSame(exit, diag.terminalReaderExit)
        assertEquals(EngineLifecycleState.Ready, h.store.currentContext().lifecycleState)
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), h.state())

        // Later Stopped exit must never overwrite ReaderFailed.
        h.interpreter.onReaderTerminated(MpvEventReaderExit.Stopped)
        assertEquals(InterpreterHealth.ReaderFailed, h.interpreter.diagnostics().health)
        assertSame(exit, h.interpreter.diagnostics().terminalReaderExit)
    }

    @Test
    fun shutdownDuringPendingLoadInvalidatesLateEventsCleanly() {
        val h = Harness()
        h.beginLoad(1L, trackA)
        h.transitionLifecycle(EngineLifecycleState.ShuttingDown)
        assertEquals(PlaybackState.Idle, h.state())

        h.interpreter.onEvent(commandReply(1L, entryId = 90L))
        h.interpreter.onEvent(startFile(90L))
        h.interpreter.onEvent(fileLoaded())
        assertEquals(PlaybackState.Idle, h.state())
        assertNull(h.interpreter.diagnostics().activeGeneration)
    }

    @Test
    fun concurrentSubmissionAndEventDeliveryNeverCorruptNewerGeneration() {
        val h = Harness()
        val iterations = 100
        val startLatch = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()

        val producer = Thread {
            try {
                startLatch.await(5, TimeUnit.SECONDS)
                for (i in 1..iterations) {
                    val reqId = i.toLong()
                    val track = if (i % 2 == 0) trackB else trackA
                    val gen = h.beginLoad(reqId, track)
                    assertTrue(gen > 0L)
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }
        val consumer = Thread {
            try {
                startLatch.await(5, TimeUnit.SECONDS)
                for (i in 1..iterations) {
                    val reqId = i.toLong()
                    val entryId = i.toLong() + 1000L
                    h.interpreter.onEvent(commandReply(reqId, entryId = entryId))
                    h.interpreter.onEvent(startFile(entryId))
                    h.interpreter.onEvent(fileLoaded())
                    h.interpreter.onEvent(propFlag("pause", false))
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }

        producer.start()
        consumer.start()
        startLatch.countDown()
        producer.join(5_000L)
        consumer.join(5_000L)

        assertFalse(producer.isAlive)
        assertFalse(consumer.isAlive)
        assertNull(failure.get())
        assertEquals(InterpreterHealth.Active, h.interpreter.diagnostics().health)
    }

    @Test
    fun volumeNeverAffectsLogicalPlayingState() {
        val h = Harness()
        startAndLoad(h, 1L, trackA, entryId = 120L)
        h.interpreter.onEvent(propFlag("pause", false))
        h.interpreter.onEvent(propDouble("volume", 0.0))
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), h.state())
    }

    @Test
    fun initialGlobalPauseObservedBeforeLoadAllowsPlaybackRestartTransition() {
        val h = Harness()
        // Mirrors libmpv observeProperty("pause") firing before any load begins.
        h.interpreter.onEvent(propFlag("pause", false))
        assertEquals(PlaybackState.Idle, h.state())

        startAndLoad(h, reqId = 1L, track = trackA, entryId = 130L)
        assertEquals(PlaybackState.Ready(trackA, PlaybackPosition.ZERO), h.state())

        // PLAYBACK_RESTART now confirms Playing even though pause did not re-emit.
        h.interpreter.onEvent(playbackRestart())
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), h.state())
    }

    @Test
    fun delayedPauseAndStalePauseQueryNeverSeedOrMutateNewerGeneration() {
        val h = Harness()
        val genA = startAndLoad(h, reqId = 1L, track = trackA, entryId = 140L)
        h.interpreter.registerPendingGetProperty(requestId = 50L, generation = genA, propertyName = "pause")
        h.interpreter.onEvent(propFlag("pause", false))
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), h.state())

        // Register replacement B; delayed pause=true from A arrives while B awaits START_FILE.
        val genB = h.beginLoad(2L, trackB)
        h.interpreter.onEvent(propFlag("pause", true))
        h.interpreter.onEvent(commandReply(2L, entryId = 141L))
        h.interpreter.onEvent(startFile(141L))
        h.interpreter.onEvent(fileLoaded())
        assertEquals(PlaybackState.Ready(trackB, PlaybackPosition.ZERO), h.state())

        // Stale GET_PROPERTY_REPLY("pause", false) from genA arriving during genB must be ignored.
        h.interpreter.onEvent(getPropertyReply(50L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG, flagValue = false))
        assertEquals(PlaybackState.Ready(trackB, PlaybackPosition.ZERO), h.state())

        // Mismatched propertyName on a valid requestId must also be rejected.
        h.interpreter.registerPendingGetProperty(requestId = 51L, generation = genB, propertyName = "pause")
        h.interpreter.onEvent(getPropertyReply(51L, "eof-reached", MpvNativeBridge.MPV_FORMAT_FLAG, flagValue = true))
        assertEquals(PlaybackState.Ready(trackB, PlaybackPosition.ZERO), h.state())

        // Correlated pause=true query confirms B is genuinely paused: stays Ready (never Ready -> Paused)
        // and PLAYBACK_RESTART must NOT fabricate Playing.
        h.interpreter.registerPendingGetProperty(requestId = 52L, generation = genB, propertyName = "pause")
        h.interpreter.onEvent(getPropertyReply(52L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG, flagValue = true))
        assertEquals(PlaybackState.Ready(trackB, PlaybackPosition.ZERO), h.state())
        h.interpreter.onEvent(playbackRestart())
        assertEquals(PlaybackState.Ready(trackB, PlaybackPosition.ZERO), h.state())

        // Fresh correlated pause=false query for genB transitions Ready -> Playing cleanly.
        h.interpreter.registerPendingGetProperty(requestId = 53L, generation = genB, propertyName = "pause")
        h.interpreter.onEvent(getPropertyReply(53L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG, flagValue = false))
        assertEquals(PlaybackState.Playing(trackB, PlaybackPosition.ZERO), h.state())
    }

    @Test
    fun stalePositionAndDurationEventsAreQuarantinedUntilCorrelatedQueriesConfirmReplacement() {
        val h = Harness()
        val genA = startAndLoad(h, reqId = 1L, track = trackA, entryId = 150L)
        h.interpreter.onEvent(propFlag("pause", false))
        h.interpreter.onEvent(propDouble("duration", 180.0))
        h.interpreter.onEvent(propDouble("time-pos", 45.0))
        val playingA = assertIs<PlaybackState.Playing>(h.state())
        assertEquals(MediaDuration(180_000L), playingA.track.duration)
        assertEquals(PlaybackPosition(45_000L), playingA.position)

        // Register in-flight queries for genA that will arrive late after replacement.
        h.interpreter.registerPendingGetProperty(requestId = 60L, generation = genA, propertyName = "time-pos")
        h.interpreter.registerPendingGetProperty(requestId = 61L, generation = genA, propertyName = "duration")

        // Replace with B. Stale events during AwaitingStartFile and Starting must be ignored.
        val genB = h.beginLoad(2L, trackB)
        h.interpreter.onEvent(propDouble("time-pos", 46.0))
        h.interpreter.onEvent(propDouble("duration", 180.0))
        h.interpreter.onEvent(commandReply(2L, entryId = 151L))
        h.interpreter.onEvent(startFile(151L))
        h.interpreter.onEvent(propDouble("time-pos", 47.0))
        h.interpreter.onEvent(propDouble("duration", 180.0))
        h.interpreter.onEvent(fileLoaded())

        // B must start at position 0 with null duration — never poisoned by A's values.
        val readyB = assertIs<PlaybackState.Ready>(h.state())
        assertEquals(PlaybackPosition.ZERO, readyB.position)
        assertNull(readyB.track.duration)

        // Even after FILE_LOADED, unkeyed PROPERTY_CHANGE on a replacement is ignored until correlated query.
        h.interpreter.onEvent(propDouble("time-pos", 48.0))
        h.interpreter.onEvent(propDouble("duration", 180.0))
        val stillReadyB = assertIs<PlaybackState.Ready>(h.state())
        assertEquals(PlaybackPosition.ZERO, stillReadyB.position)
        assertNull(stillReadyB.track.duration)

        // Stale GET_PROPERTY_REPLYs from genA must be rejected.
        h.interpreter.onEvent(getPropertyReply(60L, "time-pos", MpvNativeBridge.MPV_FORMAT_DOUBLE, doubleValue = 49.0))
        h.interpreter.onEvent(getPropertyReply(61L, "duration", MpvNativeBridge.MPV_FORMAT_DOUBLE, doubleValue = 180.0))
        val afterStaleQueries = assertIs<PlaybackState.Ready>(h.state())
        assertEquals(PlaybackPosition.ZERO, afterStaleQueries.position)
        assertNull(afterStaleQueries.track.duration)

        // Correlated queries for genB apply cleanly and unlock subsequent updates.
        h.interpreter.registerPendingGetProperty(requestId = 62L, generation = genB, propertyName = "duration")
        h.interpreter.registerPendingGetProperty(requestId = 63L, generation = genB, propertyName = "time-pos")
        h.interpreter.onEvent(getPropertyReply(62L, "duration", MpvNativeBridge.MPV_FORMAT_DOUBLE, doubleValue = 240.0))
        h.interpreter.onEvent(getPropertyReply(63L, "time-pos", MpvNativeBridge.MPV_FORMAT_DOUBLE, doubleValue = 0.5))
        val syncedB = assertIs<PlaybackState.Ready>(h.state())
        assertEquals(MediaDuration(240_000L), syncedB.track.duration)
        assertEquals(PlaybackPosition(500L), syncedB.position)

        // Subsequent updates after sync apply normally.
        h.interpreter.onEvent(propDouble("time-pos", 1.25))
        assertEquals(PlaybackPosition(1_250L), assertIs<PlaybackState.Ready>(h.state()).position)
    }

    @Test
    fun endFileQuitRequiresMatchingActiveEntryAndIgnoresUnpromotedStaleOrTerminal() {
        // 1. QUIT for currently active entry transitions to Idle and increments generation.
        val active = Harness()
        val genA = startAndLoad(active, reqId = 1L, track = trackA, entryId = 160L)
        active.interpreter.onEvent(propFlag("pause", false))
        active.interpreter.onEvent(endFile(160L, MpvNativeBridge.MPV_END_FILE_REASON_QUIT))
        assertEquals(PlaybackState.Idle, active.state())
        assertTrue(active.generation() > genA)
        assertNull(active.interpreter.diagnostics().activeGeneration)

        // 2. QUIT for a pending but unpromoted entry must NOT terminate active/loading state.
        val unpromoted = Harness()
        unpromoted.beginLoad(1L, trackA)
        unpromoted.interpreter.onEvent(commandReply(1L, entryId = 161L))
        // Note: no START_FILE(161L) yet!
        unpromoted.interpreter.onEvent(endFile(161L, MpvNativeBridge.MPV_END_FILE_REASON_QUIT))
        assertEquals(PlaybackState.Loading(trackA), unpromoted.state())
        assertTrue(unpromoted.interpreter.diagnostics().uncorrelatedEventCount > 0L)

        // 3. QUIT for a stale entry from an older generation is ignored.
        val stale = Harness()
        startAndLoad(stale, reqId = 1L, track = trackA, entryId = 162L)
        stale.beginLoad(2L, trackB)
        stale.interpreter.onEvent(commandReply(2L, entryId = 163L))
        stale.interpreter.onEvent(startFile(163L))
        stale.interpreter.onEvent(fileLoaded())
        stale.interpreter.onEvent(endFile(162L, MpvNativeBridge.MPV_END_FILE_REASON_QUIT))
        assertEquals(PlaybackState.Ready(trackB, PlaybackPosition.ZERO), stale.state())

        // 4. QUIT after terminal health state (ReaderFailed / Stopped) is ignored.
        val terminal = Harness()
        startAndLoad(terminal, reqId = 1L, track = trackA, entryId = 164L)
        terminal.interpreter.onEvent(propFlag("pause", false))
        terminal.interpreter.onReaderTerminated(
            MpvEventReaderExit.Error(EngineError.Backend(-1, "mpv_wait_event", "failed")),
        )
        terminal.interpreter.onEvent(endFile(164L, MpvNativeBridge.MPV_END_FILE_REASON_QUIT))
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), terminal.state())
        assertEquals(InterpreterHealth.ReaderFailed, terminal.interpreter.diagnostics().health)
    }

    @Test
    fun evictedPendingGetPropertyReplyCannotMutateCurrentPlayback() {
        val h = Harness(maxPendingEntries = 2, maxUnmatchedEntries = 2)
        val gen = startAndLoad(h, reqId = 1L, track = trackA, entryId = 170L)
        h.interpreter.onEvent(propFlag("pause", false))
        h.interpreter.registerPendingGetProperty(requestId = 10L, generation = gen, propertyName = "pause")
        // Evict requestId=10L by inserting two newer pending queries.
        h.interpreter.registerPendingGetProperty(requestId = 11L, generation = gen, propertyName = "duration")
        h.interpreter.registerPendingGetProperty(requestId = 12L, generation = gen, propertyName = "time-pos")
        assertTrue(h.interpreter.diagnostics().evictedRecordCount >= 1L)

        // Late reply for evicted requestId=10L must be ignored.
        h.interpreter.onEvent(getPropertyReply(10L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG, flagValue = true))
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), h.state())
    }

    @Test
    fun pauseWhilePlayingQueriesEofReachedToDistinguishEofFromUserPause() {
        // Case 1: pause=true followed by eof-reached=true -> Ended (never Paused).
        val eofHarness = Harness()
        startAndLoad(eofHarness, reqId = 1L, track = trackA, entryId = 200L)
        eofHarness.interpreter.onEvent(propFlag("pause", false))
        eofHarness.interpreter.onEvent(propFlag("pause", true))

        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), eofHarness.state())
        assertEquals(1, eofHarness.submittedQueries.size)
        val eofQuery = eofHarness.submittedQueries.single()
        assertEquals("eof-reached", eofQuery.propertyName)
        assertEquals(MpvNativeBridge.MPV_FORMAT_FLAG, eofQuery.format)
        assertEquals(eofQuery.requestId, eofHarness.interpreter.diagnostics().pendingEofQueryRequestId)

        eofHarness.interpreter.onEvent(
            getPropertyReply(eofQuery.requestId, "eof-reached", MpvNativeBridge.MPV_FORMAT_FLAG, flagValue = true),
        )
        assertEquals(PlaybackState.Ended(trackA), eofHarness.state())
        assertTrue(eofHarness.interpreter.diagnostics().eofObserved)
        assertNull(eofHarness.interpreter.diagnostics().pendingEofQueryRequestId)

        // Trailing pause=true and duplicate eof-reached=true do not regress Ended.
        eofHarness.interpreter.onEvent(propFlag("pause", true))
        eofHarness.interpreter.onEvent(propFlag("eof-reached", true))
        assertEquals(PlaybackState.Ended(trackA), eofHarness.state())
        assertEquals(1, eofHarness.submittedQueries.size)

        // Case 2: pause=true followed by eof-reached=false -> Paused (ordinary user pause).
        val pauseHarness = Harness()
        startAndLoad(pauseHarness, reqId = 1L, track = trackA, entryId = 201L)
        pauseHarness.interpreter.onEvent(propFlag("pause", false))
        pauseHarness.interpreter.onEvent(propFlag("pause", true))
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), pauseHarness.state())
        val pauseQuery = pauseHarness.submittedQueries.single()

        pauseHarness.interpreter.onEvent(
            getPropertyReply(pauseQuery.requestId, "eof-reached", MpvNativeBridge.MPV_FORMAT_FLAG, flagValue = false),
        )
        assertEquals(PlaybackState.Paused(trackA, PlaybackPosition.ZERO), pauseHarness.state())
        assertFalse(pauseHarness.interpreter.diagnostics().eofObserved)
        assertNull(pauseHarness.interpreter.diagnostics().pendingEofQueryRequestId)
    }

    @Test
    fun duplicatePauseWhileEofQueryPendingIssuesOnlyOneQueryAndAllowsRetryAfterCompletion() {
        val h = Harness()
        startAndLoad(h, reqId = 1L, track = trackA, entryId = 210L)
        h.interpreter.onEvent(propFlag("pause", false))

        h.interpreter.onEvent(propFlag("pause", true))
        h.interpreter.onEvent(propFlag("pause", true))
        h.interpreter.onEvent(propFlag("pause", true))
        assertEquals(1, h.submittedQueries.size)
        val firstQuery = h.submittedQueries.single()

        // Complete with error -> stays Playing, guard clears, diagnostic recorded.
        h.interpreter.onEvent(
            getPropertyReply(
                reqId = firstQuery.requestId,
                propertyName = "eof-reached",
                format = MpvNativeBridge.MPV_FORMAT_FLAG,
                errorCode = -8,
            ),
        )
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), h.state())
        assertNull(h.interpreter.diagnostics().pendingEofQueryRequestId)
        assertEquals(1L, h.interpreter.diagnostics().eofQueryFailureCount)
        assertEquals(-8, h.interpreter.diagnostics().lastPropertyReplyError?.errorCode)

        // Subsequent pause=true can now issue a fresh query.
        h.interpreter.onEvent(propFlag("pause", true))
        assertEquals(2, h.submittedQueries.size)
        val secondQuery = h.submittedQueries.last()
        assertTrue(secondQuery.requestId != firstQuery.requestId)
        h.interpreter.onEvent(
            getPropertyReply(secondQuery.requestId, "eof-reached", MpvNativeBridge.MPV_FORMAT_FLAG, flagValue = false),
        )
        assertEquals(PlaybackState.Paused(trackA, PlaybackPosition.ZERO), h.state())
    }

    @Test
    fun eofQueryInvalidFormatOrMismatchedPropertyDoesNotGuessStateAndClearsGuard() {
        val h = Harness()
        startAndLoad(h, reqId = 1L, track = trackA, entryId = 220L)
        h.interpreter.onEvent(propFlag("pause", false))

        // Invalid format (MPV_FORMAT_DOUBLE instead of FLAG).
        h.interpreter.onEvent(propFlag("pause", true))
        val q1 = h.submittedQueries.last()
        h.interpreter.onEvent(
            getPropertyReply(q1.requestId, "eof-reached", MpvNativeBridge.MPV_FORMAT_DOUBLE, doubleValue = 1.0),
        )
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), h.state())
        assertNull(h.interpreter.diagnostics().pendingEofQueryRequestId)
        assertEquals(1L, h.interpreter.diagnostics().eofQueryFailureCount)

        // Mismatched property name on the reply.
        h.interpreter.onEvent(propFlag("pause", true))
        val q2 = h.submittedQueries.last()
        h.interpreter.onEvent(
            getPropertyReply(q2.requestId, "pause", MpvNativeBridge.MPV_FORMAT_FLAG, flagValue = true),
        )
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), h.state())
        assertNull(h.interpreter.diagnostics().pendingEofQueryRequestId)
        assertEquals(2L, h.interpreter.diagnostics().eofQueryFailureCount)
        assertTrue(h.interpreter.diagnostics().uncorrelatedEventCount >= 1L)
    }

    @Test
    fun eofQuerySyncSubmissionFailureClearsGuardRecordsDiagnosticAndAllowsRetry() {
        var shouldFail = true
        val h = Harness(
            onQuerySubmit = { _, _, _ ->
                if (shouldFail) {
                    EngineResult.Failure(EngineError.InvalidState("Closing", "mpv_get_property_async", "closing"))
                } else {
                    EngineResult.Success(Unit)
                }
            },
        )
        startAndLoad(h, reqId = 1L, track = trackA, entryId = 230L)
        h.interpreter.onEvent(propFlag("pause", false))

        h.interpreter.onEvent(propFlag("pause", true))
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), h.state())
        assertNull(h.interpreter.diagnostics().pendingEofQueryRequestId)
        assertEquals(1L, h.interpreter.diagnostics().eofQueryFailureCount)
        assertEquals(0, h.interpreter.diagnostics().pendingCommandCount)
        assertIs<EngineError.InvalidState>(h.interpreter.diagnostics().lastEofQueryFailure?.error)

        // Later valid pause=true succeeds once submission recovers.
        shouldFail = false
        h.interpreter.onEvent(propFlag("pause", true))
        assertEquals(2, h.submittedQueries.size)
        val retryQuery = h.submittedQueries.last()
        h.interpreter.onEvent(
            getPropertyReply(retryQuery.requestId, "eof-reached", MpvNativeBridge.MPV_FORMAT_FLAG, flagValue = true),
        )
        assertEquals(PlaybackState.Ended(trackA), h.state())
    }

    @Test
    fun delayedEofQueryReplyIsIgnoredAfterReplacementStopOrReaderFailure() {
        // 1. After replacement.
        val replaced = Harness()
        startAndLoad(replaced, reqId = 1L, track = trackA, entryId = 240L)
        replaced.interpreter.onEvent(propFlag("pause", false))
        replaced.interpreter.onEvent(propFlag("pause", true))
        val staleQueryA = replaced.submittedQueries.single()

        replaced.beginLoad(2L, trackB)
        assertNull(replaced.interpreter.diagnostics().pendingEofQueryRequestId)
        replaced.interpreter.onEvent(commandReply(2L, entryId = 241L))
        replaced.interpreter.onEvent(startFile(241L))
        replaced.interpreter.onEvent(fileLoaded())
        replaced.interpreter.onEvent(propFlag("pause", false))
        assertEquals(PlaybackState.Playing(trackB, PlaybackPosition.ZERO), replaced.state())

        replaced.interpreter.onEvent(
            getPropertyReply(staleQueryA.requestId, "eof-reached", MpvNativeBridge.MPV_FORMAT_FLAG, flagValue = true),
        )
        assertEquals(PlaybackState.Playing(trackB, PlaybackPosition.ZERO), replaced.state())

        // 2. After explicit stop.
        val stopped = Harness()
        val genStop = startAndLoad(stopped, reqId = 1L, track = trackA, entryId = 242L)
        stopped.interpreter.onEvent(propFlag("pause", false))
        stopped.interpreter.onEvent(propFlag("pause", true))
        val stopQuery = stopped.submittedQueries.single()
        stopped.interpreter.registerPendingStop(requestId = 2L, generation = genStop)
        stopped.interpreter.onEvent(endFile(242L, MpvNativeBridge.MPV_END_FILE_REASON_STOP))
        assertEquals(PlaybackState.Idle, stopped.state())
        assertNull(stopped.interpreter.diagnostics().pendingEofQueryRequestId)

        stopped.interpreter.onEvent(
            getPropertyReply(stopQuery.requestId, "eof-reached", MpvNativeBridge.MPV_FORMAT_FLAG, flagValue = true),
        )
        assertEquals(PlaybackState.Idle, stopped.state())

        // 3. After reader failure.
        val failed = Harness()
        startAndLoad(failed, reqId = 1L, track = trackA, entryId = 243L)
        failed.interpreter.onEvent(propFlag("pause", false))
        failed.interpreter.onEvent(propFlag("pause", true))
        val failQuery = failed.submittedQueries.single()
        failed.interpreter.onReaderTerminated(
            MpvEventReaderExit.Error(EngineError.Backend(-1, "mpv_wait_event", "reader died")),
        )
        assertNull(failed.interpreter.diagnostics().pendingEofQueryRequestId)

        failed.interpreter.onEvent(
            getPropertyReply(failQuery.requestId, "eof-reached", MpvNativeBridge.MPV_FORMAT_FLAG, flagValue = true),
        )
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), failed.state())
        assertEquals(InterpreterHealth.ReaderFailed, failed.interpreter.diagnostics().health)
    }

    @Test
    fun evictedEofQueryClearsGuardSoSubsequentPauseCanRequery() {
        val h = Harness(maxPendingEntries = 2, maxUnmatchedEntries = 2)
        val gen = startAndLoad(h, reqId = 1L, track = trackA, entryId = 250L)
        h.interpreter.onEvent(propFlag("pause", false))
        h.interpreter.onEvent(propFlag("pause", true))
        val evictedQuery = h.submittedQueries.single()
        assertEquals(evictedQuery.requestId, h.interpreter.diagnostics().pendingEofQueryRequestId)

        // Evict the pending EOF query.
        h.interpreter.registerPendingGetProperty(requestId = 90L, generation = gen, propertyName = "duration")
        h.interpreter.registerPendingGetProperty(requestId = 91L, generation = gen, propertyName = "time-pos")
        assertNull(h.interpreter.diagnostics().pendingEofQueryRequestId)

        // Late reply for evicted query is ignored, and a new pause=true can issue a new EOF query.
        h.interpreter.onEvent(
            getPropertyReply(evictedQuery.requestId, "eof-reached", MpvNativeBridge.MPV_FORMAT_FLAG, flagValue = true),
        )
        assertEquals(PlaybackState.Playing(trackA, PlaybackPosition.ZERO), h.state())

        h.interpreter.onEvent(propFlag("pause", true))
        assertEquals(2, h.submittedQueries.size)
        val replacementQuery = h.submittedQueries.last()
        h.interpreter.onEvent(
            getPropertyReply(replacementQuery.requestId, "eof-reached", MpvNativeBridge.MPV_FORMAT_FLAG, flagValue = false),
        )
        assertEquals(PlaybackState.Paused(trackA, PlaybackPosition.ZERO), h.state())
    }
}
