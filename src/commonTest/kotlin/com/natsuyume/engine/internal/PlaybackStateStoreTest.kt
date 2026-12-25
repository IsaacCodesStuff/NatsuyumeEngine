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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PlaybackStateStoreTest {
    private val track1 = TrackRef(
        id = TrackId("t1"),
        location = MediaLocation("/music/t1.flac"),
        duration = MediaDuration(10_000L),
    )
    private val track1Updated = track1.copy(duration = MediaDuration(12_000L))
    private val track2 = TrackRef(
        id = TrackId("t2"),
        location = MediaLocation("/music/t2.flac"),
        duration = MediaDuration(20_000L),
    )
    private val sampleError = EngineError.Backend(code = -1, operation = "decode", message = "decode failed")
    private val lifecycleError = EngineError.Initialization("init failed")

    private class Harness(
        initialLifecycle: EngineLifecycleState = EngineLifecycleState.Uninitialized,
        initialGeneration: Long = 0L,
        initialSnapshotVersion: Long = 0L,
    ) {
        val monitor = LifecycleMonitor()
        var lifecycle: EngineLifecycleState = initialLifecycle
            private set
        val store = PlaybackStateStore(
            monitor = monitor,
            lifecycleStateProvider = { lifecycle },
            initialGeneration = initialGeneration,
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
    fun initialSnapshotAndGenerationMatchContract() {
        val harness = Harness()
        val expected = PlaybackSnapshot(
            lifecycleState = EngineLifecycleState.Uninitialized,
            playbackState = PlaybackState.Idle,
        )
        assertEquals(expected, harness.store.snapshot.value)
        assertEquals(listOf(expected), harness.store.snapshot.replayCache)
        assertEquals(0L, harness.store.currentGeneration())
        assertFalse(harness.store.snapshot is MutableStateFlow<*>)
    }

    @Test
    fun beginLoadingMintsGenerationsAndSupportsReplacementIncludingSameTrackId() {
        val harness = Harness(EngineLifecycleState.Ready)
        assertEquals(0L, harness.store.currentGeneration())

        val g1 = assertIs<EngineResult.Success<Long>>(harness.store.beginLoading(track1)).value
        assertEquals(1L, g1)
        assertEquals(1L, harness.store.currentGeneration())
        assertEquals(PlaybackSnapshot(EngineLifecycleState.Ready, PlaybackState.Loading(track1)), harness.store.snapshot.value)

        // Replacement while Loading with a different track increments generation
        val g2 = assertIs<EngineResult.Success<Long>>(harness.store.beginLoading(track2)).value
        assertEquals(2L, g2)
        assertEquals(PlaybackState.Loading(track2), harness.store.snapshot.value.playbackState)

        // Same-TrackId (and even same-TrackRef) replacement still increments generation
        val g3 = assertIs<EngineResult.Success<Long>>(harness.store.beginLoading(track2)).value
        assertEquals(3L, g3)
        assertEquals(PlaybackState.Loading(track2), harness.store.snapshot.value.playbackState)

        // Move to Playing then reload same TrackId
        assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(g3, PlaybackState.Playing(track2, PlaybackPosition(2_000L))))
        val g4 = assertIs<EngineResult.Success<Long>>(harness.store.beginLoading(track2)).value
        assertEquals(4L, g4)
        assertEquals(PlaybackState.Loading(track2), harness.store.snapshot.value.playbackState)

        // Prior generations are rejected as stale
        val staleTransition = assertIs<StateUpdateResult.IgnoredStale>(
            harness.store.transitionTo(g3, PlaybackState.Paused(track2, PlaybackPosition(2_000L))),
        )
        assertEquals(g3, staleTransition.expectedGeneration)
        assertEquals(g4, staleTransition.activeGeneration)
        assertEquals(PlaybackState.Loading(track2), harness.store.snapshot.value.playbackState)
    }

    @Test
    fun sameTrackRefReloadDoesNotEmitDuplicateSnapshot() = runTest {
        val harness = Harness(EngineLifecycleState.Ready)
        val observed = mutableListOf<PlaybackSnapshot>()
        val collector = launch(Dispatchers.Unconfined) {
            harness.store.snapshot.collect { observed.add(it) }
        }

        val g1 = assertIs<EngineResult.Success<Long>>(harness.store.beginLoading(track1)).value
        val g2 = assertIs<EngineResult.Success<Long>>(harness.store.beginLoading(track1)).value
        assertEquals(g1 + 1L, g2)
        assertEquals(
            listOf(
                PlaybackSnapshot(EngineLifecycleState.Ready, PlaybackState.Idle),
                PlaybackSnapshot(EngineLifecycleState.Ready, PlaybackState.Loading(track1)),
            ),
            observed,
        )

        collector.cancel()
        collector.join()
    }

    @Test
    fun fullM1TransitionMatrixIsEnforcedWithoutDivergence() {
        val sampleStates = listOf(
            PlaybackState.Idle,
            PlaybackState.Loading(track1),
            PlaybackState.Ready(track1, PlaybackPosition.ZERO),
            PlaybackState.Playing(track1, PlaybackPosition(1_000L)),
            PlaybackState.Paused(track1, PlaybackPosition(1_000L)),
            PlaybackState.Ended(track1),
            PlaybackState.Failed(track1, sampleError),
        )

        for (from in sampleStates) {
            for (rawTo in sampleStates) {
                val to = if (from === PlaybackState.Idle && rawTo is PlaybackState.Failed) {
                    PlaybackState.Failed(null, sampleError)
                } else {
                    rawTo
                }
                val caseHarness = Harness(EngineLifecycleState.Ready)
                val gen = driveTo(caseHarness, from)
                val before = caseHarness.store.snapshot.value
                val result = caseHarness.store.transitionTo(gen, to)

                if (to is PlaybackState.Loading) {
                    val rejected = assertIs<StateUpdateResult.Rejected>(result)
                    assertIs<EngineError.InvalidState>(rejected.error)
                    assertEquals(before, caseHarness.store.snapshot.value)
                } else {
                    val expectedAllowed = from.canTransitionTo(to)
                    if (expectedAllowed) {
                        assertEquals(
                            StateUpdateResult.Applied,
                            result,
                            "Expected transition $from -> $to to be Applied",
                        )
                        assertEquals(to, caseHarness.store.snapshot.value.playbackState)
                        if (to === PlaybackState.Idle) {
                            assertEquals(gen + 1L, caseHarness.store.currentGeneration())
                        } else {
                            assertEquals(gen, caseHarness.store.currentGeneration())
                        }
                    } else {
                        val rejected = assertIs<StateUpdateResult.Rejected>(
                            result,
                            "Expected transition $from -> $to to be Rejected",
                        )
                        assertIs<EngineError.InvalidState>(rejected.error)
                        assertEquals(before, caseHarness.store.snapshot.value)
                        assertEquals(gen, caseHarness.store.currentGeneration())
                    }
                }
            }
        }
    }

    @Test
    fun trackIdentityValidationMatchesActiveTrackAndFailedContract() {
        val harness = Harness(EngineLifecycleState.Ready)

        // Idle -> Failed(track, err) is rejected; Idle -> Failed(null, err) is accepted
        val idleWithTrack = assertIs<StateUpdateResult.Rejected>(
            harness.store.transitionTo(0L, PlaybackState.Failed(track1, sampleError)),
        )
        assertIs<EngineError.InvalidArgument>(idleWithTrack.error)
        assertEquals(PlaybackState.Idle, harness.store.snapshot.value.playbackState)

        assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(0L, PlaybackState.Failed(null, sampleError)))
        assertEquals(PlaybackState.Failed(null, sampleError), harness.store.snapshot.value.playbackState)
        assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(0L, PlaybackState.Idle))
        assertEquals(1L, harness.store.currentGeneration())

        // Active track mismatches are rejected without mutating snapshot
        val g2 = assertIs<EngineResult.Success<Long>>(harness.store.beginLoading(track1)).value
        val before = harness.store.snapshot.value

        val mismatchedReady = assertIs<StateUpdateResult.Rejected>(
            harness.store.transitionTo(g2, PlaybackState.Ready(track2, PlaybackPosition.ZERO)),
        )
        assertIs<EngineError.InvalidArgument>(mismatchedReady.error)
        assertEquals(before, harness.store.snapshot.value)

        // Updated TrackRef with matching TrackId is allowed
        assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(g2, PlaybackState.Ready(track1Updated, PlaybackPosition.ZERO)))
        assertEquals(PlaybackState.Ready(track1Updated, PlaybackPosition.ZERO), harness.store.snapshot.value.playbackState)

        // Mismatched failure track is rejected; null failure track is allowed
        val mismatchedFail = assertIs<StateUpdateResult.Rejected>(
            harness.store.transitionTo(g2, PlaybackState.Failed(track2, sampleError)),
        )
        assertIs<EngineError.InvalidArgument>(mismatchedFail.error)
        assertEquals(PlaybackState.Ready(track1Updated, PlaybackPosition.ZERO), harness.store.snapshot.value.playbackState)

        assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(g2, PlaybackState.Failed(null, sampleError)))
        assertEquals(PlaybackState.Failed(null, sampleError), harness.store.snapshot.value.playbackState)
    }

    @Test
    fun updatePositionAllowsAllowedStatesBackwardAndBeyondDurationWithoutClamping() = runTest {
        val harness = Harness(EngineLifecycleState.Ready)
        val observed = mutableListOf<PlaybackSnapshot>()
        val collector = launch(Dispatchers.Unconfined) {
            harness.store.snapshot.collect { observed.add(it) }
        }

        // Rejected in Idle
        assertIs<EngineError.InvalidState>(
            assertIs<StateUpdateResult.Rejected>(harness.store.updatePosition(0L, PlaybackPosition(100L))).error,
        )

        // Rejected in Loading
        val g1 = assertIs<EngineResult.Success<Long>>(harness.store.beginLoading(track1)).value
        assertIs<EngineError.InvalidState>(
            assertIs<StateUpdateResult.Rejected>(harness.store.updatePosition(g1, PlaybackPosition(100L))).error,
        )

        // Allowed in Ready, preserves Ready kind
        assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(g1, PlaybackState.Ready(track1, PlaybackPosition.ZERO)))
        assertEquals(StateUpdateResult.Applied, harness.store.updatePosition(g1, PlaybackPosition(250L)))
        assertEquals(PlaybackState.Ready(track1, PlaybackPosition(250L)), harness.store.snapshot.value.playbackState)

        // Allowed in Playing: forward, equal (no duplicate emission), backward, beyond duration
        assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(g1, PlaybackState.Playing(track1, PlaybackPosition(250L))))
        val countBeforeRepeat = observed.size
        assertEquals(StateUpdateResult.Applied, harness.store.updatePosition(g1, PlaybackPosition(250L)))
        assertEquals(countBeforeRepeat, observed.size)

        assertEquals(StateUpdateResult.Applied, harness.store.updatePosition(g1, PlaybackPosition(5_000L)))
        assertEquals(StateUpdateResult.Applied, harness.store.updatePosition(g1, PlaybackPosition(1_200L)))
        assertEquals(StateUpdateResult.Applied, harness.store.updatePosition(g1, PlaybackPosition(15_000L)))
        assertEquals(PlaybackState.Playing(track1, PlaybackPosition(15_000L)), harness.store.snapshot.value.playbackState)

        // Allowed in Paused
        assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(g1, PlaybackState.Paused(track1, PlaybackPosition(15_000L))))
        assertEquals(StateUpdateResult.Applied, harness.store.updatePosition(g1, PlaybackPosition(3_000L)))
        assertEquals(PlaybackState.Paused(track1, PlaybackPosition(3_000L)), harness.store.snapshot.value.playbackState)

        // Generation unchanged by position updates
        assertEquals(g1, harness.store.currentGeneration())

        // Stale generation rejected
        val g2 = assertIs<EngineResult.Success<Long>>(harness.store.beginLoading(track2)).value
        val stalePos = assertIs<StateUpdateResult.IgnoredStale>(
            harness.store.updatePosition(g1, PlaybackPosition(999L)),
        )
        assertEquals(g1, stalePos.expectedGeneration)
        assertEquals(g2, stalePos.activeGeneration)

        // Rejected in Ended and Failed
        assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(g2, PlaybackState.Playing(track2, PlaybackPosition.ZERO)))
        assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(g2, PlaybackState.Ended(track2)))
        assertIs<EngineError.InvalidState>(
            assertIs<StateUpdateResult.Rejected>(harness.store.updatePosition(g2, PlaybackPosition(100L))).error,
        )
        assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(g2, PlaybackState.Failed(track2, sampleError)))
        assertIs<EngineError.InvalidState>(
            assertIs<StateUpdateResult.Rejected>(harness.store.updatePosition(g2, PlaybackPosition(100L))).error,
        )

        collector.cancel()
        collector.join()
    }

    @Test
    fun lifecycleGatingAndGenerationInvalidationAvoidSpuriousIncrements() {
        val harness = Harness(EngineLifecycleState.Uninitialized)

        // Non-Ready states reject beginLoading, transitionTo, and updatePosition
        val nonReadyStates = listOf(
            EngineLifecycleState.Uninitialized,
            EngineLifecycleState.Initializing,
            EngineLifecycleState.Failed(lifecycleError),
            EngineLifecycleState.ShuttingDown,
            EngineLifecycleState.Shutdown,
        )
        for (state in nonReadyStates) {
            harness.setLifecycle(state)
            assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(harness.store.beginLoading(track1)).error)
            assertIs<EngineError.InvalidState>(assertIs<StateUpdateResult.Rejected>(harness.store.transitionTo(0L, PlaybackState.Failed(null, sampleError))).error)
            assertIs<EngineError.InvalidState>(assertIs<StateUpdateResult.Rejected>(harness.store.updatePosition(0L, PlaybackPosition(10L))).error)
            assertEquals(0L, harness.store.currentGeneration())
            assertEquals(PlaybackState.Idle, harness.store.snapshot.value.playbackState)
        }

        // Active session invalidated once when leaving Ready
        val activeHarness = Harness(EngineLifecycleState.Ready)
        val g1 = assertIs<EngineResult.Success<Long>>(activeHarness.store.beginLoading(track1)).value
        assertEquals(StateUpdateResult.Applied, activeHarness.store.transitionTo(g1, PlaybackState.Playing(track1, PlaybackPosition(500L))))
        activeHarness.setLifecycle(EngineLifecycleState.ShuttingDown)
        assertEquals(g1 + 1L, activeHarness.store.currentGeneration())
        assertEquals(PlaybackSnapshot(EngineLifecycleState.ShuttingDown, PlaybackState.Idle), activeHarness.store.snapshot.value)

        // Consecutive Shutdown transition does not increment generation again
        activeHarness.setLifecycle(EngineLifecycleState.Shutdown)
        assertEquals(g1 + 1L, activeHarness.store.currentGeneration())
        assertEquals(PlaybackSnapshot(EngineLifecycleState.Shutdown, PlaybackState.Idle), activeHarness.store.snapshot.value)

        // Post-shutdown update with old generation is rejected as InvalidState
        val afterShutdown = assertIs<StateUpdateResult.Rejected>(
            activeHarness.store.updatePosition(g1, PlaybackPosition(1_000L)),
        )
        assertIs<EngineError.InvalidState>(afterShutdown.error)
    }

    @Test
    fun generationAndSnapshotVersionOverflowGuardsPreventWraparoundAndPartialMutation() {
        // Generation overflow on beginLoading
        val genOverflowLoad = Harness(
            initialLifecycle = EngineLifecycleState.Ready,
            initialGeneration = Long.MAX_VALUE,
        )
        assertFailsWith<IllegalStateException> {
            genOverflowLoad.store.beginLoading(track1)
        }
        assertEquals(Long.MAX_VALUE, genOverflowLoad.store.currentGeneration())
        assertEquals(PlaybackState.Idle, genOverflowLoad.store.snapshot.value.playbackState)

        // Generation overflow on transitionTo(Idle) from active state, while updatePosition still succeeds
        val genOverflowIdle = Harness(
            initialLifecycle = EngineLifecycleState.Ready,
            initialGeneration = Long.MAX_VALUE - 1L,
        )
        val maxGen = assertIs<EngineResult.Success<Long>>(genOverflowIdle.store.beginLoading(track1)).value
        assertEquals(Long.MAX_VALUE, maxGen)
        assertEquals(StateUpdateResult.Applied, genOverflowIdle.store.transitionTo(maxGen, PlaybackState.Playing(track1, PlaybackPosition.ZERO)))
        assertEquals(StateUpdateResult.Applied, genOverflowIdle.store.updatePosition(maxGen, PlaybackPosition(100L)))
        assertFailsWith<IllegalStateException> {
            genOverflowIdle.store.transitionTo(maxGen, PlaybackState.Idle)
        }
        assertEquals(Long.MAX_VALUE, genOverflowIdle.store.currentGeneration())
        assertEquals(PlaybackState.Playing(track1, PlaybackPosition(100L)), genOverflowIdle.store.snapshot.value.playbackState)

        // Generation overflow when lifecycle leaves Ready with active playback
        assertFailsWith<IllegalStateException> {
            genOverflowIdle.setLifecycle(EngineLifecycleState.ShuttingDown)
        }
        assertEquals(EngineLifecycleState.Ready, genOverflowIdle.lifecycle)
        assertEquals(Long.MAX_VALUE, genOverflowIdle.store.currentGeneration())

        // Snapshot version overflow on changed snapshot leaves state and generation untouched; unchanged commit is allowed
        val versionOverflow = Harness(
            initialLifecycle = EngineLifecycleState.Ready,
            initialSnapshotVersion = Long.MAX_VALUE,
        )
        assertFailsWith<IllegalStateException> {
            versionOverflow.store.beginLoading(track1)
        }
        assertEquals(0L, versionOverflow.store.currentGeneration())
        assertEquals(PlaybackState.Idle, versionOverflow.store.snapshot.value.playbackState)
        // Unchanged snapshot lifecycle call does not overflow
        versionOverflow.setLifecycle(EngineLifecycleState.Ready)
        assertEquals(PlaybackSnapshot(EngineLifecycleState.Ready, PlaybackState.Idle), versionOverflow.store.snapshot.value)
    }

    @Test
    fun multipleCollectorsConflationAndCancellationWorkThroughAdapter() = runTest {
        val harness = Harness(EngineLifecycleState.Ready)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val collectorAValues = mutableListOf<PlaybackSnapshot>()
        val collectorBValues = mutableListOf<PlaybackSnapshot>()

        val collectorA = launch(dispatcher, start = CoroutineStart.UNDISPATCHED) {
            harness.store.snapshot.collect { collectorAValues.add(it) }
        }
        val collectorB = launch(dispatcher, start = CoroutineStart.UNDISPATCHED) {
            harness.store.snapshot.collect { collectorBValues.add(it) }
        }

        // Immediate initial delivery
        val initial = PlaybackSnapshot(EngineLifecycleState.Ready, PlaybackState.Idle)
        assertEquals(listOf(initial), collectorAValues)
        assertEquals(listOf(initial), collectorBValues)

        // Burst of updates while dispatched collectors are paused gets conflated to latest
        val g1 = assertIs<EngineResult.Success<Long>>(harness.store.beginLoading(track1)).value
        assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(g1, PlaybackState.Playing(track1, PlaybackPosition(100L))))
        assertEquals(StateUpdateResult.Applied, harness.store.updatePosition(g1, PlaybackPosition(200L)))
        assertEquals(StateUpdateResult.Applied, harness.store.updatePosition(g1, PlaybackPosition(300L)))

        // Cancel collectorA before advancing scheduler
        collectorA.cancel()
        collectorA.join()
        testScheduler.runCurrent()

        val latest = PlaybackSnapshot(EngineLifecycleState.Ready, PlaybackState.Playing(track1, PlaybackPosition(300L)))
        assertEquals(listOf(initial), collectorAValues)
        assertEquals(listOf(initial, latest), collectorBValues)

        // Further updates continue reaching collectorB
        assertEquals(StateUpdateResult.Applied, harness.store.updatePosition(g1, PlaybackPosition(400L)))
        testScheduler.runCurrent()
        assertEquals(
            PlaybackSnapshot(EngineLifecycleState.Ready, PlaybackState.Playing(track1, PlaybackPosition(400L))),
            collectorBValues.last(),
        )

        // first() returns latest value immediately
        assertEquals(latest.copy(playbackState = PlaybackState.Playing(track1, PlaybackPosition(400L))), harness.store.snapshot.first())

        collectorB.cancel()
        collectorB.join()
    }

    @Test
    fun reentrantUnconfinedCollectorNestedMutationNeverLosesLatestSnapshot() = runTest {
        val harness = Harness(EngineLifecycleState.Ready)
        val observed = mutableListOf<PlaybackSnapshot>()
        var activeGen = 0L
        var nestedResult: StateUpdateResult? = null

        val reentrantCollector = launch(Dispatchers.Unconfined) {
            harness.store.snapshot.collect { snapshot ->
                observed.add(snapshot)
                if (snapshot.playbackState == PlaybackState.Loading(track1)) {
                    activeGen = harness.store.currentGeneration()
                    nestedResult = harness.store.transitionTo(
                        expectedGeneration = activeGen,
                        next = PlaybackState.Ready(track1, PlaybackPosition.ZERO),
                    )
                }
            }
        }

        val loadResult = assertIs<EngineResult.Success<Long>>(harness.store.beginLoading(track1))
        assertEquals(loadResult.value, activeGen)
        assertEquals(StateUpdateResult.Applied, nestedResult)

        val finalExpected = PlaybackSnapshot(
            lifecycleState = EngineLifecycleState.Ready,
            playbackState = PlaybackState.Ready(track1, PlaybackPosition.ZERO),
        )
        assertEquals(finalExpected, harness.store.snapshot.value)
        assertEquals(listOf(finalExpected), harness.store.snapshot.replayCache)
        assertEquals(
            listOf(
                PlaybackSnapshot(EngineLifecycleState.Ready, PlaybackState.Idle),
                PlaybackSnapshot(EngineLifecycleState.Ready, PlaybackState.Loading(track1)),
                finalExpected,
            ),
            observed,
        )

        reentrantCollector.cancel()
        reentrantCollector.join()
    }

    @Test
    fun collectorCancellationAndFailureDoNotStuckPublication() = runTest {
        val harness = Harness(EngineLifecycleState.Ready)
        val healthyObserved = mutableListOf<PlaybackSnapshot>()
        val cancellingObserved = mutableListOf<PlaybackSnapshot>()

        val cancellingCollector = launch(Dispatchers.Unconfined) {
            harness.store.snapshot.collect { snapshot ->
                cancellingObserved.add(snapshot)
                if (snapshot.playbackState is PlaybackState.Loading) {
                    throw CancellationException("collector stopped")
                }
            }
        }
        val healthyCollector = launch(Dispatchers.Unconfined) {
            harness.store.snapshot.collect { healthyObserved.add(it) }
        }

        val g1 = assertIs<EngineResult.Success<Long>>(harness.store.beginLoading(track1)).value
        cancellingCollector.join()
        assertTrue(cancellingCollector.isCancelled)

        assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(g1, PlaybackState.Playing(track1, PlaybackPosition(100L))))
        assertEquals(
            PlaybackSnapshot(EngineLifecycleState.Ready, PlaybackState.Playing(track1, PlaybackPosition(100L))),
            harness.store.snapshot.value,
        )
        assertEquals(
            PlaybackSnapshot(EngineLifecycleState.Ready, PlaybackState.Playing(track1, PlaybackPosition(100L))),
            healthyObserved.last(),
        )
        assertEquals(2, cancellingObserved.size)

        healthyCollector.cancel()
        healthyCollector.join()
    }

    private fun driveTo(harness: Harness, target: PlaybackState): Long {
        if (target === PlaybackState.Idle) {
            return harness.store.currentGeneration()
        }
        val gen = assertIs<EngineResult.Success<Long>>(harness.store.beginLoading(track1)).value
        when (target) {
            PlaybackState.Idle -> error("unreachable")
            is PlaybackState.Loading -> Unit
            is PlaybackState.Ready ->
                assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(gen, target))
            is PlaybackState.Playing ->
                assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(gen, target))
            is PlaybackState.Paused -> {
                assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(gen, PlaybackState.Playing(track1, target.position)))
                assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(gen, target))
            }
            is PlaybackState.Ended -> {
                assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(gen, PlaybackState.Playing(track1, PlaybackPosition.ZERO)))
                assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(gen, target))
            }
            is PlaybackState.Failed ->
                assertEquals(StateUpdateResult.Applied, harness.store.transitionTo(gen, target))
        }
        return gen
    }
}
