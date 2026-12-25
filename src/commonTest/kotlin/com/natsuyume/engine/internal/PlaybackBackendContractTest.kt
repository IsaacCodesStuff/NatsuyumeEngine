package com.natsuyume.engine.internal

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.model.MediaDuration
import com.natsuyume.engine.model.MediaLocation
import com.natsuyume.engine.model.PlaybackPosition
import com.natsuyume.engine.model.TrackId
import com.natsuyume.engine.model.TrackRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PlaybackBackendContractTest {
    private val track = TrackRef(
        id = TrackId("track-1"),
        location = MediaLocation("/music/track-1.flac"),
        duration = MediaDuration(120_000L),
    )

    @Test
    fun allCommandsPreserveDomainDataAndApprovedDefaults() {
        val load = PlaybackCommand.Load(generation = 1L, track = track)
        assertEquals(1L, load.generation)
        assertEquals(track, load.track)
        assertTrue(load.autoPlay, "Load must default to autoPlay = true")

        val play = PlaybackCommand.Play(generation = 2L)
        assertEquals(2L, play.generation)

        val pause = PlaybackCommand.Pause(generation = 3L)
        assertEquals(3L, pause.generation)

        val stop = PlaybackCommand.Stop(generation = 4L)
        assertEquals(4L, stop.generation)

        val seek = PlaybackCommand.Seek(generation = 5L, position = PlaybackPosition(42_500L))
        assertEquals(5L, seek.generation)
        assertEquals(PlaybackPosition(42_500L), seek.position)
        assertTrue(seek.exact, "Seek must default to exact absolute seek")

        val all: List<PlaybackCommand> = listOf(load, play, pause, stop, seek)
        assertEquals(5, all.size)
    }

    @Test
    fun backendEventsPreserveCorrelationFieldsAndValidateInvariants() {
        val backendErr = EngineError.Backend(code = -13, operation = "loadfile", message = "loading failed")

        val replyOk = BackendEvent.CommandCompleted(requestId = 1L)
        assertEquals(1L, replyOk.requestId)
        assertNull(replyOk.error)

        val replyErr = BackendEvent.CommandCompleted(requestId = 2L, error = backendErr)
        assertEquals(2L, replyErr.requestId)
        assertSame(backendErr, replyErr.error)

        assertFailsWith<IllegalArgumentException> { BackendEvent.CommandCompleted(requestId = 0L) }
        assertFailsWith<IllegalArgumentException> { BackendEvent.CommandCompleted(requestId = -5L) }

        val started = BackendEvent.FileStarted(entryId = 77L)
        assertEquals(77L, started.entryId)
        assertNull(BackendEvent.FileStarted().entryId)

        val endedError = BackendEvent.FileEnded(reason = EndReason.ERROR, error = backendErr, entryId = 77L)
        assertEquals(EndReason.ERROR, endedError.reason)
        assertSame(backendErr, endedError.error)
        assertEquals(77L, endedError.entryId)

        assertFailsWith<IllegalArgumentException> {
            BackendEvent.FileEnded(reason = EndReason.ERROR, error = null, entryId = 77L)
        }

        val events: List<BackendEvent> = listOf(
            replyOk,
            replyErr,
            started,
            BackendEvent.FileLoaded,
            BackendEvent.FileEnded(reason = EndReason.EOF, entryId = 77L),
            BackendEvent.FileEnded(reason = EndReason.STOP, entryId = 77L),
            BackendEvent.FileEnded(reason = EndReason.QUIT),
            endedError,
            BackendEvent.FileEnded(reason = EndReason.REDIRECT, entryId = 78L),
            BackendEvent.FileEnded(reason = EndReason.UNKNOWN),
            BackendEvent.PauseChanged(true),
            BackendEvent.CoreIdleChanged(false),
            BackendEvent.IdleActiveChanged(true),
            BackendEvent.PositionChanged(PlaybackPosition(5_000L)),
            BackendEvent.PositionChanged(null),
            BackendEvent.DurationChanged(MediaDuration(120_000L)),
            BackendEvent.DurationChanged(null),
            BackendEvent.EofReachedChanged(true),
            BackendEvent.SeekStarted,
            BackendEvent.PlaybackRestarted,
            BackendEvent.EventQueueOverflow,
            BackendEvent.BackendShutdown,
        )
        assertEquals(22, events.size)
    }

    @Test
    fun fakeBackendRecordsCommandsPropagatesOutcomesAndDeliversEventsDeterministically() {
        val failure = EngineError.Backend(code = -12, operation = "seek", message = "seek failed")
        val fake = FakePlaybackBackend { _, cmd ->
            if (cmd is PlaybackCommand.Seek) EngineResult.Failure(failure) else EngineResult.Success(Unit)
        }

        assertFailsWith<IllegalArgumentException> {
            fake.submit(0L, PlaybackCommand.Play(1L))
        }
        assertTrue(fake.recordedCommands().isEmpty())

        assertEquals(EngineResult.Success(Unit), fake.submit(1L, PlaybackCommand.Load(1L, track)))
        val seekResult = assertIs<EngineResult.Failure>(
            fake.submit(2L, PlaybackCommand.Seek(1L, PlaybackPosition(1_000L))),
        )
        assertSame(failure, seekResult.error)
        assertEquals(
            listOf(
                FakePlaybackBackend.RecordedCommand(1L, PlaybackCommand.Load(1L, track, autoPlay = true)),
                FakePlaybackBackend.RecordedCommand(2L, PlaybackCommand.Seek(1L, PlaybackPosition(1_000L), exact = true)),
            ),
            fake.recordedCommands(),
        )

        val delivered = mutableListOf<BackendEvent>()
        assertFalse(fake.hasEventListener())
        assertFalse(fake.emit(BackendEvent.FileLoaded))

        fake.setEventListener { delivered.add(it) }
        assertTrue(fake.hasEventListener())
        assertTrue(fake.emit(BackendEvent.FileStarted(entryId = 10L)))

        fake.queueDelayed(BackendEvent.FileLoaded)
        fake.queueDelayed(BackendEvent.PauseChanged(false))
        assertEquals(listOf<BackendEvent>(BackendEvent.FileStarted(entryId = 10L)), delivered)

        assertEquals(2, fake.flushDelayed())
        assertEquals(
            listOf(
                BackendEvent.FileStarted(entryId = 10L),
                BackendEvent.FileLoaded,
                BackendEvent.PauseChanged(false),
            ),
            delivered,
        )
        assertEquals(0, fake.flushDelayed())

        fake.setEventListener(null)
        assertFalse(fake.hasEventListener())
        assertFalse(fake.emit(BackendEvent.BackendShutdown))
        assertEquals(3, delivered.size)
    }

    @Test
    fun flushDelayedRetainsQueuedEventsWhenNoListenerIsRegistered() {
        val fake = FakePlaybackBackend()
        val first = BackendEvent.FileStarted(entryId = 1L)
        val second = BackendEvent.FileLoaded

        fake.queueDelayed(first)
        fake.queueDelayed(second)

        // No listener registered: events must be retained, not discarded
        assertEquals(0, fake.flushDelayed())

        val delivered = mutableListOf<BackendEvent>()
        fake.setEventListener { delivered.add(it) }

        assertEquals(2, fake.flushDelayed())
        assertEquals(listOf(first, second), delivered)
        assertEquals(0, fake.flushDelayed())
    }
}
