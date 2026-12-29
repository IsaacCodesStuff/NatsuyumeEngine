package com.natsuyume.engine

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.internal.MpvEventReader
import com.natsuyume.engine.internal.MpvEventReaderExit
import com.natsuyume.engine.internal.MpvEventReaderState
import com.natsuyume.engine.internal.MpvEventSnapshot
import com.natsuyume.engine.internal.MpvEventSource
import com.natsuyume.engine.internal.MpvHandleGate
import com.natsuyume.engine.internal.MpvHandleOps
import com.natsuyume.engine.internal.MpvNativeBridge
import com.natsuyume.engine.internal.MpvRawEvent
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MpvEventReaderTest {
    private sealed interface FakeStep {
        data class Event(val populate: (MpvRawEvent) -> Unit) : FakeStep
        data class Failure(val error: EngineError) : FakeStep
        data class Throw(val throwable: Throwable) : FakeStep
        data object BlockUntilWakeup : FakeStep
    }

    private class FakeEventSource(
        private val onWaitCall: ((Double) -> Unit)? = null,
        private val onWakeup: (() -> Unit)? = null,
    ) : MpvEventSource {
        private val steps = LinkedBlockingQueue<FakeStep>()
        private val wakeupLatch = AtomicBoolean(false)
        private val monitor = Object()

        val observedTimeouts = Collections.synchronizedList(mutableListOf<Double>())
        val wakeupCount = AtomicInteger(0)
        val waitCallCount = AtomicInteger(0)
        val inWaitEvent = AtomicBoolean(false)

        fun enqueue(step: FakeStep) {
            steps.add(step)
        }

        override fun waitEvent(timeoutSeconds: Double, outEvent: MpvRawEvent): EngineResult<Unit> {
            observedTimeouts.add(timeoutSeconds)
            waitCallCount.incrementAndGet()
            onWaitCall?.invoke(timeoutSeconds)
            outEvent.reset()

            inWaitEvent.set(true)
            try {
                val step = steps.poll() ?: FakeStep.BlockUntilWakeup
                return when (step) {
                    is FakeStep.Event -> {
                        step.populate(outEvent)
                        EngineResult.Success(Unit)
                    }

                    is FakeStep.Failure -> EngineResult.Failure(step.error)

                    is FakeStep.Throw -> throw step.throwable

                    FakeStep.BlockUntilWakeup -> {
                        synchronized(monitor) {
                            while (!wakeupLatch.compareAndSet(true, false)) {
                                monitor.wait(2_000L)
                                if (Thread.currentThread().isInterrupted) {
                                    break
                                }
                            }
                        }
                        outEvent.eventId = MpvNativeBridge.MPV_EVENT_NONE
                        EngineResult.Success(Unit)
                    }
                }
            } finally {
                inWaitEvent.set(false)
            }
        }

        override fun wakeup(): Boolean {
            wakeupCount.incrementAndGet()
            onWakeup?.invoke()
            synchronized(monitor) {
                wakeupLatch.set(true)
                monitor.notifyAll()
            }
            return true
        }
    }

    @Test
    fun constructorValidatesTimeoutsAndDefaultsToOneSecond() {
        val source = FakeEventSource()
        assertEquals(1.0, MpvEventReader.DEFAULT_WAIT_TIMEOUT_SECONDS)

        for (badTimeout in listOf(0.0, -0.5, Double.NaN, Double.POSITIVE_INFINITY, MpvNativeBridge.MAX_WAIT_TIMEOUT_SECONDS + 0.1)) {
            assertFailsWith<IllegalArgumentException> {
                MpvEventReader(source = source, onEvent = {}, waitTimeoutSeconds = badTimeout)
            }
        }
        for (badJoin in listOf(0L, -10L)) {
            assertFailsWith<IllegalArgumentException> {
                MpvEventReader(source = source, onEvent = {}, stopJoinTimeoutMs = badJoin)
            }
        }
    }

    @Test
    fun stopBeforeStartPreventsLaterStartAndRecordsStopped() {
        val source = FakeEventSource()
        var terminatedCalled = false
        val reader = MpvEventReader(
            source = source,
            onEvent = {},
            onTerminated = { terminatedCalled = true },
        )

        assertEquals(MpvEventReaderState.Idle, reader.currentState())
        assertEquals(EngineResult.Success(Unit), reader.stop())
        assertEquals(MpvEventReaderState.Stopped, reader.currentState())
        assertEquals(MpvEventReaderExit.Stopped, reader.terminalExit())
        assertEquals(EngineResult.Success(Unit), reader.stop())

        val startErr = assertIs<EngineError.InvalidState>(
            assertIs<EngineResult.Failure>(reader.start()).error,
        )
        assertEquals("Stopped", startErr.currentState)
        assertEquals(0, source.waitCallCount.get())
        assertEquals(0, source.wakeupCount.get())
        assertFalse(terminatedCalled)
    }

    @Test
    fun doubleStartIsRejectedAndDefaultTimeoutIsUsed() {
        val source = FakeEventSource()
        val firstWait = CountDownLatch(1)
        val gatingSource = object : MpvEventSource {
            override fun waitEvent(timeoutSeconds: Double, outEvent: MpvRawEvent): EngineResult<Unit> {
                firstWait.countDown()
                return source.waitEvent(timeoutSeconds, outEvent)
            }

            override fun wakeup(): Boolean = source.wakeup()
        }
        val reader = MpvEventReader(
            source = gatingSource,
            onEvent = {},
        )

        try {
            assertEquals(EngineResult.Success(Unit), reader.start())
            assertTrue(firstWait.await(5, TimeUnit.SECONDS))

            val secondStart = assertIs<EngineResult.Failure>(reader.start())
            assertIs<EngineError.InvalidState>(secondStart.error)
            assertEquals(EngineResult.Success(Unit), reader.stop())
            assertTrue(source.observedTimeouts.all { it == 1.0 })
            assertEquals(MpvEventReaderState.Stopped, reader.currentState())
            assertEquals(MpvEventReaderExit.Stopped, reader.terminalExit())
        } finally {
            reader.stop()
        }
    }

    @Test
    fun deliversImmutableSnapshotsInOrderFiltersNoneContinuesOnOverflowAndStopsOnShutdown() {
        val source = FakeEventSource()
        val received = Collections.synchronizedList(mutableListOf<MpvEventSnapshot>())
        val terminated = CountDownLatch(1)
        val exitRef = AtomicReference<MpvEventReaderExit>()

        source.enqueue(FakeStep.Event { it.eventId = MpvNativeBridge.MPV_EVENT_NONE })
        source.enqueue(
            FakeStep.Event { ev ->
                ev.eventId = MpvNativeBridge.MPV_EVENT_END_FILE
                ev.hasEntryId = true
                ev.entryId = 7L
                ev.endReason = MpvNativeBridge.MPV_END_FILE_REASON_ERROR
                ev.errorCode = 0
                ev.endErrorCode = -13
            },
        )
        source.enqueue(
            FakeStep.Event { ev ->
                ev.eventId = MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE
                ev.replyUserdata = 11L
                ev.propertyFormat = MpvNativeBridge.MPV_FORMAT_DOUBLE
                ev.propertyName = "duration"
                ev.doubleValue = 42.5
            },
        )
        source.enqueue(
            FakeStep.Event { ev ->
                ev.eventId = MpvNativeBridge.MPV_EVENT_GET_PROPERTY_REPLY
                ev.replyUserdata = 15L
                ev.propertyFormat = MpvNativeBridge.MPV_FORMAT_INT64
                ev.propertyName = "playlist-count"
                ev.int64Value = 3L
            },
        )
        source.enqueue(FakeStep.Event { it.eventId = MpvNativeBridge.MPV_EVENT_QUEUE_OVERFLOW })
        source.enqueue(
            FakeStep.Event { ev ->
                ev.eventId = MpvNativeBridge.MPV_EVENT_COMMAND_REPLY
                ev.replyUserdata = 22L
                ev.errorCode = 0
                ev.commandResultFormat = MpvNativeBridge.MPV_FORMAT_NODE_MAP
                ev.commandResultSummary = "playlist_entry_id=int64=7"
                ev.hasLoadfileEntryId = true
                ev.loadfileEntryId = 7L
            },
        )
        source.enqueue(FakeStep.Event { it.eventId = MpvNativeBridge.MPV_EVENT_SHUTDOWN })
        // Enqueue an extra event after shutdown to prove the reader exits immediately after SHUTDOWN.
        source.enqueue(FakeStep.Event { it.eventId = MpvNativeBridge.MPV_EVENT_FILE_LOADED })

        val reader = MpvEventReader(
            source = source,
            onEvent = { received.add(it) },
            onTerminated = {
                exitRef.set(it)
                terminated.countDown()
            },
        )

        assertEquals(EngineResult.Success(Unit), reader.start())
        assertTrue(terminated.await(5, TimeUnit.SECONDS))
        assertEquals(EngineResult.Success(Unit), reader.stop())

        assertEquals(MpvEventReaderState.Stopped, reader.currentState())
        assertEquals(MpvEventReaderExit.ShutdownEventReceived, exitRef.get())
        assertEquals(MpvEventReaderExit.ShutdownEventReceived, reader.terminalExit())
        assertEquals(6, received.size)

        // Verify earlier snapshots were not mutated by subsequent reusable MpvRawEvent resets.
        assertEquals(MpvNativeBridge.MPV_EVENT_END_FILE, received[0].eventId)
        assertTrue(received[0].hasEntryId)
        assertEquals(7L, received[0].entryId)
        assertEquals(MpvNativeBridge.MPV_END_FILE_REASON_ERROR, received[0].endReason)
        assertEquals(0, received[0].errorCode)
        assertEquals(-13, received[0].endErrorCode)
        assertNull(received[0].propertyName)

        assertEquals(MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE, received[1].eventId)
        assertEquals(11L, received[1].replyUserdata)
        assertEquals("duration", received[1].propertyName)
        assertEquals(42.5, received[1].doubleValue)
        assertEquals(0L, received[1].int64Value)
        assertEquals(0, received[1].endErrorCode)
        assertFalse(received[1].hasEntryId)

        assertEquals(MpvNativeBridge.MPV_EVENT_GET_PROPERTY_REPLY, received[2].eventId)
        assertEquals(15L, received[2].replyUserdata)
        assertEquals(MpvNativeBridge.MPV_FORMAT_INT64, received[2].propertyFormat)
        assertEquals("playlist-count", received[2].propertyName)
        assertEquals(3L, received[2].int64Value)
        assertEquals(0.0, received[2].doubleValue)

        assertEquals(MpvNativeBridge.MPV_EVENT_QUEUE_OVERFLOW, received[3].eventId)
        assertEquals(0L, received[3].int64Value)

        assertEquals(MpvNativeBridge.MPV_EVENT_COMMAND_REPLY, received[4].eventId)
        assertEquals(22L, received[4].replyUserdata)
        assertTrue(received[4].hasLoadfileEntryId)
        assertEquals(7L, received[4].loadfileEntryId)
        assertEquals("playlist_entry_id=int64=7", received[4].commandResultSummary)

        assertEquals(MpvNativeBridge.MPV_EVENT_SHUTDOWN, received[5].eventId)
    }

    @Test
    fun unexpectedInvalidStateIsRecordedAsFailureAndPreservedAcrossStop() {
        val unexpectedStateErr = EngineError.InvalidState(
            currentState = "Closing",
            operation = "mpv_wait_event",
            message = "Handle closed unexpectedly",
        )
        val source = FakeEventSource()
        source.enqueue(FakeStep.Failure(unexpectedStateErr))
        val terminated = CountDownLatch(1)
        val reader = MpvEventReader(
            source = source,
            onEvent = {},
            onTerminated = { terminated.countDown() },
        )

        assertEquals(EngineResult.Success(Unit), reader.start())
        assertTrue(terminated.await(5, TimeUnit.SECONDS))

        assertEquals(MpvEventReaderState.Failed, reader.currentState())
        assertEquals(MpvEventReaderExit.Error(unexpectedStateErr), reader.terminalExit())

        // stop() must not erase the recorded terminal failure.
        assertEquals(EngineResult.Success(Unit), reader.stop())
        assertEquals(EngineResult.Success(Unit), reader.stop())
        assertEquals(MpvEventReaderState.Failed, reader.currentState())
        assertEquals(MpvEventReaderExit.Error(unexpectedStateErr), reader.terminalExit())
    }

    @Test
    fun invalidStateAfterExplicitStopCompletesAsCleanStop() {
        val waitEntered = CountDownLatch(1)
        val allowReturn = CountDownLatch(1)
        val source = object : MpvEventSource {
            override fun waitEvent(timeoutSeconds: Double, outEvent: MpvRawEvent): EngineResult<Unit> {
                waitEntered.countDown()
                check(allowReturn.await(5, TimeUnit.SECONDS))
                return EngineResult.Failure(
                    EngineError.InvalidState("Closing", "mpv_wait_event", "Closing after stop"),
                )
            }

            override fun wakeup(): Boolean {
                allowReturn.countDown()
                return true
            }
        }
        val reader = MpvEventReader(source = source, onEvent = {})

        assertEquals(EngineResult.Success(Unit), reader.start())
        assertTrue(waitEntered.await(5, TimeUnit.SECONDS))
        assertEquals(EngineResult.Success(Unit), reader.stop())

        assertEquals(MpvEventReaderState.Stopped, reader.currentState())
        assertEquals(MpvEventReaderExit.Stopped, reader.terminalExit())
    }

    @Test
    fun backendFailureAndUnexpectedExceptionsTerminateWithoutSpinningAndArePreserved() {
        val backendErr = EngineError.Backend(code = -1, operation = "mpv_wait_event", message = "boom")
        val backendSource = FakeEventSource().apply { enqueue(FakeStep.Failure(backendErr)) }
        val backendDone = CountDownLatch(1)
        val backendReader = MpvEventReader(
            source = backendSource,
            onEvent = {},
            onTerminated = { backendDone.countDown() },
        )
        assertEquals(EngineResult.Success(Unit), backendReader.start())
        assertTrue(backendDone.await(5, TimeUnit.SECONDS))
        assertEquals(1, backendSource.waitCallCount.get())
        assertEquals(EngineResult.Success(Unit), backendReader.stop())
        assertEquals(MpvEventReaderState.Failed, backendReader.currentState())
        assertEquals(MpvEventReaderExit.Error(backendErr), backendReader.terminalExit())

        val waitBoom = RuntimeException("jni pending exception")
        val throwSource = FakeEventSource().apply { enqueue(FakeStep.Throw(waitBoom)) }
        val throwDone = CountDownLatch(1)
        val throwReader = MpvEventReader(
            source = throwSource,
            onEvent = {},
            onTerminated = { throwDone.countDown() },
        )
        assertEquals(EngineResult.Success(Unit), throwReader.start())
        assertTrue(throwDone.await(5, TimeUnit.SECONDS))
        assertEquals(EngineResult.Success(Unit), throwReader.stop())
        assertEquals(MpvEventReaderState.Failed, throwReader.currentState())
        val throwExit = assertIs<MpvEventReaderExit.UnexpectedFailure>(throwReader.terminalExit())
        assertSame(waitBoom, throwExit.throwable)

        val listenerBoom = IllegalStateException("listener boom")
        val callbackError = RuntimeException("terminated callback boom")
        val listenerSource = FakeEventSource().apply {
            enqueue(FakeStep.Event { it.eventId = MpvNativeBridge.MPV_EVENT_FILE_LOADED })
        }
        val listenerDone = CountDownLatch(1)
        val listenerReader = MpvEventReader(
            source = listenerSource,
            onEvent = { throw listenerBoom },
            onTerminated = {
                listenerDone.countDown()
                throw callbackError
            },
        )
        assertEquals(EngineResult.Success(Unit), listenerReader.start())
        assertTrue(listenerDone.await(5, TimeUnit.SECONDS))
        assertEquals(EngineResult.Success(Unit), listenerReader.stop())
        assertEquals(MpvEventReaderState.Failed, listenerReader.currentState())
        val listenerExit = assertIs<MpvEventReaderExit.UnexpectedFailure>(listenerReader.terminalExit())
        assertSame(listenerBoom, listenerExit.throwable)
        assertEquals(listOf(callbackError), listenerBoom.suppressedExceptions)
    }

    @Test
    fun onTerminatedFailureWithErrorExitPreservesBothOriginalErrorAndCallbackThrowable() {
        val backendErr = EngineError.Backend(code = -7, operation = "mpv_wait_event", message = "backend failure")
        val callbackBoom = RuntimeException("onTerminated failed")
        val source = FakeEventSource().apply { enqueue(FakeStep.Failure(backendErr)) }
        val terminated = CountDownLatch(1)
        val reader = MpvEventReader(
            source = source,
            onEvent = {},
            onTerminated = {
                terminated.countDown()
                throw callbackBoom
            },
        )

        try {
            assertEquals(EngineResult.Success(Unit), reader.start())
            assertTrue(terminated.await(5, TimeUnit.SECONDS))
            assertEquals(EngineResult.Success(Unit), reader.stop())

            assertEquals(MpvEventReaderState.Failed, reader.currentState())
            val exit = assertIs<MpvEventReaderExit.Error>(reader.terminalExit())
            assertSame(backendErr, exit.error)
            assertSame(callbackBoom, exit.callbackFailure)

            // Repeated stop() must keep both the primary error and secondary callback failure.
            assertEquals(EngineResult.Success(Unit), reader.stop())
            assertEquals(MpvEventReaderState.Failed, reader.currentState())
            val exitAfterStop = assertIs<MpvEventReaderExit.Error>(reader.terminalExit())
            assertSame(backendErr, exitAfterStop.error)
            assertSame(callbackBoom, exitAfterStop.callbackFailure)
        } finally {
            reader.stop()
        }
    }

    @Test
    fun stickyWakeupRaceBeforeWaitEntryAndConcurrentStopCallersExitCleanly() {
        val waitEntered = CountDownLatch(1)
        val allowEnterBlock = CountDownLatch(1)
        val wakeupIssued = AtomicBoolean(false)
        val wakeLatch = Object()
        val wakeupCalls = AtomicInteger(0)

        val source = object : MpvEventSource {
            override fun waitEvent(timeoutSeconds: Double, outEvent: MpvRawEvent): EngineResult<Unit> {
                waitEntered.countDown()
                // Simulate scheduler pausing between stop check and entering native mpv_wait_event().
                check(allowEnterBlock.await(5, TimeUnit.SECONDS))
                synchronized(wakeLatch) {
                    if (!wakeupIssued.compareAndSet(true, false)) {
                        wakeLatch.wait(5_000L)
                    }
                }
                outEvent.reset()
                return EngineResult.Success(Unit)
            }

            override fun wakeup(): Boolean {
                wakeupCalls.incrementAndGet()
                synchronized(wakeLatch) {
                    wakeupIssued.set(true)
                    wakeLatch.notifyAll()
                }
                return true
            }
        }
        val reader = MpvEventReader(source = source, onEvent = {})

        val stopCount = 3
        val stopsDone = CountDownLatch(stopCount)
        val stopResults = Collections.synchronizedList(mutableListOf<EngineResult<Unit>>())
        val stopThreads = (0 until stopCount).map {
            Thread {
                stopResults.add(reader.stop())
                stopsDone.countDown()
            }
        }

        try {
            assertEquals(EngineResult.Success(Unit), reader.start())
            assertTrue(waitEntered.await(5, TimeUnit.SECONDS))

            stopThreads.forEach { it.start() }
            assertTrue(awaitCondition(5_000L) { wakeupCalls.get() >= 1 })
            assertFalse(stopsDone.await(50, TimeUnit.MILLISECONDS))

            allowEnterBlock.countDown()
            assertTrue(stopsDone.await(5, TimeUnit.SECONDS))
        } finally {
            allowEnterBlock.countDown()
            stopThreads.forEach { it.join(5_000L) }
            reader.stop()
        }

        assertEquals(List(stopCount) { EngineResult.Success(Unit) }, stopResults.toList())
        assertEquals(MpvEventReaderState.Stopped, reader.currentState())
        assertEquals(MpvEventReaderExit.Stopped, reader.terminalExit())
    }

    @Test
    fun selfThreadStopInsideCallbackReturnsInvalidStateWithoutSelfJoinDeadlock() {
        val source = FakeEventSource().apply {
            enqueue(FakeStep.Event { it.eventId = MpvNativeBridge.MPV_EVENT_FILE_LOADED })
        }
        val selfStopResult = AtomicReference<EngineResult<Unit>>()
        val readerRef = AtomicReference<MpvEventReader>()
        val terminated = CountDownLatch(1)

        val reader = MpvEventReader(
            source = source,
            onEvent = {
                selfStopResult.set(readerRef.get().stop())
            },
            onTerminated = { terminated.countDown() },
        )
        readerRef.set(reader)

        assertEquals(EngineResult.Success(Unit), reader.start())
        assertTrue(terminated.await(5, TimeUnit.SECONDS))
        assertEquals(EngineResult.Success(Unit), reader.stop())

        val err = assertIs<EngineError.InvalidState>(
            assertIs<EngineResult.Failure>(selfStopResult.get()).error,
        )
        assertEquals("ReaderThread", err.currentState)
        assertEquals("stop", err.operation)
        assertEquals(MpvEventReaderState.Stopped, reader.currentState())
        assertEquals(MpvEventReaderExit.Stopped, reader.terminalExit())
    }

    @Test
    fun stopTimesOutOnBlockedListenerAndPreservesInterruptFlagOnCaller() {
        val callbackEntered = CountDownLatch(1)
        val allowCallbackExit = CountDownLatch(1)
        val source = FakeEventSource().apply {
            enqueue(FakeStep.Event { it.eventId = MpvNativeBridge.MPV_EVENT_FILE_LOADED })
        }
        val reader = MpvEventReader(
            source = source,
            onEvent = {
                callbackEntered.countDown()
                check(allowCallbackExit.await(5, TimeUnit.SECONDS))
            },
            stopJoinTimeoutMs = 100L,
        )

        try {
            assertEquals(EngineResult.Success(Unit), reader.start())
            assertTrue(callbackEntered.await(5, TimeUnit.SECONDS))

            val timeoutErr = assertIs<EngineError.Resource>(
                assertIs<EngineResult.Failure>(reader.stop()).error,
            )
            assertTrue(timeoutErr.message.contains("Timed out"))

            // Release the timed-out reader and confirm retry stop() succeeds.
            allowCallbackExit.countDown()
            assertEquals(EngineResult.Success(Unit), reader.stop())
            assertEquals(MpvEventReaderState.Stopped, reader.currentState())
        } finally {
            allowCallbackExit.countDown()
            reader.stop()
        }

        // Verify caller interruption during an active joinBounded() wait is caught, does not abort
        // joining, and restores the caller's interrupt flag before returning.
        val interruptCallbackEntered = CountDownLatch(1)
        val allowInterruptCallbackExit = CountDownLatch(1)
        val interruptSource = FakeEventSource().apply {
            enqueue(FakeStep.Event { it.eventId = MpvNativeBridge.MPV_EVENT_FILE_LOADED })
        }
        val interruptReader = MpvEventReader(
            source = interruptSource,
            onEvent = {
                interruptCallbackEntered.countDown()
                check(allowInterruptCallbackExit.await(5, TimeUnit.SECONDS))
            },
            stopJoinTimeoutMs = 5_000L,
        )
        val callerEnteredStop = CountDownLatch(1)
        val callerInterruptSeen = AtomicBoolean(false)
        val joinResult = AtomicReference<EngineResult<Unit>>()
        val joiningCaller = Thread {
            callerEnteredStop.countDown()
            joinResult.set(interruptReader.stop())
            callerInterruptSeen.set(Thread.currentThread().isInterrupted)
        }

        try {
            assertEquals(EngineResult.Success(Unit), interruptReader.start())
            assertTrue(interruptCallbackEntered.await(5, TimeUnit.SECONDS))

            joiningCaller.start()
            assertTrue(callerEnteredStop.await(5, TimeUnit.SECONDS))
            assertTrue(
                awaitCondition(5_000L) { joiningCaller.state == Thread.State.TIMED_WAITING },
                "Expected joiningCaller to enter TIMED_WAITING inside joinBounded()",
            )

            // Interrupt while actively waiting in Thread.join(...); joinBounded() must catch
            // InterruptedException (clearing the flag) and continue waiting in TIMED_WAITING.
            joiningCaller.interrupt()
            assertTrue(
                awaitCondition(5_000L) { !joiningCaller.isInterrupted && joiningCaller.isAlive },
                "Expected joinBounded() to catch InterruptedException without returning early",
            )
            assertTrue(
                awaitCondition(5_000L) { joiningCaller.state == Thread.State.TIMED_WAITING },
                "Expected joiningCaller to remain in TIMED_WAITING after catching InterruptedException",
            )

            allowInterruptCallbackExit.countDown()
            joiningCaller.join(5_000L)
            assertFalse(joiningCaller.isAlive, "Expected joiningCaller to terminate within 5000ms")

            assertEquals(EngineResult.Success(Unit), joinResult.get())
            assertTrue(callerInterruptSeen.get())
            assertEquals(MpvEventReaderState.Stopped, interruptReader.currentState())
        } finally {
            allowInterruptCallbackExit.countDown()
            joiningCaller.join(5_000L)
            interruptReader.stop()
        }
    }

    @Test
    fun wakeupExceptionStillJoinsReaderThreadAndPropagatesOriginalThrowable() {
        val wakeupBoom = RuntimeException("wakeup boom")
        val waitEntered = CountDownLatch(1)
        val wakeupEntered = CountDownLatch(1)
        val allowWaitExit = CountDownLatch(1)
        val waitFinished = AtomicBoolean(false)
        val source = object : MpvEventSource {
            override fun waitEvent(timeoutSeconds: Double, outEvent: MpvRawEvent): EngineResult<Unit> {
                waitEntered.countDown()
                check(allowWaitExit.await(5, TimeUnit.SECONDS))
                waitFinished.set(true)
                outEvent.reset()
                return EngineResult.Success(Unit)
            }

            override fun wakeup(): Boolean {
                wakeupEntered.countDown()
                throw wakeupBoom
            }
        }
        val reader = MpvEventReader(source = source, onEvent = {})
        val stopperThrown = AtomicReference<Throwable?>()
        val stopper = Thread {
            try {
                reader.stop()
            } catch (t: Throwable) {
                stopperThrown.set(t)
            }
        }

        try {
            assertEquals(EngineResult.Success(Unit), reader.start())
            assertTrue(waitEntered.await(5, TimeUnit.SECONDS))

            stopper.start()
            assertTrue(wakeupEntered.await(5, TimeUnit.SECONDS), "Expected stopper to enter source.wakeup()")
            assertFalse(waitFinished.get(), "Reader should still be blocked in waitEvent() when wakeup throws")
            allowWaitExit.countDown()
            stopper.join(5_000L)
            assertFalse(stopper.isAlive, "Expected stopper thread to terminate within 5000ms")

            assertSame(wakeupBoom, stopperThrown.get())
            assertTrue(waitFinished.get())
            assertEquals(MpvEventReaderState.Stopped, reader.currentState())
        } finally {
            allowWaitExit.countDown()
            stopper.join(5_000L)
            reader.stop()
        }
    }

    @Test
    fun callbackRunsOutsideHandleGateLockAndConcurrentDestroyWithoutStopFailsReaderCleanly() {
        val wakeupPending = AtomicBoolean(false)
        val monitor = Object()
        val destroyCount = AtomicInteger(0)
        val callbackSawClosing = AtomicBoolean(false)
        val eventReceived = CountDownLatch(1)
        val allowCallbackExit = CountDownLatch(1)

        val gate = MpvHandleGate(
            ops = object : MpvHandleOps {
                override fun wakeup(handle: Long) {
                    synchronized(monitor) {
                        wakeupPending.set(true)
                        monitor.notifyAll()
                    }
                }

                override fun terminateDestroy(handle: Long) {
                    destroyCount.incrementAndGet()
                }
            },
        )
        assertEquals(EngineResult.Success(Unit), gate.beginCreate())
        assertTrue(gate.finishCreate(909L))

        val firstEvent = AtomicBoolean(true)
        val source = object : MpvEventSource {
            override fun waitEvent(timeoutSeconds: Double, outEvent: MpvRawEvent): EngineResult<Unit> {
                val res = gate.withActiveHandle("mpv_wait_event") {
                    outEvent.reset()
                    if (firstEvent.compareAndSet(true, false)) {
                        outEvent.eventId = MpvNativeBridge.MPV_EVENT_FILE_LOADED
                    } else {
                        synchronized(monitor) {
                            while (!wakeupPending.compareAndSet(true, false)) {
                                monitor.wait(2_000L)
                            }
                        }
                    }
                }
                return when (res) {
                    is EngineResult.Failure -> res
                    is EngineResult.Success -> EngineResult.Success(Unit)
                }
            }

            override fun wakeup(): Boolean = gate.withClosingCapableHandle {
                synchronized(monitor) {
                    wakeupPending.set(true)
                    monitor.notifyAll()
                }
            }
        }

        val terminated = CountDownLatch(1)
        val reader = MpvEventReader(
            source = source,
            onEvent = {
                eventReceived.countDown()
                // Wait until destroy() moves the gate to Closing while we are inside onEvent.
                check(allowCallbackExit.await(5, TimeUnit.SECONDS))
                callbackSawClosing.set(gate.currentState() === MpvHandleGate.State.Destroyed)
            },
            onTerminated = { terminated.countDown() },
        )

        val destroyDone = CountDownLatch(1)
        val destroyThread = Thread {
            gate.destroy()
            destroyDone.countDown()
        }

        try {
            assertEquals(EngineResult.Success(Unit), reader.start())
            assertTrue(eventReceived.await(5, TimeUnit.SECONDS))

            // destroy() must complete while onEvent is still blocked because no gate lease is held during onEvent.
            destroyThread.start()
            assertTrue(destroyDone.await(5, TimeUnit.SECONDS))
            assertEquals(1, destroyCount.get())
            assertEquals(MpvHandleGate.State.Destroyed, gate.currentState())

            allowCallbackExit.countDown()
            assertTrue(terminated.await(5, TimeUnit.SECONDS))
            assertEquals(EngineResult.Success(Unit), reader.stop())
        } finally {
            allowCallbackExit.countDown()
            destroyThread.join(5_000L)
            reader.stop()
        }

        assertTrue(callbackSawClosing.get())
        // Because stop() was not requested before destroy(), InvalidState is recorded as a failure.
        assertEquals(MpvEventReaderState.Failed, reader.currentState())
        val exit = assertIs<MpvEventReaderExit.Error>(reader.terminalExit())
        assertEquals("Destroyed", assertIs<EngineError.InvalidState>(exit.error).currentState)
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
