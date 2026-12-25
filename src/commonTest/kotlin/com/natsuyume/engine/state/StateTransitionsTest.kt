package com.natsuyume.engine.state

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.model.MediaLocation
import com.natsuyume.engine.model.PlaybackPosition
import com.natsuyume.engine.model.TrackId
import com.natsuyume.engine.model.TrackRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class StateTransitionsTest {
    private val sampleTrack = TrackRef(
        id = TrackId("t1"),
        location = MediaLocation("/music/t1.flac"),
    )
    private val secondTrack = TrackRef(
        id = TrackId("t2"),
        location = MediaLocation("/music/t2.flac"),
    )
    private val sampleError = EngineError.Initialization("boom")

    @Test
    fun engineLifecycleStateTransitionsMatchContract() {
        val states = listOf(
            EngineLifecycleState.Uninitialized,
            EngineLifecycleState.Initializing,
            EngineLifecycleState.Ready,
            EngineLifecycleState.Failed(sampleError),
            EngineLifecycleState.ShuttingDown,
            EngineLifecycleState.Shutdown,
        )

        val expected = mapOf(
            EngineLifecycleState.Uninitialized to setOf(
                EngineLifecycleState.Initializing::class,
                EngineLifecycleState.Shutdown::class,
            ),
            EngineLifecycleState.Initializing to setOf(
                EngineLifecycleState.Ready::class,
                EngineLifecycleState.Failed::class,
                EngineLifecycleState.ShuttingDown::class,
            ),
            EngineLifecycleState.Ready to setOf(
                EngineLifecycleState.ShuttingDown::class,
                EngineLifecycleState.Failed::class,
            ),
            EngineLifecycleState.Failed(sampleError) to setOf(
                EngineLifecycleState.ShuttingDown::class,
            ),
            EngineLifecycleState.ShuttingDown to setOf(
                EngineLifecycleState.Shutdown::class,
            ),
            EngineLifecycleState.Shutdown to emptySet(),
        )

        for (from in states) {
            for (to in states) {
                val shouldAllow = to::class in expected.getValue(from)
                assertEquals(
                    shouldAllow,
                    from.canTransitionTo(to),
                    "Unexpected lifecycle transition $from -> $to",
                )
            }
        }
    }

    @Test
    fun playbackStateTransitionsMatchContractIncludingNoReadyToPaused() {
        val states = listOf(
            PlaybackState.Idle,
            PlaybackState.Loading(sampleTrack),
            PlaybackState.Ready(sampleTrack, PlaybackPosition.ZERO),
            PlaybackState.Playing(sampleTrack, PlaybackPosition(1000L)),
            PlaybackState.Paused(sampleTrack, PlaybackPosition(1000L)),
            PlaybackState.Ended(sampleTrack),
            PlaybackState.Failed(sampleTrack, sampleError),
        )

        val expected = mapOf(
            PlaybackState.Idle to setOf(
                PlaybackState.Loading::class,
                PlaybackState.Failed::class,
            ),
            PlaybackState.Loading(sampleTrack) to setOf(
                PlaybackState.Loading::class,
                PlaybackState.Ready::class,
                PlaybackState.Playing::class,
                PlaybackState.Failed::class,
                PlaybackState.Idle::class,
            ),
            PlaybackState.Ready(sampleTrack, PlaybackPosition.ZERO) to setOf(
                PlaybackState.Playing::class,
                PlaybackState.Loading::class,
                PlaybackState.Idle::class,
                PlaybackState.Failed::class,
            ),
            PlaybackState.Playing(sampleTrack, PlaybackPosition(1000L)) to setOf(
                PlaybackState.Paused::class,
                PlaybackState.Ended::class,
                PlaybackState.Loading::class,
                PlaybackState.Idle::class,
                PlaybackState.Failed::class,
            ),
            PlaybackState.Paused(sampleTrack, PlaybackPosition(1000L)) to setOf(
                PlaybackState.Playing::class,
                PlaybackState.Loading::class,
                PlaybackState.Idle::class,
                PlaybackState.Failed::class,
            ),
            PlaybackState.Ended(sampleTrack) to setOf(
                PlaybackState.Loading::class,
                PlaybackState.Playing::class,
                PlaybackState.Idle::class,
                PlaybackState.Failed::class,
            ),
            PlaybackState.Failed(sampleTrack, sampleError) to setOf(
                PlaybackState.Loading::class,
                PlaybackState.Idle::class,
            ),
        )

        for (from in states) {
            for (to in states) {
                val shouldAllow = to::class in expected.getValue(from)
                assertEquals(
                    shouldAllow,
                    from.canTransitionTo(to),
                    "Unexpected playback transition $from -> $to",
                )
            }
        }

        // Explicitly verify Ready and Paused are distinct and Ready -> Paused is rejected
        val ready = PlaybackState.Ready(sampleTrack, PlaybackPosition.ZERO)
        val paused = PlaybackState.Paused(sampleTrack, PlaybackPosition.ZERO)
        assertNotEquals<PlaybackState>(ready, paused)
        assertFalse(ready.canTransitionTo(paused))

        // Explicitly verify track replacement during Loading is allowed
        assertTrue(PlaybackState.Loading(sampleTrack).canTransitionTo(PlaybackState.Loading(secondTrack)))

        // Failed retains optional track and exact EngineError
        val failedWithoutTrack = PlaybackState.Failed(track = null, error = sampleError)
        assertEquals(null, failedWithoutTrack.track)
        assertSame(sampleError, failedWithoutTrack.error)
    }
}
