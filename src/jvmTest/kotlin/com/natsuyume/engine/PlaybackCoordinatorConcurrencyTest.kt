package com.natsuyume.engine

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.internal.EngineResource
import com.natsuyume.engine.internal.FakePlaybackBackend
import com.natsuyume.engine.internal.PlaybackCommand
import com.natsuyume.engine.internal.PlaybackCoordinator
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PlaybackCoordinatorConcurrencyTest {
    private object SilentLogger : EngineLogger {
        override fun log(level: LogLevel, tag: String, message: String, throwable: Throwable?) = Unit
    }

    private fun testConfig() = EngineConfig(logger = SilentLogger, minimumLogLevel = LogLevel.DEBUG)

    @Test
    fun concurrentLoadsAreStrictlySerializedAndPreserveGenerationOrder() {
        val engine = NatsuyumeEngine(testConfig(), emptyList())
        assertEquals(EngineResult.Success(Unit), engine.initialize())

        val inSubmit = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val fake = FakePlaybackBackend { _, _ ->
            val current = inSubmit.incrementAndGet()
            try {
                maxConcurrent.accumulateAndGet(current, ::maxOf)
                // Brief deterministic yield to maximize interleaving pressure without arbitrary sleeps
                Thread.yield()
                EngineResult.Success(Unit)
            } finally {
                inSubmit.decrementAndGet()
            }
        }
        val coordinator = PlaybackCoordinator(engine.stateStore, fake)

        val loadCount = 40
        val startGate = CountDownLatch(1)
        val done = CountDownLatch(loadCount)
        val failure = AtomicReference<Throwable?>()
        val tracks = (1..loadCount).map { i ->
            TrackRef(TrackId("track-$i"), MediaLocation("/music/track-$i.flac"))
        }

        val threads = tracks.map { track ->
            Thread {
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    val res = coordinator.load(track)
                    check(res == EngineResult.Success(Unit)) { "Unexpected load failure: $res" }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
        }

        try {
            threads.forEach { it.start() }
            startGate.countDown()
            assertTrue(done.await(10, TimeUnit.SECONDS))
        } finally {
            startGate.countDown()
            threads.forEach { it.join(5_000) }
        }

        assertEquals(null, failure.get())
        assertTrue(threads.none { it.isAlive })
        assertEquals(1, maxConcurrent.get(), "Concurrent backend.submit() overlap detected")

        val recorded = fake.recordedCommands()
        assertEquals(loadCount, recorded.size)
        val expectedIds = (1L..loadCount.toLong()).toList()
        assertEquals(expectedIds, recorded.map { it.requestId })
        assertEquals(expectedIds, recorded.map { it.command.generation })

        val lastLoad = assertIs<PlaybackCommand.Load>(recorded.last().command)
        assertEquals(PlaybackState.Loading(lastLoad.track), engine.playbackSnapshot.value.playbackState)
        assertEquals(loadCount.toLong(), engine.stateStore.currentGeneration())
    }

    @Test
    fun concurrentMixedCommandsRemainSerializedWithoutOverlap() {
        val engine = NatsuyumeEngine(testConfig(), emptyList())
        assertEquals(EngineResult.Success(Unit), engine.initialize())

        val inSubmit = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val fake = FakePlaybackBackend { _, _ ->
            val current = inSubmit.incrementAndGet()
            try {
                maxConcurrent.accumulateAndGet(current, ::maxOf)
                Thread.yield()
                EngineResult.Success(Unit)
            } finally {
                inSubmit.decrementAndGet()
            }
        }
        val coordinator = PlaybackCoordinator(engine.stateStore, fake)

        val baseTrack = TrackRef(TrackId("mixed-base"), MediaLocation("/music/base.flac"))
        assertEquals(EngineResult.Success(Unit), coordinator.load(baseTrack))
        val initialGen = engine.stateStore.currentGeneration()
        assertEquals(
            StateUpdateResult.Applied,
            engine.stateStore.transitionTo(initialGen, PlaybackState.Playing(baseTrack, PlaybackPosition.ZERO)),
        )

        val startGate = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val threads = listOf(
            Thread {
                runCatching {
                    startGate.await(5, TimeUnit.SECONDS)
                    repeat(25) { i ->
                        coordinator.load(TrackRef(TrackId("load-$i"), MediaLocation("/music/load-$i.flac")))
                    }
                }.onFailure { failure.compareAndSet(null, it) }
            },
            Thread {
                runCatching {
                    startGate.await(5, TimeUnit.SECONDS)
                    repeat(25) { coordinator.play() }
                }.onFailure { failure.compareAndSet(null, it) }
            },
            Thread {
                runCatching {
                    startGate.await(5, TimeUnit.SECONDS)
                    repeat(25) { coordinator.pause() }
                }.onFailure { failure.compareAndSet(null, it) }
            },
            Thread {
                runCatching {
                    startGate.await(5, TimeUnit.SECONDS)
                    repeat(25) { coordinator.stop() }
                }.onFailure { failure.compareAndSet(null, it) }
            },
            Thread {
                runCatching {
                    startGate.await(5, TimeUnit.SECONDS)
                    repeat(25) { i -> coordinator.seek(PlaybackPosition(i * 100L)) }
                }.onFailure { failure.compareAndSet(null, it) }
            },
        )

        try {
            threads.forEach { it.start() }
            startGate.countDown()
        } finally {
            startGate.countDown()
            threads.forEach { it.join(10_000) }
        }

        assertEquals(null, failure.get())
        assertTrue(threads.none { it.isAlive })
        assertEquals(1, maxConcurrent.get())
        val requestIds = fake.recordedCommands().map { it.requestId }
        assertEquals((1L..requestIds.size.toLong()).toList(), requestIds)
    }

    @Test
    fun shutdownAdvancesToShuttingDownWhileSubmitBlockedAndWaitsForCloseBeforeFinishing() {
        val submitEntered = CountDownLatch(1)
        val allowSubmitFinish = CountDownLatch(1)
        val closeReturned = CountDownLatch(1)
        val shutdownReturned = CountDownLatch(1)

        lateinit var coordinator: PlaybackCoordinator
        val releaseOrder = Collections.synchronizedList(mutableListOf<String>())
        val engine = NatsuyumeEngine(
            testConfig(),
            listOf(
                object : EngineResource {
                    override val name: String = "Backend"
                    override fun initialize(): EngineResult<Unit> = EngineResult.Success(Unit)
                    override fun release(): EngineResult<Unit> {
                        releaseOrder.add("backend-release")
                        return EngineResult.Success(Unit)
                    }
                },
                object : EngineResource {
                    override val name: String = "Coordinator"
                    override fun initialize(): EngineResult<Unit> = EngineResult.Success(Unit)
                    override fun release(): EngineResult<Unit> {
                        releaseOrder.add("coord-close-start")
                        val res = coordinator.close()
                        releaseOrder.add("coord-close-done")
                        closeReturned.countDown()
                        return res
                    }
                },
            ),
        )

        val fake = FakePlaybackBackend { _, _ ->
            submitEntered.countDown()
            check(allowSubmitFinish.await(5, TimeUnit.SECONDS))
            releaseOrder.add("submit-done")
            EngineResult.Success(Unit)
        }
        coordinator = PlaybackCoordinator(engine.stateStore, fake)
        assertEquals(EngineResult.Success(Unit), engine.initialize())

        val track1 = TrackRef(TrackId("t1"), MediaLocation("/music/t1.flac"))
        val track2 = TrackRef(TrackId("t2"), MediaLocation("/music/t2.flac"))

        val load1Result = AtomicReference<EngineResult<Unit>>()
        val load2Result = AtomicReference<EngineResult<Unit>>()
        val shutdownResult = AtomicReference<EngineResult<Unit>>()
        val failure = AtomicReference<Throwable?>()

        val load1Thread = Thread {
            try {
                load1Result.set(coordinator.load(track1))
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }
        val load2Thread = Thread {
            try {
                load2Result.set(coordinator.load(track2))
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }
        val shutdownThread = Thread {
            try {
                shutdownResult.set(engine.shutdown())
                shutdownReturned.countDown()
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }

        try {
            load1Thread.start()
            assertTrue(submitEntered.await(5, TimeUnit.SECONDS))

            // Start shutdown while load1 is blocked inside backend.submit().
            // Engine monitor must NOT be held by backend.submit(), so lifecycle advances immediately.
            shutdownThread.start()
            val sawShuttingDown = awaitCondition(timeoutMs = 5_000) {
                engine.lifecycleState === EngineLifecycleState.ShuttingDown
            }
            assertTrue(sawShuttingDown, "Expected ShuttingDown while backend.submit() was blocked")
            assertEquals(
                PlaybackSnapshot(EngineLifecycleState.ShuttingDown, PlaybackState.Idle),
                engine.playbackSnapshot.value,
            )
            assertFalse(closeReturned.await(100, TimeUnit.MILLISECONDS))
            assertFalse(shutdownReturned.await(50, TimeUnit.MILLISECONDS))

            // A command arriving while shutdown is waiting must not submit to backend.
            load2Thread.start()
            load2Thread.join(5_000)
            assertFalse(load2Thread.isAlive)
            val load2Err = assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(load2Result.get()).error)
            assertEquals("ShuttingDown", load2Err.currentState)

            allowSubmitFinish.countDown()
            assertTrue(shutdownReturned.await(5, TimeUnit.SECONDS))
        } finally {
            allowSubmitFinish.countDown()
            load1Thread.join(5_000)
            load2Thread.join(5_000)
            shutdownThread.join(5_000)
        }

        assertEquals(null, failure.get())
        assertEquals(EngineResult.Success(Unit), load1Result.get())
        assertEquals(EngineResult.Success(Unit), shutdownResult.get())
        assertEquals(
            PlaybackSnapshot(EngineLifecycleState.Shutdown, PlaybackState.Idle),
            engine.playbackSnapshot.value,
        )
        assertEquals(listOf(track1), fake.recordedCommands().map { (it.command as PlaybackCommand.Load).track })
        assertTrue(releaseOrder.indexOf("submit-done") < releaseOrder.indexOf("coord-close-done"))
        assertTrue(releaseOrder.indexOf("coord-close-done") < releaseOrder.indexOf("backend-release"))
    }

    @Test
    fun interruptedCommandWaiterCompletesRejectionAfterCloseAndRestoresInterruptStatus() {
        val engine = NatsuyumeEngine(testConfig(), emptyList())
        assertEquals(EngineResult.Success(Unit), engine.initialize())

        val submitEntered = CountDownLatch(1)
        val allowSubmitFinish = CountDownLatch(1)
        val waiterStarted = CountDownLatch(1)
        val fake = FakePlaybackBackend { _, _ ->
            submitEntered.countDown()
            check(allowSubmitFinish.await(5, TimeUnit.SECONDS))
            EngineResult.Success(Unit)
        }
        val coordinator = PlaybackCoordinator(engine.stateStore, fake)

        val track1 = TrackRef(TrackId("t1"), MediaLocation("/music/t1.flac"))
        val track2 = TrackRef(TrackId("t2"), MediaLocation("/music/t2.flac"))
        val waiterResult = AtomicReference<EngineResult<Unit>>()
        val waiterInterrupted = AtomicReference<Boolean>()
        val failure = AtomicReference<Throwable?>()

        val owner = Thread {
            runCatching { coordinator.load(track1) }.onFailure { failure.compareAndSet(null, it) }
        }
        val waiter = Thread {
            runCatching {
                waiterStarted.countDown()
                waiterResult.set(coordinator.load(track2))
                waiterInterrupted.set(Thread.currentThread().isInterrupted)
            }.onFailure { failure.compareAndSet(null, it) }
        }
        val closer = Thread {
            runCatching { coordinator.close() }.onFailure { failure.compareAndSet(null, it) }
        }

        try {
            owner.start()
            assertTrue(submitEntered.await(5, TimeUnit.SECONDS))

            waiter.start()
            assertTrue(waiterStarted.await(5, TimeUnit.SECONDS))
            // Interrupt waiter while parked in acquireCommandSlot() before close() sets closing=true
            assertTrue(awaitCondition(timeoutMs = 5_000) { waiter.state == Thread.State.WAITING })
            waiter.interrupt()
            assertTrue(waiter.isAlive)

            // Wait until closer has entered close(), set closing=true, and parked waiting on owner
            closer.start()
            assertTrue(awaitCondition(timeoutMs = 5_000) { closer.state == Thread.State.WAITING })

            allowSubmitFinish.countDown()
            waiter.join(5_000)
            closer.join(5_000)
            owner.join(5_000)
        } finally {
            allowSubmitFinish.countDown()
            owner.join(5_000)
            waiter.join(5_000)
            closer.join(5_000)
        }

        assertEquals(null, failure.get())
        assertEquals(true, waiterInterrupted.get())
        assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(waiterResult.get()).error)
        assertEquals(1, fake.recordedCommands().size)
    }

    @Test
    fun multipleConcurrentCloseCallsWaitForActiveSubmissionAndAreIdempotent() {
        val engine = NatsuyumeEngine(testConfig(), emptyList())
        assertEquals(EngineResult.Success(Unit), engine.initialize())

        val submitEntered = CountDownLatch(1)
        val allowSubmitFinish = CountDownLatch(1)
        val submitFinished = CountDownLatch(1)
        val fake = FakePlaybackBackend { _, _ ->
            submitEntered.countDown()
            check(allowSubmitFinish.await(5, TimeUnit.SECONDS))
            submitFinished.countDown()
            EngineResult.Success(Unit)
        }
        val coordinator = PlaybackCoordinator(engine.stateStore, fake)
        val track = TrackRef(TrackId("t1"), MediaLocation("/music/t1.flac"))

        val closerCount = 3
        val anyCloseReturned = CountDownLatch(1)
        val allClosesReturned = CountDownLatch(closerCount)
        val closeSawSubmitDone = Collections.synchronizedList(mutableListOf<Boolean>())
        val closeResults = Collections.synchronizedList(mutableListOf<EngineResult<Unit>>())
        val failure = AtomicReference<Throwable?>()

        val owner = Thread {
            runCatching { coordinator.load(track) }.onFailure { failure.compareAndSet(null, it) }
        }
        val closers = (0 until closerCount).map {
            Thread {
                try {
                    val res = coordinator.close()
                    closeSawSubmitDone.add(submitFinished.count == 0L)
                    closeResults.add(res)
                    anyCloseReturned.countDown()
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    allClosesReturned.countDown()
                }
            }
        }

        try {
            owner.start()
            assertTrue(submitEntered.await(5, TimeUnit.SECONDS))
            closers.forEach { it.start() }
            assertFalse(anyCloseReturned.await(100, TimeUnit.MILLISECONDS))

            allowSubmitFinish.countDown()
            assertTrue(allClosesReturned.await(5, TimeUnit.SECONDS))
        } finally {
            allowSubmitFinish.countDown()
            owner.join(5_000)
            closers.forEach { it.join(5_000) }
        }

        assertEquals(null, failure.get())
        assertEquals(List(closerCount) { EngineResult.Success(Unit) }, closeResults.toList())
        assertEquals(List(closerCount) { true }, closeSawSubmitDone.toList())
        assertEquals(EngineResult.Success(Unit), coordinator.close())
    }

    @Test
    fun twoOrdinaryCommandsCannotEnterBackendConcurrentlyAndExecuteInOrder() {
        val engine = NatsuyumeEngine(testConfig(), emptyList())
        assertEquals(EngineResult.Success(Unit), engine.initialize())

        val trackA = TrackRef(TrackId("track-a"), MediaLocation("/music/a.flac"))
        val trackB = TrackRef(TrackId("track-b"), MediaLocation("/music/b.flac"))

        val commandAEntered = CountDownLatch(1)
        val allowCommandAFinish = CountDownLatch(1)
        val commandBEntered = CountDownLatch(1)
        val commandBStarted = CountDownLatch(1)
        val commandADone = CountDownLatch(1)
        val commandBDone = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()

        val fake = FakePlaybackBackend { _, command ->
            when ((command as PlaybackCommand.Load).track.id) {
                trackA.id -> {
                    commandAEntered.countDown()
                    check(allowCommandAFinish.await(5, TimeUnit.SECONDS))
                }
                trackB.id -> {
                    commandBEntered.countDown()
                }
            }
            EngineResult.Success(Unit)
        }
        val coordinator = PlaybackCoordinator(engine.stateStore, fake)

        val threadA = Thread {
            try {
                val res = coordinator.load(trackA)
                check(res == EngineResult.Success(Unit)) { "Command A failed: $res" }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            } finally {
                commandADone.countDown()
            }
        }
        val threadB = Thread {
            try {
                commandBStarted.countDown()
                val res = coordinator.load(trackB)
                check(res == EngineResult.Success(Unit)) { "Command B failed: $res" }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            } finally {
                commandBDone.countDown()
            }
        }

        try {
            threadA.start()
            assertTrue(commandAEntered.await(5, TimeUnit.SECONDS))

            threadB.start()
            assertTrue(commandBStarted.await(5, TimeUnit.SECONDS))
            assertTrue(awaitCondition(timeoutMs = 5_000) { threadB.state == Thread.State.WAITING })
            assertFalse(commandBEntered.await(100, TimeUnit.MILLISECONDS), "Command B entered backend while A was blocked")
            assertEquals(1, fake.recordedCommands().size)

            allowCommandAFinish.countDown()
            assertTrue(commandBEntered.await(5, TimeUnit.SECONDS))
            assertTrue(commandADone.await(5, TimeUnit.SECONDS))
            assertTrue(commandBDone.await(5, TimeUnit.SECONDS))
        } finally {
            allowCommandAFinish.countDown()
            threadA.join(5_000)
            threadB.join(5_000)
        }

        assertEquals(null, failure.get())
        assertFalse(threadA.isAlive)
        assertFalse(threadB.isAlive)
        assertEquals(
            listOf(
                FakePlaybackBackend.RecordedCommand(1L, PlaybackCommand.Load(1L, trackA, autoPlay = true)),
                FakePlaybackBackend.RecordedCommand(2L, PlaybackCommand.Load(2L, trackB, autoPlay = true)),
            ),
            fake.recordedCommands(),
        )
    }

    private fun awaitCondition(timeoutMs: Long, predicate: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (predicate()) return true
            Thread.yield()
        }
        return predicate()
    }
}
