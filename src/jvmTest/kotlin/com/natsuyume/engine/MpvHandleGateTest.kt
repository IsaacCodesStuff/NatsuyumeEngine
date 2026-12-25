package com.natsuyume.engine

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.internal.MpvHandleGate
import com.natsuyume.engine.internal.MpvHandleOps
import com.natsuyume.engine.internal.encodeUtf8NonNulPath
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MpvHandleGateTest {
    private class FakeHandleOps(
        private val onWakeup: (Long) -> Unit = {},
        private val onTerminateDestroy: (Long) -> Unit = {},
    ) : MpvHandleOps {
        val wakeupCalls = Collections.synchronizedList(mutableListOf<Long>())
        val destroyCalls = Collections.synchronizedList(mutableListOf<Long>())

        override fun wakeup(handle: Long) {
            wakeupCalls.add(handle)
            onWakeup(handle)
        }

        override fun terminateDestroy(handle: Long) {
            destroyCalls.add(handle)
            onTerminateDestroy(handle)
        }
    }

    @Test
    fun destroyBeforeCreateMovesToDestroyedWithoutNativeCalls() {
        val ops = FakeHandleOps()
        val gate = MpvHandleGate(ops)

        assertEquals(MpvHandleGate.State.NoHandle, gate.currentState())
        gate.destroy()
        assertEquals(MpvHandleGate.State.Destroyed, gate.currentState())
        // Repeated destroy is idempotent
        gate.destroy()

        assertTrue(ops.wakeupCalls.isEmpty())
        assertTrue(ops.destroyCalls.isEmpty())

        val createErr = assertIs<EngineError.InvalidState>(assertIs<EngineResult.Failure>(gate.beginCreate()).error)
        assertEquals("Destroyed", createErr.currentState)
        val opErr = assertIs<EngineError.InvalidState>(
            assertIs<EngineResult.Failure>(gate.withActiveHandle("op") { it }).error,
        )
        assertEquals("Destroyed", opErr.currentState)
        assertFalse(gate.withClosingCapableHandle {})
    }

    @Test
    fun blockedActiveOperationPreventsDestroyUntilReleasedAndRejectsNewOpsAfterClosing() {
        val opEntered = CountDownLatch(1)
        val allowOpFinish = CountDownLatch(1)
        val wakeupCalled = CountDownLatch(1)
        val destroyFinished = CountDownLatch(1)
        val overlap = AtomicBoolean(false)
        val inOp = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>()

        val ops = FakeHandleOps(
            onWakeup = { wakeupCalled.countDown() },
            onTerminateDestroy = {
                if (inOp.get()) overlap.set(true)
            },
        )
        val gate = MpvHandleGate(ops)
        assertEquals(EngineResult.Success(Unit), gate.beginCreate())
        assertTrue(gate.finishCreate(101L))

        val opThread = Thread {
            runCatching {
                val res = gate.withActiveHandle("commandAsync") { h ->
                    assertEquals(101L, h)
                    inOp.set(true)
                    try {
                        opEntered.countDown()
                        check(allowOpFinish.await(5, TimeUnit.SECONDS))
                        42
                    } finally {
                        inOp.set(false)
                    }
                }
                assertEquals(EngineResult.Success(42), res)
            }.onFailure { failure.compareAndSet(null, it) }
        }
        val destroyThread = Thread {
            runCatching {
                gate.destroy()
                destroyFinished.countDown()
            }.onFailure { failure.compareAndSet(null, it) }
        }

        try {
            opThread.start()
            assertTrue(opEntered.await(5, TimeUnit.SECONDS))

            destroyThread.start()
            assertTrue(wakeupCalled.await(5, TimeUnit.SECONDS))
            assertEquals(MpvHandleGate.State.Closing, gate.currentState())
            assertFalse(destroyFinished.await(100, TimeUnit.MILLISECONDS))
            assertTrue(ops.destroyCalls.isEmpty())

            // Ordinary operation submitted after Closing must fail immediately
            val rejectedCalled = AtomicBoolean(false)
            val rejected = assertIs<EngineResult.Failure>(
                gate.withActiveHandle("setOption") {
                    rejectedCalled.set(true)
                    Unit
                },
            )
            assertFalse(rejectedCalled.get())
            assertEquals("Closing", assertIs<EngineError.InvalidState>(rejected.error).currentState)

            // Closing-capable operation is still allowed while Closing with active handle
            val closingOpHandle = AtomicReference<Long>()
            assertTrue(gate.withClosingCapableHandle { closingOpHandle.set(it) })
            assertEquals(101L, closingOpHandle.get())

            allowOpFinish.countDown()
            assertTrue(destroyFinished.await(5, TimeUnit.SECONDS))
        } finally {
            allowOpFinish.countDown()
            opThread.join(5_000)
            destroyThread.join(5_000)
        }

        assertEquals(null, failure.get())
        assertFalse(overlap.get())
        assertEquals(listOf(101L), ops.wakeupCalls.toList())
        assertEquals(listOf(101L), ops.destroyCalls.toList())
        assertEquals(MpvHandleGate.State.Destroyed, gate.currentState())
        assertFalse(gate.withClosingCapableHandle {})
    }

    @Test
    fun simultaneousDestroyCallersUseSingleOwnerAndWaitUntilTerminateDestroyCompletes() {
        val terminateEntered = CountDownLatch(1)
        val allowTerminateFinish = CountDownLatch(1)
        val terminateDone = CountDownLatch(1)
        val callers = 4
        val allDone = CountDownLatch(callers)
        val sawTerminateDone = Collections.synchronizedList(mutableListOf<Boolean>())
        val failure = AtomicReference<Throwable?>()

        val ops = FakeHandleOps(
            onTerminateDestroy = {
                terminateEntered.countDown()
                check(allowTerminateFinish.await(5, TimeUnit.SECONDS))
                terminateDone.countDown()
            },
        )
        val gate = MpvHandleGate(ops)
        assertEquals(EngineResult.Success(Unit), gate.beginCreate())
        assertTrue(gate.finishCreate(202L))

        val threads = (0 until callers).map {
            Thread {
                try {
                    gate.destroy()
                    sawTerminateDone.add(terminateDone.count == 0L)
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    allDone.countDown()
                }
            }
        }

        try {
            threads.forEach { it.start() }
            assertTrue(terminateEntered.await(5, TimeUnit.SECONDS))
            // No waiter may return while terminateDestroy is still executing
            assertFalse(allDone.await(100, TimeUnit.MILLISECONDS))

            allowTerminateFinish.countDown()
            assertTrue(allDone.await(5, TimeUnit.SECONDS))
        } finally {
            allowTerminateFinish.countDown()
            threads.forEach { it.join(5_000) }
        }

        assertEquals(null, failure.get())
        assertEquals(listOf(202L), ops.wakeupCalls.toList())
        assertEquals(listOf(202L), ops.destroyCalls.toList())
        assertEquals(List(callers) { true }, sawTerminateDone.toList())
        assertEquals(MpvHandleGate.State.Destroyed, gate.currentState())
    }

    @Test
    fun creationSuccessDuringConcurrentDestroyTransfersHandleToOwnerAndDestroysOnce() {
        val terminateDone = CountDownLatch(1)
        val destroyReturned = CountDownLatch(1)
        val activated = AtomicReference<Boolean>()
        val waiterSawDestroyed = AtomicReference<Boolean>()
        val failure = AtomicReference<Throwable?>()

        val ops = FakeHandleOps(
            onTerminateDestroy = { terminateDone.countDown() },
        )
        val gate = MpvHandleGate(ops)
        assertEquals(EngineResult.Success(Unit), gate.beginCreate())

        val ownerDestroy = Thread {
            runCatching {
                gate.destroy()
                destroyReturned.countDown()
            }.onFailure { failure.compareAndSet(null, it) }
        }
        val waiterDestroy = Thread {
            runCatching {
                gate.destroy()
                waiterSawDestroyed.set(terminateDone.count == 0L && gate.currentState() === MpvHandleGate.State.Destroyed)
            }.onFailure { failure.compareAndSet(null, it) }
        }

        try {
            ownerDestroy.start()
            assertTrue(awaitCondition(5_000) { ownerDestroy.state == Thread.State.WAITING })
            assertEquals(MpvHandleGate.State.Closing, gate.currentState())

            waiterDestroy.start()
            assertTrue(awaitCondition(5_000) { waiterDestroy.state == Thread.State.WAITING })
            assertTrue(ops.destroyCalls.isEmpty())

            // Late creation completes while Closing -> returns false and hands handle to owner
            activated.set(gate.finishCreate(303L))
            assertTrue(destroyReturned.await(5, TimeUnit.SECONDS))
            ownerDestroy.join(5_000)
            waiterDestroy.join(5_000)
        } finally {
            ownerDestroy.join(5_000)
            waiterDestroy.join(5_000)
        }

        assertEquals(null, failure.get())
        assertEquals(false, activated.get())
        assertEquals(true, waiterSawDestroyed.get())
        assertTrue(ops.wakeupCalls.isEmpty(), "No active handle existed when destroy started")
        assertEquals(listOf(303L), ops.destroyCalls.toList())
        assertEquals(MpvHandleGate.State.Destroyed, gate.currentState())
    }

    @Test
    fun creationFailureDuringConcurrentDestroyCompletesCleanlyWithoutNativeDestroy() {
        val destroyReturned = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val ops = FakeHandleOps()
        val gate = MpvHandleGate(ops)

        assertEquals(EngineResult.Success(Unit), gate.beginCreate())

        val destroyThread = Thread {
            runCatching {
                gate.destroy()
                destroyReturned.countDown()
            }.onFailure { failure.compareAndSet(null, it) }
        }

        try {
            destroyThread.start()
            assertTrue(awaitCondition(5_000) { destroyThread.state == Thread.State.WAITING })
            assertEquals(MpvHandleGate.State.Closing, gate.currentState())

            gate.abortCreate()
            assertTrue(destroyReturned.await(5_000, TimeUnit.MILLISECONDS))
        } finally {
            destroyThread.join(5_000)
        }

        assertEquals(null, failure.get())
        assertTrue(ops.wakeupCalls.isEmpty())
        assertTrue(ops.destroyCalls.isEmpty())
        assertEquals(MpvHandleGate.State.Destroyed, gate.currentState())
    }

    @Test
    fun exceptionInsideActiveOperationReleasesLeaseAndPropagatesUntouched() {
        val boom = IllegalStateException("op boom")
        val ops = FakeHandleOps()
        val gate = MpvHandleGate(ops)

        assertEquals(EngineResult.Success(Unit), gate.beginCreate())
        assertTrue(gate.finishCreate(404L))

        val thrown = assertFailsWith<IllegalStateException> {
            gate.withActiveHandle("boomOp") { throw boom }
        }
        assertSame(boom, thrown)

        // Lease was released cleanly, so destroy completes without hanging
        gate.destroy()
        assertEquals(listOf(404L), ops.destroyCalls.toList())
        assertEquals(MpvHandleGate.State.Destroyed, gate.currentState())
    }

    @Test
    fun wakeupExceptionDoesNotAbandonCleanupOrSkipTerminateDestroy() {
        val wakeupBoom = RuntimeException("wakeup failed")
        val ops = FakeHandleOps(onWakeup = { throw wakeupBoom })
        val gate = MpvHandleGate(ops)

        assertEquals(EngineResult.Success(Unit), gate.beginCreate())
        assertTrue(gate.finishCreate(505L))

        val thrown = assertFailsWith<RuntimeException> {
            gate.destroy()
        }
        assertSame(wakeupBoom, thrown)
        assertEquals(listOf(505L), ops.wakeupCalls.toList())
        assertEquals(listOf(505L), ops.destroyCalls.toList())
        assertEquals(MpvHandleGate.State.Destroyed, gate.currentState())
    }

    @Test
    fun terminateDestroyFailureTransitionsToDestroyFailedForOwnerAndWaiters() {
        val terminateEntered = CountDownLatch(1)
        val allowTerminateThrow = CountDownLatch(1)
        val teardownBoom = RuntimeException("terminateDestroy failed")
        val ownerThrown = AtomicReference<Throwable?>()
        val waiterThrown = AtomicReference<Throwable?>()

        val ops = FakeHandleOps(
            onTerminateDestroy = {
                terminateEntered.countDown()
                check(allowTerminateThrow.await(5, TimeUnit.SECONDS))
                throw teardownBoom
            },
        )
        val gate = MpvHandleGate(ops)
        assertEquals(EngineResult.Success(Unit), gate.beginCreate())
        assertTrue(gate.finishCreate(606L))

        val owner = Thread {
            try {
                gate.destroy()
            } catch (t: Throwable) {
                ownerThrown.set(t)
            }
        }
        val waiter = Thread {
            try {
                gate.destroy()
            } catch (t: Throwable) {
                waiterThrown.set(t)
            }
        }

        try {
            owner.start()
            assertTrue(terminateEntered.await(5, TimeUnit.SECONDS))
            waiter.start()
            assertTrue(awaitCondition(5_000) { waiter.state == Thread.State.WAITING })

            allowTerminateThrow.countDown()
            owner.join(5_000)
            waiter.join(5_000)
        } finally {
            allowTerminateThrow.countDown()
            owner.join(5_000)
            waiter.join(5_000)
        }

        assertSame(teardownBoom, ownerThrown.get())
        val waiterEx = assertIs<IllegalStateException>(waiterThrown.get())
        assertSame(teardownBoom, waiterEx.cause)
        assertEquals(MpvHandleGate.State.DestroyFailed, gate.currentState())
        assertEquals(listOf(606L), ops.destroyCalls.toList())

        // Subsequent destroy and operations fail cleanly and never retry terminateDestroy
        val repeatEx = assertFailsWith<IllegalStateException> { gate.destroy() }
        assertSame(teardownBoom, repeatEx.cause)
        assertEquals(listOf(606L), ops.destroyCalls.toList())
        assertIs<EngineError.InvalidState>(
            assertIs<EngineResult.Failure>(gate.withActiveHandle("afterFail") { it }).error,
        )
        assertFalse(gate.withClosingCapableHandle {})
    }

    @Test
    fun ownerAndWaiterInterruptsDoNotAbandonCleanupAndRestoreInterruptFlag() {
        val opEntered = CountDownLatch(1)
        val allowOpFinish = CountDownLatch(1)
        val ownerInterruptSeen = AtomicBoolean(false)
        val waiterInterruptSeen = AtomicBoolean(false)
        val destroyCount = AtomicInteger(0)

        val ops = FakeHandleOps(
            onTerminateDestroy = { destroyCount.incrementAndGet() },
        )
        val gate = MpvHandleGate(ops)
        assertEquals(EngineResult.Success(Unit), gate.beginCreate())
        assertTrue(gate.finishCreate(707L))

        val opThread = Thread {
            gate.withActiveHandle("hold") {
                opEntered.countDown()
                check(allowOpFinish.await(5, TimeUnit.SECONDS))
            }
        }
        val owner = Thread {
            gate.destroy()
            ownerInterruptSeen.set(Thread.currentThread().isInterrupted)
        }
        val waiter = Thread {
            gate.destroy()
            waiterInterruptSeen.set(Thread.currentThread().isInterrupted)
        }

        try {
            opThread.start()
            assertTrue(opEntered.await(5, TimeUnit.SECONDS))

            owner.start()
            assertTrue(awaitCondition(5_000) { owner.state == Thread.State.WAITING })
            waiter.start()
            assertTrue(awaitCondition(5_000) { waiter.state == Thread.State.WAITING })

            owner.interrupt()
            waiter.interrupt()
            assertEquals(0, destroyCount.get())

            allowOpFinish.countDown()
            opThread.join(5_000)
            owner.join(5_000)
            waiter.join(5_000)
        } finally {
            allowOpFinish.countDown()
            opThread.join(5_000)
            owner.join(5_000)
            waiter.join(5_000)
        }

        assertTrue(ownerInterruptSeen.get())
        assertTrue(waiterInterruptSeen.get())
        assertEquals(1, destroyCount.get())
        assertEquals(MpvHandleGate.State.Destroyed, gate.currentState())
    }

    @Test
    fun wakeupBeforeWaitEventEntryReleasesLeaseAndAllowsDestroyToComplete() {
        val leaseAcquired = CountDownLatch(1)
        val allowEnterWait = CountDownLatch(1)
        val wakeupCalled = CountDownLatch(1)
        val waitExited = CountDownLatch(1)
        val destroyFinished = CountDownLatch(1)
        val wakeupPending = AtomicBoolean(false)
        val terminateCount = AtomicInteger(0)
        val failure = AtomicReference<Throwable?>()

        val ops = FakeHandleOps(
            onWakeup = {
                wakeupPending.set(true)
                wakeupCalled.countDown()
            },
            onTerminateDestroy = {
                terminateCount.incrementAndGet()
            },
        )
        val gate = MpvHandleGate(ops)
        assertEquals(EngineResult.Success(Unit), gate.beginCreate())
        assertTrue(gate.finishCreate(808L))

        val waitThread = Thread {
            runCatching {
                val res = gate.withActiveHandle("mpv_wait_event") {
                    leaseAcquired.countDown()
                    // Deterministically pause AFTER lease acquisition and BEFORE entering wait.
                    check(allowEnterWait.await(5, TimeUnit.SECONDS))
                    // Models libmpv's documented sticky wakeup latch (client.h:1722-1727).
                    assertTrue(wakeupPending.compareAndSet(true, false), "Expected sticky wakeup before wait entry")
                }
                assertEquals(EngineResult.Success(Unit), res)
            }.onFailure { failure.compareAndSet(null, it) }
                .also { waitExited.countDown() }
        }
        val destroyThread = Thread {
            runCatching {
                gate.destroy()
            }.onFailure { failure.compareAndSet(null, it) }
                .also { destroyFinished.countDown() }
        }

        try {
            waitThread.start()
            assertTrue(leaseAcquired.await(5, TimeUnit.SECONDS))

            destroyThread.start()
            // Wait until destroy() has already transitioned to Closing and invoked wakeup().
            assertTrue(wakeupCalled.await(5, TimeUnit.SECONDS))
            assertEquals(MpvHandleGate.State.Closing, gate.currentState())
            assertEquals(0, terminateCount.get())
            assertFalse(destroyFinished.await(100, TimeUnit.MILLISECONDS))

            // Now let the reader enter the wait AFTER wakeup() already executed.
            allowEnterWait.countDown()
            assertTrue(waitExited.await(5, TimeUnit.SECONDS))
            assertTrue(destroyFinished.await(5, TimeUnit.SECONDS))
        } finally {
            allowEnterWait.countDown()
            waitThread.join(5_000)
            destroyThread.join(5_000)
        }

        assertEquals(null, failure.get())
        assertEquals(1, terminateCount.get())
        assertEquals(MpvHandleGate.State.Destroyed, gate.currentState())
    }

    @Test
    fun encodeUtf8NonNulPathHandlesAsciiMultibyteAndRejectsInvalidInputs() {
        val ascii = assertIs<EngineResult.Success<ByteArray>>(encodeUtf8NonNulPath("/music/song.flac")).value
        assertContentEquals("/music/song.flac".encodeToByteArray(), ascii)

        val unicodePath = "/music/夏夢/テスト_🎵.wav"
        val unicodeBytes = assertIs<EngineResult.Success<ByteArray>>(encodeUtf8NonNulPath(unicodePath)).value
        assertContentEquals(unicodePath.encodeToByteArray(), unicodeBytes)
        assertEquals(unicodePath, unicodeBytes.decodeToString())
        assertTrue(unicodeBytes.size > unicodePath.length)
        assertTrue(unicodeBytes.none { it == 0.toByte() })

        assertIs<EngineError.InvalidArgument>(assertIs<EngineResult.Failure>(encodeUtf8NonNulPath("")).error)
        assertIs<EngineError.InvalidArgument>(assertIs<EngineResult.Failure>(encodeUtf8NonNulPath("   \t")).error)
        assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(encodeUtf8NonNulPath("/music/bad\u0000name.wav")).error,
        )

        // Unpaired high surrogate must be rejected rather than replaced
        val highSurrogateErr = assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(encodeUtf8NonNulPath("/music/bad\uD83Cname.wav")).error,
        )
        assertEquals("path", highSurrogateErr.parameter)
        assertIs<CharacterCodingException>(highSurrogateErr.cause)

        // Unpaired low surrogate must be rejected rather than replaced
        val lowSurrogateErr = assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(encodeUtf8NonNulPath("/music/bad\uDFB5name.wav")).error,
        )
        assertEquals("path", lowSurrogateErr.parameter)
        assertIs<CharacterCodingException>(lowSurrogateErr.cause)

        // Valid surrogate pair (🎵 = U+1F3B5 = \uD83C\uDFB5) encodes strictly to exact 4-byte UTF-8 sequence
        val validPairPath = "/music/\uD83C\uDFB5.wav"
        val validPairBytes = assertIs<EngineResult.Success<ByteArray>>(encodeUtf8NonNulPath(validPairPath)).value
        assertContentEquals(validPairPath.encodeToByteArray(throwOnInvalidSequence = true), validPairBytes)
        assertEquals(validPairPath, validPairBytes.decodeToString(throwOnInvalidSequence = true))
        val musicNoteBytes = byteArrayOf(0xF0.toByte(), 0x9F.toByte(), 0x8E.toByte(), 0xB5.toByte())
        assertTrue(
            validPairBytes.toList().windowed(4).any { it == musicNoteBytes.toList() },
            "Expected exact 4-byte UTF-8 encoding for U+1F3B5",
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
