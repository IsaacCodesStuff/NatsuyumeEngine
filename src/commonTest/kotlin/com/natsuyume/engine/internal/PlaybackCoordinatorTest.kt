package com.natsuyume.engine.internal

import com.natsuyume.engine.NatsuyumeEngine
import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.logging.EngineLogger
import com.natsuyume.engine.logging.LogLevel
import com.natsuyume.engine.model.EngineConfig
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
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PlaybackCoordinatorTest {
    private object SilentLogger : EngineLogger {
        override fun log(level: LogLevel, tag: String, message: String, throwable: Throwable?) = Unit
    }

    private fun testConfig() = EngineConfig(logger = SilentLogger, minimumLogLevel = LogLevel.DEBUG)

    private val track1 = TrackRef(
        id = TrackId("t1"),
        location = MediaLocation("/music/t1.flac"),
        duration = MediaDuration(100_000L),
    )
    private val track2 = TrackRef(
        id = TrackId("t2"),
        location = MediaLocation("/music/t2.flac"),
        duration = MediaDuration(200_000L),
    )
    private val backendError = EngineError.Backend(code = -13, operation = "loadfile", message = "load failed")

    private fun readyEngine(resources: List<EngineResource> = emptyList()): NatsuyumeEngine {
        val engine = NatsuyumeEngine(testConfig(), resources)
        assertEquals(EngineResult.Success(Unit), engine.initialize())
        return engine
    }

    @Test
    fun commandsAreRejectedAcrossAllNonReadyEngineLifecycleStates() {
        val fake = FakePlaybackBackend()

        // Uninitialized
        val uninitEngine = NatsuyumeEngine(testConfig(), emptyList())
        val uninitCoord = PlaybackCoordinator(uninitEngine.stateStore, fake)
        assertAllCommandsRejectedInvalidState(uninitCoord, "Uninitialized")
        assertEquals(0L, uninitEngine.stateStore.currentGeneration())

        // Initializing
        lateinit var initCoord: PlaybackCoordinator
        val initObserved = mutableListOf<EngineResult<Unit>>()
        val initEngine = NatsuyumeEngine(
            testConfig(),
            listOf(
                object : EngineResource {
                    override val name: String = "Probe"
                    override fun initialize(): EngineResult<Unit> {
                        initObserved.add(initCoord.load(track1))
                        initObserved.add(initCoord.play())
                        initObserved.add(initCoord.pause())
                        initObserved.add(initCoord.stop())
                        initObserved.add(initCoord.seek(PlaybackPosition(1_000L)))
                        return EngineResult.Success(Unit)
                    }

                    override fun release(): EngineResult<Unit> = EngineResult.Success(Unit)
                },
            ),
        )
        initCoord = PlaybackCoordinator(initEngine.stateStore, fake)
        assertEquals(EngineResult.Success(Unit), initEngine.initialize())
        for (res in initObserved) {
            val err = assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(res).error)
            assertEquals("Initializing", err.currentState)
        }
        assertEquals(0L, initEngine.stateStore.currentGeneration())

        // Failed
        val failedEngine = NatsuyumeEngine(
            testConfig(),
            listOf(
                object : EngineResource {
                    override val name: String = "FailInit"
                    override fun initialize(): EngineResult<Unit> =
                        EngineResult.Failure(EngineError.Initialization("boom"))

                    override fun release(): EngineResult<Unit> = EngineResult.Success(Unit)
                },
            ),
        )
        val failedCoord = PlaybackCoordinator(failedEngine.stateStore, fake)
        assertIs<EngineResult.Failure>(failedEngine.initialize())
        assertAllCommandsRejectedInvalidState(failedCoord, "Failed")
        assertEquals(0L, failedEngine.stateStore.currentGeneration())

        // ShuttingDown
        lateinit var shuttingDownCoord: PlaybackCoordinator
        val shuttingDownObserved = mutableListOf<EngineResult<Unit>>()
        val shuttingDownEngine = NatsuyumeEngine(
            testConfig(),
            listOf(
                object : EngineResource {
                    override val name: String = "ShutdownProbe"
                    override fun initialize(): EngineResult<Unit> = EngineResult.Success(Unit)
                    override fun release(): EngineResult<Unit> {
                        shuttingDownObserved.add(shuttingDownCoord.load(track1))
                        shuttingDownObserved.add(shuttingDownCoord.play())
                        shuttingDownObserved.add(shuttingDownCoord.pause())
                        shuttingDownObserved.add(shuttingDownCoord.stop())
                        shuttingDownObserved.add(shuttingDownCoord.seek(PlaybackPosition(1_000L)))
                        return EngineResult.Success(Unit)
                    }
                },
            ),
        )
        shuttingDownCoord = PlaybackCoordinator(shuttingDownEngine.stateStore, fake)
        assertEquals(EngineResult.Success(Unit), shuttingDownEngine.initialize())
        assertEquals(EngineResult.Success(Unit), shuttingDownEngine.shutdown())
        for (res in shuttingDownObserved) {
            val err = assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(res).error)
            assertEquals("ShuttingDown", err.currentState)
        }

        // Shutdown
        assertAllCommandsRejectedInvalidState(shuttingDownCoord, "Shutdown")
        assertTrue(fake.recordedCommands().isEmpty())
    }

    @Test
    fun commandSubmissionNeverFabricatesPlaybackStateTransitions() {
        val engine = readyEngine()
        val fake = FakePlaybackBackend()
        val coordinator = PlaybackCoordinator(engine.stateStore, fake)

        // load -> remains Loading
        assertEquals(EngineResult.Success(Unit), coordinator.load(track1))
        val g1 = engine.stateStore.currentGeneration()
        assertEquals(1L, g1)
        assertEquals(PlaybackState.Loading(track1), engine.playbackSnapshot.value.playbackState)

        // Simulated confirmed Ready observation
        assertEquals(
            StateUpdateResult.Applied,
            engine.stateStore.transitionTo(g1, PlaybackState.Ready(track1, PlaybackPosition.ZERO)),
        )

        // play -> remains Ready
        assertEquals(EngineResult.Success(Unit), coordinator.play())
        assertEquals(
            PlaybackState.Ready(track1, PlaybackPosition.ZERO),
            engine.playbackSnapshot.value.playbackState,
        )

        // seek in Ready -> remains at ZERO
        assertEquals(EngineResult.Success(Unit), coordinator.seek(PlaybackPosition(5_000L)))
        assertEquals(
            PlaybackState.Ready(track1, PlaybackPosition.ZERO),
            engine.playbackSnapshot.value.playbackState,
        )

        // Simulated confirmed Playing observation
        assertEquals(
            StateUpdateResult.Applied,
            engine.stateStore.transitionTo(g1, PlaybackState.Playing(track1, PlaybackPosition(5_000L))),
        )

        // pause -> remains Playing
        assertEquals(EngineResult.Success(Unit), coordinator.pause())
        assertEquals(
            PlaybackState.Playing(track1, PlaybackPosition(5_000L)),
            engine.playbackSnapshot.value.playbackState,
        )

        // stop -> remains Playing
        assertEquals(EngineResult.Success(Unit), coordinator.stop())
        assertEquals(
            PlaybackState.Playing(track1, PlaybackPosition(5_000L)),
            engine.playbackSnapshot.value.playbackState,
        )

        assertEquals(
            listOf(
                FakePlaybackBackend.RecordedCommand(1L, PlaybackCommand.Load(1L, track1, autoPlay = true)),
                FakePlaybackBackend.RecordedCommand(2L, PlaybackCommand.Play(1L)),
                FakePlaybackBackend.RecordedCommand(3L, PlaybackCommand.Seek(1L, PlaybackPosition(5_000L), exact = true)),
                FakePlaybackBackend.RecordedCommand(4L, PlaybackCommand.Pause(1L)),
                FakePlaybackBackend.RecordedCommand(5L, PlaybackCommand.Stop(1L)),
            ),
            fake.recordedCommands(),
        )
    }

    @Test
    fun pauseIsRejectedInReadyAndInvalidStatesDoNotSubmitOrBurnRequestIds() {
        val engine = readyEngine()
        val fake = FakePlaybackBackend()
        val coordinator = PlaybackCoordinator(engine.stateStore, fake)

        // Idle: play, pause, seek rejected; stop is idempotent no-op
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(coordinator.play()).error)
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(coordinator.pause()).error)
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(coordinator.seek(PlaybackPosition.ZERO)).error)
        assertEquals(EngineResult.Success(Unit), coordinator.stop())
        assertTrue(fake.recordedCommands().isEmpty())

        // Loading: play, pause, seek rejected; stop submits
        assertEquals(EngineResult.Success(Unit), coordinator.load(track1))
        val g1 = engine.stateStore.currentGeneration()
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(coordinator.play()).error)
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(coordinator.pause()).error)
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(coordinator.seek(PlaybackPosition.ZERO)).error)

        // Ready: pause must return InvalidState without submitting
        assertEquals(
            StateUpdateResult.Applied,
            engine.stateStore.transitionTo(g1, PlaybackState.Ready(track1, PlaybackPosition.ZERO)),
        )
        val readyPauseError = assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(coordinator.pause()).error)
        assertEquals("Ready", readyPauseError.currentState)
        assertEquals("pause", readyPauseError.operation)

        // Ended: play & stop allowed; pause & seek rejected
        assertEquals(
            StateUpdateResult.Applied,
            engine.stateStore.transitionTo(g1, PlaybackState.Playing(track1, PlaybackPosition.ZERO)),
        )
        assertEquals(
            StateUpdateResult.Applied,
            engine.stateStore.transitionTo(g1, PlaybackState.Ended(track1)),
        )
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(coordinator.pause()).error)
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(coordinator.seek(PlaybackPosition.ZERO)).error)
        assertEquals(EngineResult.Success(Unit), coordinator.play())

        // Failed: play, pause, seek rejected; stop allowed
        assertEquals(
            StateUpdateResult.Applied,
            engine.stateStore.transitionTo(g1, PlaybackState.Failed(track1, backendError)),
        )
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(coordinator.play()).error)
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(coordinator.pause()).error)
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(coordinator.seek(PlaybackPosition.ZERO)).error)
        assertEquals(EngineResult.Success(Unit), coordinator.stop())

        // Only load (1), ended play (2), and failed stop (3) reached backend
        assertEquals(listOf(1L, 2L, 3L), fake.recordedCommands().map { it.requestId })
    }

    @Test
    fun repeatedSameTrackLoadAllocatesNewGenerationAndStaleEventIsIgnored() {
        val engine = readyEngine()
        val fake = FakePlaybackBackend()
        val staleResults = mutableListOf<StateUpdateResult>()
        val coordinator = PlaybackCoordinator(engine.stateStore, fake)

        assertEquals(EngineResult.Success(Unit), coordinator.load(track1))
        val g1 = engine.stateStore.currentGeneration()
        assertEquals(1L, g1)

        // Simulate a delayed observation bound to g1 arriving after reload
        fake.queueDelayed(BackendEvent.FileLoaded)
        fake.setEventListener { event ->
            if (event === BackendEvent.FileLoaded) {
                staleResults.add(
                    engine.stateStore.transitionTo(g1, PlaybackState.Playing(track1, PlaybackPosition.ZERO)),
                )
            }
        }

        // Reload exact same TrackRef
        assertEquals(EngineResult.Success(Unit), coordinator.load(track1))
        val g2 = engine.stateStore.currentGeneration()
        assertEquals(2L, g2)

        assertEquals(1, fake.flushDelayed())
        val ignored = assertIs<StateUpdateResult.IgnoredStale>(staleResults.single())
        assertEquals(g1, ignored.expectedGeneration)
        assertEquals(g2, ignored.activeGeneration)
        assertEquals(PlaybackState.Loading(track1), engine.playbackSnapshot.value.playbackState)
        assertEquals(
            listOf(
                FakePlaybackBackend.RecordedCommand(1L, PlaybackCommand.Load(1L, track1, autoPlay = true)),
                FakePlaybackBackend.RecordedCommand(2L, PlaybackCommand.Load(2L, track1, autoPlay = true)),
            ),
            fake.recordedCommands(),
        )
    }

    @Test
    fun loadSubmissionFailureTransitionsGenerationToFailedAndAllowsRecovery() {
        var shouldFail = true
        val engine = readyEngine()
        val fake = FakePlaybackBackend { _, cmd ->
            if (shouldFail && cmd is PlaybackCommand.Load) {
                EngineResult.Failure(backendError)
            } else {
                EngineResult.Success(Unit)
            }
        }
        val coordinator = PlaybackCoordinator(engine.stateStore, fake)

        val failure = assertIs<EngineResult.Failure>(coordinator.load(track1))
        assertSame(backendError, failure.error)
        assertEquals(
            PlaybackSnapshot(EngineLifecycleState.Ready, PlaybackState.Failed(track1, backendError)),
            engine.playbackSnapshot.value,
        )
        assertEquals(1L, engine.stateStore.currentGeneration())

        // Recovery with next load
        shouldFail = false
        assertEquals(EngineResult.Success(Unit), coordinator.load(track2))
        assertEquals(2L, engine.stateStore.currentGeneration())
        assertEquals(
            PlaybackSnapshot(EngineLifecycleState.Ready, PlaybackState.Loading(track2)),
            engine.playbackSnapshot.value,
        )
    }

    @Test
    fun nonLoadSubmissionFailurePropagatesWithoutMutatingPlaybackState() {
        val playError = EngineError.Backend(code = -12, operation = "pause", message = "pause property error")
        val engine = readyEngine()
        val fake = FakePlaybackBackend { _, cmd ->
            if (cmd is PlaybackCommand.Play || cmd is PlaybackCommand.Pause || cmd is PlaybackCommand.Seek || cmd is PlaybackCommand.Stop) {
                EngineResult.Failure(playError)
            } else {
                EngineResult.Success(Unit)
            }
        }
        val coordinator = PlaybackCoordinator(engine.stateStore, fake)

        assertEquals(EngineResult.Success(Unit), coordinator.load(track1))
        val g1 = engine.stateStore.currentGeneration()
        val playing = PlaybackState.Playing(track1, PlaybackPosition(3_000L))
        assertEquals(StateUpdateResult.Applied, engine.stateStore.transitionTo(g1, playing))

        assertSame(playError, assertIs<EngineResult.Failure>(coordinator.play()).error)
        assertSame(playError, assertIs<EngineResult.Failure>(coordinator.pause()).error)
        assertSame(playError, assertIs<EngineResult.Failure>(coordinator.seek(PlaybackPosition(9_000L))).error)
        assertSame(playError, assertIs<EngineResult.Failure>(coordinator.stop()).error)
        assertEquals(playing, engine.playbackSnapshot.value.playbackState)
    }

    @Test
    fun loadSubmissionExceptionRollsBackToIdleWithoutFabricatingEngineError() {
        val boom = IllegalStateException("unexpected backend failure")
        val engine = readyEngine()
        val fake = FakePlaybackBackend { _, _ -> throw boom }
        val coordinator = PlaybackCoordinator(engine.stateStore, fake)

        val thrown = assertFailsWith<IllegalStateException> {
            coordinator.load(track1)
        }
        assertSame(boom, thrown)
        assertEquals(PlaybackState.Idle, engine.playbackSnapshot.value.playbackState)
        assertEquals(2L, engine.stateStore.currentGeneration())
    }

    @Test
    fun loadSubmissionFailureAfterShutdownDoesNotResurrectFailedState() {
        val engine = readyEngine()
        val fake = FakePlaybackBackend { _, _ ->
            engine.shutdown()
            EngineResult.Failure(backendError)
        }
        val coordinator = PlaybackCoordinator(engine.stateStore, fake)

        val failure = assertIs<EngineResult.Failure>(coordinator.load(track1))
        assertSame(backendError, failure.error)
        assertEquals(
            PlaybackSnapshot(EngineLifecycleState.Shutdown, PlaybackState.Idle),
            engine.playbackSnapshot.value,
        )
    }

    @Test
    fun requestIdOverflowPreventsLoadingStateMutation() {
        val engine = readyEngine()
        val fake = FakePlaybackBackend()
        val coordinator = PlaybackCoordinator(
            stateStore = engine.stateStore,
            backend = fake,
            initialLastRequestId = Long.MAX_VALUE,
        )

        assertFailsWith<IllegalStateException> {
            coordinator.load(track1)
        }
        assertEquals(0L, engine.stateStore.currentGeneration())
        assertEquals(PlaybackState.Idle, engine.playbackSnapshot.value.playbackState)
        assertTrue(fake.recordedCommands().isEmpty())
    }

    @Test
    fun reentrantCallsFromBackendCallbackAreRejectedWithoutDeadlock() {
        val engine = readyEngine()
        lateinit var coordinator: PlaybackCoordinator
        val reentrant = mutableListOf<EngineResult<Unit>>()
        val fake = FakePlaybackBackend { _, _ ->
            reentrant.add(coordinator.load(track2))
            reentrant.add(coordinator.play())
            reentrant.add(coordinator.pause())
            reentrant.add(coordinator.stop())
            reentrant.add(coordinator.seek(PlaybackPosition(100L)))
            reentrant.add(coordinator.close())
            EngineResult.Success(Unit)
        }
        coordinator = PlaybackCoordinator(engine.stateStore, fake)

        assertEquals(EngineResult.Success(Unit), coordinator.load(track1))
        assertEquals(6, reentrant.size)
        for (res in reentrant) {
            val err = assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(res).error)
            assertEquals("InCommand", err.currentState)
        }

        // Coordinator is now closed by the reentrant close() call
        val afterClose = assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(coordinator.load(track2)).error)
        assertEquals("Closed", afterClose.currentState)
        assertEquals(1, fake.recordedCommands().size)
    }

    @Test
    fun reentrantUnconfinedCollectorClosingDuringBeginLoadingRollsBackWithoutSubmitting() = runTest {
        val engine = readyEngine()
        val fake = FakePlaybackBackend()
        val coordinator = PlaybackCoordinator(engine.stateStore, fake)
        var closeResult: EngineResult<Unit>? = null
        var playResult: EngineResult<Unit>? = null

        val collector = launch(Dispatchers.Unconfined) {
            engine.playbackSnapshot.collect { snapshot ->
                if (snapshot.playbackState == PlaybackState.Loading(track1)) {
                    playResult = coordinator.play()
                    closeResult = coordinator.close()
                }
            }
        }

        val loadRes = assertIs<EngineResult.Failure>(coordinator.load(track1))
        val loadErr = assertIs<EngineError.InvalidState>(loadRes.error)
        assertEquals("Closed", loadErr.currentState)
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(playResult).error)
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(closeResult).error)

        // Rolled back to Idle cleanly and never sent to backend
        assertEquals(PlaybackState.Idle, engine.playbackSnapshot.value.playbackState)
        assertTrue(fake.recordedCommands().isEmpty())

        // Repeated close is idempotent
        assertEquals(EngineResult.Success(Unit), coordinator.close())

        collector.cancel()
        collector.join()
    }

    private fun assertAllCommandsRejectedInvalidState(
        coordinator: PlaybackCoordinator,
        expectedState: String,
    ) {
        val results = listOf(
            "load" to coordinator.load(track1),
            "play" to coordinator.play(),
            "pause" to coordinator.pause(),
            "stop" to coordinator.stop(),
            "seek" to coordinator.seek(PlaybackPosition(1_000L)),
        )
        for ((op, res) in results) {
            val err = assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(res).error)
            assertEquals(expectedState, err.currentState, "Wrong state label for $op")
            assertEquals(op, err.operation)
        }
    }
}
