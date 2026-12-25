package com.natsuyume.engine

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.internal.EngineResource
import com.natsuyume.engine.logging.EngineLogger
import com.natsuyume.engine.logging.LogLevel
import com.natsuyume.engine.model.EngineConfig
import com.natsuyume.engine.state.EngineLifecycleState
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class NatsuyumeEngineConcurrencyTest {
    private object SilentLogger : EngineLogger {
        override fun log(level: LogLevel, tag: String, message: String, throwable: Throwable?) = Unit
    }

    private fun testConfig() = EngineConfig(logger = SilentLogger, minimumLogLevel = LogLevel.DEBUG)

    private class ControlledResource(
        override val name: String,
        private val events: MutableList<String>,
        private val onInit: () -> EngineResult<Unit> = { EngineResult.Success(Unit) },
        private val onRelease: () -> EngineResult<Unit> = { EngineResult.Success(Unit) },
    ) : EngineResource {
        val initCount = AtomicInteger(0)
        val releaseCount = AtomicInteger(0)

        override fun initialize(): EngineResult<Unit> {
            initCount.incrementAndGet()
            events.add("init:$name")
            return onInit()
        }

        override fun release(): EngineResult<Unit> {
            releaseCount.incrementAndGet()
            events.add("release:$name")
            return onRelease()
        }
    }

    @Test
    fun shutdownDuringBlockedInitWaitsForRollbackAndSkipsLaterResources() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val initEntered = CountDownLatch(1)
        val allowInitFinish = CountDownLatch(1)
        val releaseEntered = CountDownLatch(1)
        val allowReleaseFinish = CountDownLatch(1)
        val shutdownRegistered = CountDownLatch(1)
        val shutdownReturned = CountDownLatch(1)
        val releaseCompleted = CountDownLatch(1)

        val initResult = AtomicReference<EngineResult<Unit>>()
        val shutdownResult = AtomicReference<EngineResult<Unit>>()
        val shutdownSawState = AtomicReference<EngineLifecycleState>()
        val shutdownSawReleaseDone = AtomicReference<Boolean>()

        val r1 = ControlledResource(
            name = "R1",
            events = events,
            onInit = {
                initEntered.countDown()
                check(allowInitFinish.await(5, TimeUnit.SECONDS))
                EngineResult.Success(Unit)
            },
            onRelease = {
                releaseEntered.countDown()
                check(allowReleaseFinish.await(5, TimeUnit.SECONDS))
                events.add("release:R1:done")
                releaseCompleted.countDown()
                EngineResult.Success(Unit)
            },
        )
        val r2 = ControlledResource(name = "R2", events = events)

        val engine = NatsuyumeEngine(testConfig(), listOf(r1, r2))
        engine.onShutdownWaiting = { shutdownRegistered.countDown() }

        val initThread = Thread {
            initResult.set(engine.initialize())
        }
        val shutdownThread = Thread {
            shutdownResult.set(engine.shutdown())
            shutdownSawState.set(engine.lifecycleState)
            shutdownSawReleaseDone.set(releaseCompleted.count == 0L)
            shutdownReturned.countDown()
        }

        try {
            initThread.start()
            assertTrue(initEntered.await(5, TimeUnit.SECONDS))

            shutdownThread.start()
            assertTrue(shutdownRegistered.await(5, TimeUnit.SECONDS))
            assertFalse(shutdownReturned.await(100, TimeUnit.MILLISECONDS))

            allowInitFinish.countDown()
            assertTrue(releaseEntered.await(5, TimeUnit.SECONDS))
            assertFalse(shutdownReturned.await(100, TimeUnit.MILLISECONDS))

            allowReleaseFinish.countDown()
            assertTrue(shutdownReturned.await(5, TimeUnit.SECONDS))
        } finally {
            allowInitFinish.countDown()
            allowReleaseFinish.countDown()
            initThread.join(5000)
            shutdownThread.join(5000)
        }

        assertFalse(initThread.isAlive)
        assertFalse(shutdownThread.isAlive)
        val initFailure = assertIs<EngineResult.Failure>(initResult.get())
        assertIs<EngineError.InvalidState>(initFailure.error)
        assertEquals(EngineResult.Success(Unit), shutdownResult.get())
        assertEquals(EngineLifecycleState.Shutdown, shutdownSawState.get())
        assertEquals(true, shutdownSawReleaseDone.get())
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
        assertEquals(1, r1.releaseCount.get())
        assertEquals(0, r2.initCount.get())
        assertEquals(0, r2.releaseCount.get())
        assertEquals(listOf("init:R1", "release:R1", "release:R1:done"), events.toList())
    }

    @Test
    fun initFailureRacingWithShutdownPreservesErrorAndReachesShutdown() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val r2Entered = CountDownLatch(1)
        val allowR2Finish = CountDownLatch(1)
        val shutdownRegistered = CountDownLatch(1)
        val shutdownReturned = CountDownLatch(1)

        val initError = EngineError.Resource("R2", "missing")
        val initResult = AtomicReference<EngineResult<Unit>>()
        val shutdownResult = AtomicReference<EngineResult<Unit>>()
        val shutdownSawState = AtomicReference<EngineLifecycleState>()

        val r1 = ControlledResource(name = "R1", events = events)
        val r2 = ControlledResource(
            name = "R2",
            events = events,
            onInit = {
                r2Entered.countDown()
                check(allowR2Finish.await(5, TimeUnit.SECONDS))
                EngineResult.Failure(initError)
            },
        )
        val r3 = ControlledResource(name = "R3", events = events)

        val engine = NatsuyumeEngine(testConfig(), listOf(r1, r2, r3))
        engine.onShutdownWaiting = { shutdownRegistered.countDown() }

        val initThread = Thread {
            initResult.set(engine.initialize())
        }
        val shutdownThread = Thread {
            shutdownResult.set(engine.shutdown())
            shutdownSawState.set(engine.lifecycleState)
            shutdownReturned.countDown()
        }

        initThread.start()
        assertTrue(r2Entered.await(5, TimeUnit.SECONDS))

        shutdownThread.start()
        assertTrue(shutdownRegistered.await(5, TimeUnit.SECONDS))
        assertFalse(shutdownReturned.await(100, TimeUnit.MILLISECONDS))

        allowR2Finish.countDown()
        assertTrue(shutdownReturned.await(5, TimeUnit.SECONDS))
        initThread.join(5000)
        shutdownThread.join(5000)

        val initFailure = assertIs<EngineResult.Failure>(initResult.get())
        assertSame(initError, initFailure.error)
        assertEquals(EngineResult.Success(Unit), shutdownResult.get())
        assertEquals(EngineLifecycleState.Shutdown, shutdownSawState.get())
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
        assertEquals(1, r1.releaseCount.get())
        assertEquals(1, r2.releaseCount.get())
        assertEquals(0, r3.initCount.get())
        assertEquals(listOf("init:R1", "init:R2", "release:R2", "release:R1"), events.toList())
    }

    @Test
    fun unexpectedInitExceptionRacingWithShutdownPropagatesAndReachesShutdown() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val r2Entered = CountDownLatch(1)
        val allowR2Finish = CountDownLatch(1)
        val shutdownRegistered = CountDownLatch(1)
        val shutdownReturned = CountDownLatch(1)

        val boom = IllegalStateException("unexpected init failure")
        val initThrown = AtomicReference<Throwable?>()
        val shutdownResult = AtomicReference<EngineResult<Unit>>()
        val shutdownSawState = AtomicReference<EngineLifecycleState>()

        val r1 = ControlledResource(name = "R1", events = events)
        val r2 = ControlledResource(
            name = "R2",
            events = events,
            onInit = {
                r2Entered.countDown()
                check(allowR2Finish.await(5, TimeUnit.SECONDS))
                throw boom
            },
        )

        val engine = NatsuyumeEngine(testConfig(), listOf(r1, r2))
        engine.onShutdownWaiting = { shutdownRegistered.countDown() }

        val initThread = Thread {
            try {
                engine.initialize()
            } catch (t: Throwable) {
                initThrown.set(t)
            }
        }
        val shutdownThread = Thread {
            shutdownResult.set(engine.shutdown())
            shutdownSawState.set(engine.lifecycleState)
            shutdownReturned.countDown()
        }

        initThread.start()
        assertTrue(r2Entered.await(5, TimeUnit.SECONDS))

        shutdownThread.start()
        assertTrue(shutdownRegistered.await(5, TimeUnit.SECONDS))
        assertFalse(shutdownReturned.await(100, TimeUnit.MILLISECONDS))

        allowR2Finish.countDown()
        assertTrue(shutdownReturned.await(5, TimeUnit.SECONDS))
        initThread.join(5000)
        shutdownThread.join(5000)

        assertSame(boom, initThrown.get())
        assertEquals(EngineResult.Success(Unit), shutdownResult.get())
        assertEquals(EngineLifecycleState.Shutdown, shutdownSawState.get())
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
        assertEquals(1, r1.releaseCount.get())
        assertEquals(1, r2.releaseCount.get())
        assertEquals(listOf("init:R1", "init:R2", "release:R2", "release:R1"), events.toList())
    }

    @Test
    fun shutdownArrivingDuringRollbackWaitsAndFinalizesShutdownWithoutDoubleRelease() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val rollbackEntered = CountDownLatch(1)
        val allowRollbackFinish = CountDownLatch(1)
        val shutdownRegistered = CountDownLatch(1)
        val shutdownReturned = CountDownLatch(1)

        val initError = EngineError.Initialization("R2 failed")
        val initResult = AtomicReference<EngineResult<Unit>>()
        val shutdownResult = AtomicReference<EngineResult<Unit>>()
        val shutdownSawState = AtomicReference<EngineLifecycleState>()

        val r1 = ControlledResource(
            name = "R1",
            events = events,
            onRelease = {
                rollbackEntered.countDown()
                check(allowRollbackFinish.await(5, TimeUnit.SECONDS))
                EngineResult.Success(Unit)
            },
        )
        val r2 = ControlledResource(
            name = "R2",
            events = events,
            onInit = { EngineResult.Failure(initError) },
        )

        val engine = NatsuyumeEngine(testConfig(), listOf(r1, r2))
        engine.onShutdownWaiting = { shutdownRegistered.countDown() }

        val initThread = Thread {
            initResult.set(engine.initialize())
        }
        val shutdownThread = Thread {
            shutdownResult.set(engine.shutdown())
            shutdownSawState.set(engine.lifecycleState)
            shutdownReturned.countDown()
        }

        initThread.start()
        assertTrue(rollbackEntered.await(5, TimeUnit.SECONDS))

        shutdownThread.start()
        assertTrue(shutdownRegistered.await(5, TimeUnit.SECONDS))
        assertFalse(shutdownReturned.await(100, TimeUnit.MILLISECONDS))

        allowRollbackFinish.countDown()
        assertTrue(shutdownReturned.await(5, TimeUnit.SECONDS))
        initThread.join(5000)
        shutdownThread.join(5000)

        val initFailure = assertIs<EngineResult.Failure>(initResult.get())
        assertSame(initError, initFailure.error)
        assertEquals(EngineResult.Success(Unit), shutdownResult.get())
        assertEquals(EngineLifecycleState.Shutdown, shutdownSawState.get())
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
        assertEquals(1, r1.releaseCount.get())
        assertEquals(1, r2.releaseCount.get())
        assertEquals(listOf("init:R1", "init:R2", "release:R2", "release:R1"), events.toList())
    }

    @Test
    fun multipleSimultaneousShutdownCallersShareSingleCleanupAndWaitForShutdown() {
        val callerCount = 4
        val releaseEntered = CountDownLatch(1)
        val allowReleaseFinish = CountDownLatch(1)
        val waitersRegistered = CountDownLatch(callerCount - 1)
        val anyReturned = CountDownLatch(1)
        val allReturned = CountDownLatch(callerCount)

        val releaseCount = AtomicInteger(0)
        val results = Collections.synchronizedList(mutableListOf<EngineResult<Unit>>())
        val observedStates = Collections.synchronizedList(mutableListOf<EngineLifecycleState>())

        val r1 = ControlledResource(
            name = "R1",
            events = Collections.synchronizedList(mutableListOf()),
            onRelease = {
                releaseCount.incrementAndGet()
                releaseEntered.countDown()
                check(allowReleaseFinish.await(5, TimeUnit.SECONDS))
                EngineResult.Success(Unit)
            },
        )

        val engine = NatsuyumeEngine(testConfig(), listOf(r1))
        engine.onShutdownWaiting = { waitersRegistered.countDown() }
        assertEquals(EngineResult.Success(Unit), engine.initialize())

        val threads = (0 until callerCount).map {
            Thread {
                val res = engine.shutdown()
                results.add(res)
                observedStates.add(engine.lifecycleState)
                anyReturned.countDown()
                allReturned.countDown()
            }
        }
        threads.forEach { it.start() }

        assertTrue(releaseEntered.await(5, TimeUnit.SECONDS))
        assertTrue(waitersRegistered.await(5, TimeUnit.SECONDS))
        assertFalse(anyReturned.await(100, TimeUnit.MILLISECONDS))

        allowReleaseFinish.countDown()
        assertTrue(allReturned.await(5, TimeUnit.SECONDS))
        threads.forEach { it.join(5000) }

        assertEquals(1, releaseCount.get())
        assertEquals(List(callerCount) { EngineResult.Success(Unit) }, results.toList())
        assertEquals(List(callerCount) { EngineLifecycleState.Shutdown }, observedStates.toList())
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
    }

    @Test
    fun throwingShutdownWaitHookDoesNotPreventWaitingForShutdown() {
        val releaseEntered = CountDownLatch(1)
        val allowReleaseFinish = CountDownLatch(1)
        val hookInvoked = CountDownLatch(1)
        val waiterReturned = CountDownLatch(1)

        val ownerResult = AtomicReference<EngineResult<Unit>>()
        val waiterResult = AtomicReference<EngineResult<Unit>>()
        val waiterSawState = AtomicReference<EngineLifecycleState>()
        val waiterThrown = AtomicReference<Throwable?>()

        val r1 = ControlledResource(
            name = "R1",
            events = Collections.synchronizedList(mutableListOf()),
            onRelease = {
                releaseEntered.countDown()
                check(allowReleaseFinish.await(5, TimeUnit.SECONDS))
                EngineResult.Success(Unit)
            },
        )

        val engine = NatsuyumeEngine(testConfig(), listOf(r1))
        engine.onShutdownWaiting = {
            hookInvoked.countDown()
            throw RuntimeException("hook boom")
        }
        assertEquals(EngineResult.Success(Unit), engine.initialize())

        val ownerThread = Thread {
            ownerResult.set(engine.shutdown())
        }
        val waiterThread = Thread {
            try {
                waiterResult.set(engine.shutdown())
                waiterSawState.set(engine.lifecycleState)
            } catch (t: Throwable) {
                waiterThrown.set(t)
            } finally {
                waiterReturned.countDown()
            }
        }

        try {
            ownerThread.start()
            assertTrue(releaseEntered.await(5, TimeUnit.SECONDS))

            waiterThread.start()
            assertTrue(hookInvoked.await(5, TimeUnit.SECONDS))
            assertFalse(waiterReturned.await(100, TimeUnit.MILLISECONDS))

            allowReleaseFinish.countDown()
            assertTrue(waiterReturned.await(5, TimeUnit.SECONDS))
        } finally {
            allowReleaseFinish.countDown()
            ownerThread.join(5000)
            waiterThread.join(5000)
        }

        assertFalse(ownerThread.isAlive)
        assertFalse(waiterThread.isAlive)
        assertEquals(null, waiterThrown.get())
        assertEquals(EngineResult.Success(Unit), ownerResult.get())
        assertEquals(EngineResult.Success(Unit), waiterResult.get())
        assertEquals(EngineLifecycleState.Shutdown, waiterSawState.get())
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
        assertEquals(1, r1.releaseCount.get())
    }

    @Test
    fun interruptedShutdownWaiterKeepsWaitingAndRestoresInterruptStatus() {
        val releaseEntered = CountDownLatch(1)
        val allowReleaseFinish = CountDownLatch(1)
        val waiterRegistered = CountDownLatch(1)
        val waiterReturned = CountDownLatch(1)

        val ownerResult = AtomicReference<EngineResult<Unit>>()
        val waiterResult = AtomicReference<EngineResult<Unit>>()
        val waiterSawState = AtomicReference<EngineLifecycleState>()
        val waiterInterruptRestored = AtomicReference<Boolean>()
        val releaseCount = AtomicInteger(0)

        val r1 = ControlledResource(
            name = "R1",
            events = Collections.synchronizedList(mutableListOf()),
            onRelease = {
                releaseCount.incrementAndGet()
                releaseEntered.countDown()
                check(allowReleaseFinish.await(5, TimeUnit.SECONDS))
                EngineResult.Success(Unit)
            },
        )

        val engine = NatsuyumeEngine(testConfig(), listOf(r1))
        engine.onShutdownWaiting = { waiterRegistered.countDown() }
        assertEquals(EngineResult.Success(Unit), engine.initialize())

        val ownerThread = Thread {
            ownerResult.set(engine.shutdown())
        }
        val waiterThread = Thread {
            waiterResult.set(engine.shutdown())
            waiterInterruptRestored.set(Thread.currentThread().isInterrupted)
            waiterSawState.set(engine.lifecycleState)
            waiterReturned.countDown()
        }

        try {
            ownerThread.start()
            assertTrue(releaseEntered.await(5, TimeUnit.SECONDS))

            waiterThread.start()
            assertTrue(waiterRegistered.await(5, TimeUnit.SECONDS))

            waiterThread.interrupt()
            assertFalse(waiterReturned.await(100, TimeUnit.MILLISECONDS))

            allowReleaseFinish.countDown()
            assertTrue(waiterReturned.await(5, TimeUnit.SECONDS))
        } finally {
            allowReleaseFinish.countDown()
            ownerThread.join(5000)
            waiterThread.join(5000)
        }

        assertFalse(ownerThread.isAlive)
        assertFalse(waiterThread.isAlive)
        assertEquals(EngineResult.Success(Unit), ownerResult.get())
        assertEquals(EngineResult.Success(Unit), waiterResult.get())
        assertEquals(true, waiterInterruptRestored.get())
        assertEquals(EngineLifecycleState.Shutdown, waiterSawState.get())
        assertEquals(EngineLifecycleState.Shutdown, engine.lifecycleState)
        assertEquals(1, releaseCount.get())
    }
}
