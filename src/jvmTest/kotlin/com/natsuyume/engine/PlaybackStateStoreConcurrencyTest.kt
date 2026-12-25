package com.natsuyume.engine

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
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PlaybackStateStoreConcurrencyTest {
    private object SilentLogger : EngineLogger {
        override fun log(level: LogLevel, tag: String, message: String, throwable: Throwable?) = Unit
    }

    private fun testConfig() = EngineConfig(logger = SilentLogger, minimumLogLevel = LogLevel.DEBUG)

    private class ControlledResource(
        override val name: String,
        private val onRelease: () -> EngineResult<Unit> = { EngineResult.Success(Unit) },
    ) : EngineResource {
        override fun initialize(): EngineResult<Unit> = EngineResult.Success(Unit)
        override fun release(): EngineResult<Unit> = onRelease()
    }

    @Test
    fun monotonicPositionUpdatesNeverRegressUnderConcurrentReaders() {
        val engine = NatsuyumeEngine(testConfig(), emptyList())
        assertEquals(EngineResult.Success(Unit), engine.initialize())

        val track = TrackRef(TrackId("t-seq"), MediaLocation("/music/t-seq.flac"))
        val gen = assertIs<EngineResult.Success<Long>>(engine.stateStore.beginLoading(track)).value
        assertEquals(
            StateUpdateResult.Applied,
            engine.stateStore.transitionTo(gen, PlaybackState.Playing(track, PlaybackPosition.ZERO)),
        )

        val iterations = 2_000L
        val done = AtomicBoolean(false)
        val startGate = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()

        val readers = (0 until 4).map {
            Thread {
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    var lastSeen = -1L
                    while (!done.get()) {
                        val snapshot = engine.playbackSnapshot.value
                        val playing = snapshot.playbackState as? PlaybackState.Playing
                            ?: error("Expected Playing snapshot, got $snapshot")
                        val current = playing.position.millis
                        check(current >= lastSeen) {
                            "Snapshot regressed from $lastSeen to $current"
                        }
                        lastSeen = current
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
        }

        val writer = Thread {
            try {
                startGate.await(5, TimeUnit.SECONDS)
                for (pos in 1L..iterations) {
                    val res = engine.stateStore.updatePosition(gen, PlaybackPosition(pos))
                    check(res == StateUpdateResult.Applied) { "Expected Applied at $pos, got $res" }
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            } finally {
                done.set(true)
            }
        }

        readers.forEach { it.start() }
        writer.start()
        startGate.countDown()

        writer.join(10_000)
        readers.forEach { it.join(10_000) }

        assertEquals(null, failure.get())
        assertEquals(
            PlaybackSnapshot(
                EngineLifecycleState.Ready,
                PlaybackState.Playing(track, PlaybackPosition(iterations)),
            ),
            engine.playbackSnapshot.value,
        )
    }

    @Test
    fun concurrentPlaybackMutationsAndShutdownMaintainCoherentSnapshotsAndTerminalVisibility() {
        val releaseEntered = CountDownLatch(1)
        val allowReleaseFinish = CountDownLatch(1)
        val shutdownWaitersReady = CountDownLatch(2)

        val engine = NatsuyumeEngine(
            testConfig(),
            listOf(
                ControlledResource("R1") {
                    releaseEntered.countDown()
                    check(allowReleaseFinish.await(5, TimeUnit.SECONDS))
                    EngineResult.Success(Unit)
                },
            ),
        )
        engine.onShutdownWaiting = { shutdownWaitersReady.countDown() }
        assertEquals(EngineResult.Success(Unit), engine.initialize())

        val tracks = (0 until 4).map { i ->
            TrackRef(TrackId("t-$i"), MediaLocation("/music/t-$i.flac"))
        }

        val stopFlag = AtomicBoolean(false)
        val startGate = CountDownLatch(1)
        val firstActive = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val shutdownObservedSnapshots = Collections.synchronizedList(mutableListOf<PlaybackSnapshot>())

        val mutators = tracks.mapIndexed { idx, track ->
            Thread {
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    for (step in 1..400) {
                        val loaded = engine.stateStore.beginLoading(track)
                        if (loaded is EngineResult.Failure) {
                            break
                        }
                        val gen = (loaded as EngineResult.Success<Long>).value
                        val played = engine.stateStore.transitionTo(
                            gen,
                            PlaybackState.Playing(track, PlaybackPosition.ZERO),
                        )
                        if (played == StateUpdateResult.Applied) {
                            firstActive.countDown()
                        }
                        engine.stateStore.updatePosition(gen, PlaybackPosition(step.toLong() + idx * 1_000L))
                        if (step % 3 == 0) {
                            engine.stateStore.transitionTo(gen, PlaybackState.Paused(track, PlaybackPosition(step.toLong())))
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
        }

        val readers = (0 until 2).map {
            Thread {
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    var sawShutdown = false
                    while (!stopFlag.get()) {
                        val snapshot = engine.playbackSnapshot.value
                        if (snapshot.lifecycleState !== EngineLifecycleState.Ready) {
                            check(snapshot.playbackState === PlaybackState.Idle) {
                                "Non-Ready lifecycle must have Idle playbackState, got $snapshot"
                            }
                        }
                        if (snapshot.lifecycleState === EngineLifecycleState.Shutdown) {
                            sawShutdown = true
                        } else if (sawShutdown) {
                            error("Snapshot regressed after Shutdown: $snapshot")
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
        }

        val shutdownGate = CountDownLatch(1)
        val shutdownThreads = (0 until 3).map {
            Thread {
                try {
                    shutdownGate.await(5, TimeUnit.SECONDS)
                    val res = engine.shutdown()
                    check(res == EngineResult.Success(Unit)) { "Shutdown failed: $res" }
                    shutdownObservedSnapshots.add(engine.playbackSnapshot.value)
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
        }

        try {
            readers.forEach { it.start() }
            mutators.forEach { it.start() }
            shutdownThreads.forEach { it.start() }
            startGate.countDown()

            assertTrue(firstActive.await(5, TimeUnit.SECONDS))
            shutdownGate.countDown()
            assertTrue(releaseEntered.await(5, TimeUnit.SECONDS))
            assertTrue(shutdownWaitersReady.await(5, TimeUnit.SECONDS))

            // While ShuttingDown, snapshot must already be coherent (ShuttingDown, Idle)
            assertEquals(
                PlaybackSnapshot(EngineLifecycleState.ShuttingDown, PlaybackState.Idle),
                engine.playbackSnapshot.value,
            )

            allowReleaseFinish.countDown()
        } finally {
            shutdownGate.countDown()
            allowReleaseFinish.countDown()
            shutdownThreads.forEach { it.join(10_000) }
            mutators.forEach { it.join(10_000) }
            stopFlag.set(true)
            readers.forEach { it.join(10_000) }
        }

        assertEquals(null, failure.get())
        val terminal = PlaybackSnapshot(EngineLifecycleState.Shutdown, PlaybackState.Idle)
        assertEquals(List(3) { terminal }, shutdownObservedSnapshots.toList())
        assertEquals(terminal, engine.playbackSnapshot.value)
    }

    @Test
    fun initializeAbortedByShutdownPublishesShuttingDownAndShutdownWithoutIncrementingGeneration() {
        val initEntered = CountDownLatch(1)
        val allowInitProceed = CountDownLatch(1)
        val shutdownWaiting = CountDownLatch(1)
        val shutdownResult = AtomicReference<EngineResult<Unit>>()
        val shutdownSnapshot = AtomicReference<PlaybackSnapshot>()
        val initResult = AtomicReference<EngineResult<Unit>>()

        val engine = NatsuyumeEngine(
            testConfig(),
            listOf(
                object : EngineResource {
                    override val name: String = "SlowInit"
                    override fun initialize(): EngineResult<Unit> {
                        initEntered.countDown()
                        check(allowInitProceed.await(5, TimeUnit.SECONDS))
                        return EngineResult.Success(Unit)
                    }

                    override fun release(): EngineResult<Unit> = EngineResult.Success(Unit)
                },
            ),
        )
        engine.onShutdownWaiting = { shutdownWaiting.countDown() }

        val initThread = Thread { initResult.set(engine.initialize()) }
        val shutdownThread = Thread {
            shutdownResult.set(engine.shutdown())
            shutdownSnapshot.set(engine.playbackSnapshot.value)
        }

        try {
            initThread.start()
            assertTrue(initEntered.await(5, TimeUnit.SECONDS))
            assertEquals(
                PlaybackSnapshot(EngineLifecycleState.Initializing, PlaybackState.Idle),
                engine.playbackSnapshot.value,
            )

            shutdownThread.start()
            assertTrue(shutdownWaiting.await(5, TimeUnit.SECONDS))
            allowInitProceed.countDown()
        } finally {
            allowInitProceed.countDown()
            initThread.join(10_000)
            shutdownThread.join(10_000)
        }

        assertEquals(EngineResult.Success(Unit), shutdownResult.get())
        assertEquals(0L, engine.stateStore.currentGeneration())
        assertEquals(
            PlaybackSnapshot(EngineLifecycleState.Shutdown, PlaybackState.Idle),
            shutdownSnapshot.get(),
        )
        assertEquals(
            PlaybackSnapshot(EngineLifecycleState.Shutdown, PlaybackState.Idle),
            engine.playbackSnapshot.value,
        )
    }
}
