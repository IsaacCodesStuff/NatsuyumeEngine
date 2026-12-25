package com.natsuyume.engine

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.internal.EngineResource
import com.natsuyume.engine.internal.StateUpdateResult
import com.natsuyume.engine.logging.EngineLogger
import com.natsuyume.engine.logging.LogLevel
import com.natsuyume.engine.model.EngineConfig
import com.natsuyume.engine.model.MediaLocation
import com.natsuyume.engine.model.PlaybackPosition
import com.natsuyume.engine.model.TrackId
import com.natsuyume.engine.model.TrackRef
import com.natsuyume.engine.state.EngineLifecycleState
import com.natsuyume.engine.state.PlaybackSnapshot
import com.natsuyume.engine.state.PlaybackState
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame

class PlaybackSnapshotEngineTest {
    private object SilentLogger : EngineLogger {
        override fun log(level: LogLevel, tag: String, message: String, throwable: Throwable?) = Unit
    }

    private fun testConfig() = EngineConfig(logger = SilentLogger, minimumLogLevel = LogLevel.DEBUG)

    private val track1 = TrackRef(
        id = TrackId("track-1"),
        location = MediaLocation("/music/track-1.flac"),
    )

    private class FakeResource(
        override val name: String,
        private val onInit: () -> EngineResult<Unit> = { EngineResult.Success(Unit) },
        private val onRelease: () -> EngineResult<Unit> = { EngineResult.Success(Unit) },
    ) : EngineResource {
        var releaseCount = 0

        override fun initialize(): EngineResult<Unit> = onInit()

        override fun release(): EngineResult<Unit> {
            releaseCount++
            return onRelease()
        }
    }

    @Test
    fun publicDefaultEngineStartsUninitializedIdleAndIsReadOnly() {
        val engine = NatsuyumeEngine()
        val expected = PlaybackSnapshot(
            lifecycleState = EngineLifecycleState.Uninitialized,
            playbackState = PlaybackState.Idle,
        )
        assertEquals(expected, engine.playbackSnapshot.value)
        assertEquals(listOf(expected), engine.playbackSnapshot.replayCache)
        assertEquals(0L, engine.stateStore.currentGeneration())
        assertFalse(engine.playbackSnapshot is MutableStateFlow<*>)
    }

    @Test
    fun initializeAndShutdownPublishOrderedLifecycleSnapshots() = runTest {
        val observed = mutableListOf<PlaybackSnapshot>()
        val engine = NatsuyumeEngine(testConfig(), listOf(FakeResource("R1")))
        val collector = launch(Dispatchers.Unconfined) {
            engine.playbackSnapshot.collect { observed.add(it) }
        }

        assertEquals(EngineResult.Success(Unit), engine.initialize())
        assertEquals(0L, engine.stateStore.currentGeneration())
        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(0L, engine.stateStore.currentGeneration())

        // Repeated shutdown is idempotent and does not emit duplicate snapshots
        assertEquals(EngineResult.Success(Unit), engine.shutdown())

        assertEquals(
            listOf(
                PlaybackSnapshot(EngineLifecycleState.Uninitialized, PlaybackState.Idle),
                PlaybackSnapshot(EngineLifecycleState.Initializing, PlaybackState.Idle),
                PlaybackSnapshot(EngineLifecycleState.Ready, PlaybackState.Idle),
                PlaybackSnapshot(EngineLifecycleState.ShuttingDown, PlaybackState.Idle),
                PlaybackSnapshot(EngineLifecycleState.Shutdown, PlaybackState.Idle),
            ),
            observed,
        )

        collector.cancel()
        collector.join()
    }

    @Test
    fun initializationFailurePublishesFailedSnapshotWithoutIncrementingGeneration() = runTest {
        val initError = EngineError.Initialization("bootstrap failed")
        val resource = FakeResource("R1", onInit = { EngineResult.Failure(initError) })
        val engine = NatsuyumeEngine(testConfig(), listOf(resource))
        val observed = mutableListOf<PlaybackSnapshot>()
        val collector = launch(Dispatchers.Unconfined) {
            engine.playbackSnapshot.collect { observed.add(it) }
        }

        val failure = assertIs<EngineResult.Failure>(engine.initialize())
        assertSame(initError, failure.error)
        assertEquals(1, resource.releaseCount)
        assertEquals(0L, engine.stateStore.currentGeneration())
        assertEquals(
            PlaybackSnapshot(EngineLifecycleState.Failed(initError), PlaybackState.Idle),
            engine.playbackSnapshot.value,
        )

        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(0L, engine.stateStore.currentGeneration())
        assertEquals(
            listOf(
                PlaybackSnapshot(EngineLifecycleState.Uninitialized, PlaybackState.Idle),
                PlaybackSnapshot(EngineLifecycleState.Initializing, PlaybackState.Idle),
                PlaybackSnapshot(EngineLifecycleState.Failed(initError), PlaybackState.Idle),
                PlaybackSnapshot(EngineLifecycleState.ShuttingDown, PlaybackState.Idle),
                PlaybackSnapshot(EngineLifecycleState.Shutdown, PlaybackState.Idle),
            ),
            observed,
        )

        collector.cancel()
        collector.join()
    }

