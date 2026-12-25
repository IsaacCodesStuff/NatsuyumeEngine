package com.natsuyume.engine.internal

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.model.MediaDuration
import com.natsuyume.engine.model.MediaLocation
import com.natsuyume.engine.model.PlaybackPosition
import com.natsuyume.engine.model.TrackId
import com.natsuyume.engine.model.TrackRef
import com.natsuyume.engine.state.EngineLifecycleState
import com.natsuyume.engine.state.PlaybackSnapshot
import com.natsuyume.engine.state.PlaybackState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class PlaybackDurationUpdateTest {
    private val trackNoDuration = TrackRef(
        id = TrackId("track-1"),
        location = MediaLocation("/music/track-1.flac"),
        duration = null,
    )
    private val duration1 = MediaDuration(180_000L)
    private val duration2 = MediaDuration(185_500L)
    private val sampleError = EngineError.Backend(code = -1, operation = "decode", message = "decode failed")
    private val lifecycleError = EngineError.Initialization("init failed")

    private class Harness(
        initialLifecycle: EngineLifecycleState = EngineLifecycleState.Ready,
        initialSnapshotVersion: Long = 0L,
    ) {
        val monitor = LifecycleMonitor()
        var lifecycle: EngineLifecycleState = initialLifecycle
            private set
        val store = PlaybackStateStore(
            monitor = monitor,
            lifecycleStateProvider = { lifecycle },
            initialSnapshotVersion = initialSnapshotVersion,
        )

        fun setLifecycle(next: EngineLifecycleState) {
            val shouldPublish = monitor.withLock {
                val changed = store.onLifecycleChangedLocked(next)
                lifecycle = next
                changed
            }
            if (shouldPublish) {
                store.publishLatest()
            }
        }
    }

    @Test
    fun updateDurationUpdatesAllowedStatesWithoutChangingKindOrGeneration() = runTest {
        val harness = Harness()
        val observed = mutableListOf<PlaybackSnapshot>()
        val collector = launch(Dispatchers.Unconfined) {
            harness.store.snapshot.collect { observed.add(it) }
        }

        // Rejected in Idle
        val idleRes = assertIs<StateUpdateResult.Rejected>(harness.store.updateDuration(0L, duration1))
        assertIs<EngineError.InvalidState>(idleRes.error)

        // Allowed in Loading
        val g1 = assertIs<EngineResult.Success<Long>>(harness.store.beginLoading(trackNoDuration)).value
        assertEquals(StateUpdateResult.Applied, harness.store.updateDuration(g1, duration1))
        assertEquals(
            PlaybackState.Loading(trackNoDuration.copy(duration = duration1)),
            harness.store.snapshot.value.playbackState,
        )
        assertEquals(g1, harness.store.currentGeneration())

        // Identical duration does not emit duplicate snapshot
        val countBeforeRepeat = observed.size
        assertEquals(StateUpdateResult.Applied, harness.store.updateDuration(g1, duration1))
        assertEquals(countBeforeRepeat, observed.size)

        // Allowed in Ready, preserving Ready kind and position
        val readyTrack = trackNoDuration.copy(duration = duration1)
        assertEquals(
            StateUpdateResult.Applied,
            harness.store.transitionTo(g1, PlaybackState.Ready(readyTrack, PlaybackPosition(500L))),
        )
        assertEquals(StateUpdateResult.Applied, harness.store.updateDuration(g1, duration2))
        assertEquals(
            PlaybackState.Ready(trackNoDuration.copy(duration = duration2), PlaybackPosition(500L)),
            harness.store.snapshot.value.playbackState,
        )

        // Allowed in Playing, preserving Playing kind and position
        val playingTrack = trackNoDuration.copy(duration = duration2)
        assertEquals(
            StateUpdateResult.Applied,
            harness.store.transitionTo(g1, PlaybackState.Playing(playingTrack, PlaybackPosition(2_000L))),
        )
        assertEquals(StateUpdateResult.Applied, harness.store.updateDuration(g1, duration1))
        assertEquals(
            PlaybackState.Playing(trackNoDuration.copy(duration = duration1), PlaybackPosition(2_000L)),
            harness.store.snapshot.value.playbackState,
        )

        // Allowed in Paused, preserving Paused kind and position
        assertEquals(
            StateUpdateResult.Applied,
            harness.store.transitionTo(g1, PlaybackState.Paused(readyTrack, PlaybackPosition(2_000L))),
        )
        val countBeforePausedRepeat = observed.size
        assertEquals(StateUpdateResult.Applied, harness.store.updateDuration(g1, duration1))
        assertEquals(countBeforePausedRepeat, observed.size)
        assertEquals(StateUpdateResult.Applied, harness.store.updateDuration(g1, duration2))
        assertEquals(
            PlaybackState.Paused(trackNoDuration.copy(duration = duration2), PlaybackPosition(2_000L)),
            harness.store.snapshot.value.playbackState,
        )

        // Generation unchanged across all duration updates
        assertEquals(g1, harness.store.currentGeneration())

        // Stale generation is ignored without mutation
        val g2 = assertIs<EngineResult.Success<Long>>(harness.store.beginLoading(trackNoDuration)).value
        val stale = assertIs<StateUpdateResult.IgnoredStale>(harness.store.updateDuration(g1, duration1))
        assertEquals(g1, stale.expectedGeneration)
        assertEquals(g2, stale.activeGeneration)
        assertEquals(PlaybackState.Loading(trackNoDuration), harness.store.snapshot.value.playbackState)

        // Rejected in Ended and Failed
        assertEquals(
            StateUpdateResult.Applied,
            harness.store.transitionTo(g2, PlaybackState.Playing(trackNoDuration, PlaybackPosition.ZERO)),
        )
        assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(g2, PlaybackState.Ended(trackNoDuration)))
        assertIs<EngineError.InvalidState>(
            assertIs<StateUpdateResult.Rejected>(harness.store.updateDuration(g2, duration1)).error,
        )
        assertEquals(
            StateUpdateResult.Applied,
            harness.store.transitionTo(g2, PlaybackState.Failed(trackNoDuration, sampleError)),
        )
        assertIs<EngineError.InvalidState>(
            assertIs<StateUpdateResult.Rejected>(harness.store.updateDuration(g2, duration1)).error,
        )

        collector.cancel()
        collector.join()
    }

    @Test
    fun updateDurationRejectsNonReadyLifecycleStates() {
        val harness = Harness(EngineLifecycleState.Uninitialized)
        val nonReady = listOf(
            EngineLifecycleState.Uninitialized,
            EngineLifecycleState.Initializing,
            EngineLifecycleState.Failed(lifecycleError),
            EngineLifecycleState.ShuttingDown,
            EngineLifecycleState.Shutdown,
        )
        for (state in nonReady) {
            harness.setLifecycle(state)
            val rejected = assertIs<StateUpdateResult.Rejected>(harness.store.updateDuration(0L, duration1))
            assertIs<EngineError.InvalidState>(rejected.error)
            assertEquals(0L, harness.store.currentGeneration())
            assertEquals(PlaybackState.Idle, harness.store.snapshot.value.playbackState)
        }
    }

    @Test
    fun updateDurationSnapshotVersionOverflowLeavesStateUntouched() {
        val harness = Harness(
            initialLifecycle = EngineLifecycleState.Ready,
            initialSnapshotVersion = Long.MAX_VALUE - 2L,
        )
        val g1 = assertIs<EngineResult.Success<Long>>(harness.store.beginLoading(trackNoDuration)).value
        // Version is now Long.MAX_VALUE - 1; updating duration advances it to Long.MAX_VALUE
        assertEquals(StateUpdateResult.Applied, harness.store.updateDuration(g1, duration1))
        // Identical duration does not overflow because snapshot version does not increment
        assertEquals(StateUpdateResult.Applied, harness.store.updateDuration(g1, duration1))
        // Changed duration overflows cleanly without mutating state or generation
        assertFailsWith<IllegalStateException> {
            harness.store.updateDuration(g1, duration2)
        }
        assertEquals(
            PlaybackState.Loading(trackNoDuration.copy(duration = duration1)),
            harness.store.snapshot.value.playbackState,
        )
        assertEquals(g1, harness.store.currentGeneration())
    }
}