    @Test
    fun initializationExceptionRollsBackAndPublishesFailedSnapshot() {
        val boom = IllegalStateException("unexpected init failure")
        val resource = FakeResource("R1", onInit = { throw boom })
        val engine = NatsuyumeEngine(testConfig(), listOf(resource))

        val thrown = assertFailsWith<IllegalStateException> {
            engine.initialize()
        }
        assertSame(boom, thrown)
        assertEquals(1, resource.releaseCount)
        assertEquals(0L, engine.stateStore.currentGeneration())

        val snapshot = engine.playbackSnapshot.value
        val failed = assertIs<EngineLifecycleState.Failed>(snapshot.lifecycleState)
        assertSame(boom, failed.error.cause)
        assertEquals(PlaybackState.Idle, snapshot.playbackState)
    }

    @Test
    fun shutdownBeforeInitializationPublishesShutdownWithoutIncrementingGeneration() {
        val resource = FakeResource("R1")
        val engine = NatsuyumeEngine(testConfig(), listOf(resource))

        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(0, resource.releaseCount)
        assertEquals(0L, engine.stateStore.currentGeneration())
        assertEquals(
            PlaybackSnapshot(EngineLifecycleState.Shutdown, PlaybackState.Idle),
            engine.playbackSnapshot.value,
        )
    }

    @Test
    fun shutdownDuringActivePlaybackResetsToIdleAndInvalidatesGenerationOnce() = runTest {
        val engine = NatsuyumeEngine(testConfig(), listOf(FakeResource("R1")))
        assertEquals(EngineResult.Success(Unit), engine.initialize())

        val g1 = assertIs<EngineResult.Success<Long>>(engine.stateStore.beginLoading(track1)).value
        assertEquals(StateUpdateResult.Applied, engine.stateStore.transitionTo(g1, PlaybackState.Playing(track1, PlaybackPosition(1_500L))))

        val observed = mutableListOf<PlaybackSnapshot>()
        val collector = launch(Dispatchers.Unconfined) {
            engine.playbackSnapshot.collect { observed.add(it) }
        }

        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(g1 + 1L, engine.stateStore.currentGeneration())
        assertEquals(
            PlaybackSnapshot(EngineLifecycleState.Shutdown, PlaybackState.Idle),
            engine.playbackSnapshot.value,
        )
        assertEquals(
            listOf(
                PlaybackSnapshot(EngineLifecycleState.Ready, PlaybackState.Playing(track1, PlaybackPosition(1_500L))),
                PlaybackSnapshot(EngineLifecycleState.ShuttingDown, PlaybackState.Idle),
                PlaybackSnapshot(EngineLifecycleState.Shutdown, PlaybackState.Idle),
            ),
            observed,
        )

        // Prior session updates are rejected after shutdown
        val postShutdown = assertIs<StateUpdateResult.Rejected>(
            engine.stateStore.updatePosition(g1, PlaybackPosition(2_000L)),
        )
        assertIs<EngineError.InvalidState>(postShutdown.error)

        // Repeated shutdown does not bump generation again
        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(g1 + 1L, engine.stateStore.currentGeneration())

        collector.cancel()
        collector.join()
    }

    @Test
    fun reentrantUnconfinedCollectorCanTriggerShutdownOnReadyWithoutDeadlock() = runTest {
        val engine = NatsuyumeEngine(testConfig(), listOf(FakeResource("R1")))
        val observed = mutableListOf<PlaybackSnapshot>()
        var shutdownResult: EngineResult<Unit>? = null

        val collector = launch(Dispatchers.Unconfined) {
            engine.playbackSnapshot.collect { snapshot ->
                observed.add(snapshot)
                if (snapshot.lifecycleState === EngineLifecycleState.Ready) {
                    shutdownResult = engine.shutdown()
                }
            }
        }

        assertEquals(EngineResult.Success(Unit), engine.initialize())
        assertEquals(EngineResult.Success(Unit), shutdownResult)
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
        assertEquals(
            PlaybackSnapshot(EngineLifecycleState.Shutdown, PlaybackState.Idle),
            engine.playbackSnapshot.value,
        )
        assertEquals(PlaybackSnapshot(EngineLifecycleState.Shutdown, PlaybackState.Idle), observed.last())

        collector.cancel()
        collector.join()
    }

    @Test
    fun throwingUnconfinedCollectorDoesNotPropagateIntoEngineOrStuckPublication() = runTest {
        val engine = NatsuyumeEngine(testConfig(), listOf(FakeResource("R1")))
        assertEquals(EngineResult.Success(Unit), engine.initialize())

        val caught = mutableListOf<Throwable>()
        val healthyObserved = mutableListOf<PlaybackSnapshot>()
        val handler = CoroutineExceptionHandler { _, error -> caught.add(error) }
        val boom = IllegalStateException("collector exploded")

        val failingCollector = launch(Dispatchers.Unconfined + SupervisorJob() + handler) {
            engine.playbackSnapshot.collect { snapshot ->
                if (snapshot.playbackState is PlaybackState.Loading) {
                    throw boom
                }
            }
        }
        val healthyCollector = launch(Dispatchers.Unconfined) {
            engine.playbackSnapshot.collect { healthyObserved.add(it) }
        }

        val g1 = assertIs<EngineResult.Success<Long>>(engine.stateStore.beginLoading(track1)).value
        failingCollector.join()
        assertEquals(listOf<Throwable>(boom), caught)

        assertEquals(EngineResult.Success(Unit), engine.shutdown())
        assertEquals(g1 + 1L, engine.stateStore.currentGeneration())
        assertEquals(
            PlaybackSnapshot(EngineLifecycleState.Shutdown, PlaybackState.Idle),
            engine.playbackSnapshot.value,
        )
        assertEquals(
            PlaybackSnapshot(EngineLifecycleState.Shutdown, PlaybackState.Idle),
            healthyObserved.last(),
        )

        healthyCollector.cancel()
        healthyCollector.join()
    }
}
