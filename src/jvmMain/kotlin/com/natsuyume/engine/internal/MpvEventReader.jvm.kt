package com.natsuyume.engine.internal

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import java.util.concurrent.TimeUnit

/**
 * Minimal event-wait and wakeup seam used by [MpvEventReader] so reader lifecycle,
 * concurrency, wakeup races, and failure handling can be tested deterministically
 * without loading `libmpv`.
 */
internal interface MpvEventSource {
    fun waitEvent(timeoutSeconds: Double, outEvent: MpvRawEvent): EngineResult<Unit>
    fun wakeup(): Boolean
}

/**
 * Immutable copy of one [MpvRawEvent] captured on the reader thread immediately after
 * [MpvEventSource.waitEvent] returns.
 *
 * Carries raw `libmpv` fields without interpreting events into playback state or
 * correlating requests. No native pointers or mutable DTO references escape the reader.
 */
internal data class MpvEventSnapshot(
    val eventId: Int,
    val errorCode: Int,
    val replyUserdata: Long,
    val hasEntryId: Boolean,
    val entryId: Long,
    val endReason: Int,
    val endErrorCode: Int,
    val propertyFormat: Int,
    val propertyName: String?,
    val flagValue: Boolean,
    val int64Value: Long,
    val doubleValue: Double,
    val commandResultFormat: Int,
    val commandResultSummary: String?,
    val commandResultTruncated: Boolean,
    val hasLoadfileEntryId: Boolean,
    val loadfileEntryId: Long,
)

internal fun MpvRawEvent.toSnapshot(): MpvEventSnapshot = MpvEventSnapshot(
    eventId = eventId,
    errorCode = errorCode,
    replyUserdata = replyUserdata,
    hasEntryId = hasEntryId,
    entryId = entryId,
    endReason = endReason,
    endErrorCode = endErrorCode,
    propertyFormat = propertyFormat,
    propertyName = propertyName,
    flagValue = flagValue,
    int64Value = int64Value,
    doubleValue = doubleValue,
    commandResultFormat = commandResultFormat,
    commandResultSummary = commandResultSummary,
    commandResultTruncated = commandResultTruncated,
    hasLoadfileEntryId = hasLoadfileEntryId,
    loadfileEntryId = loadfileEntryId,
)

internal enum class MpvEventReaderState {
    Idle,
    Starting,
    Running,
    Stopping,
    Stopped,
    Failed,
}

/**
 * Terminal outcome recorded when [MpvEventReader] exits.
 *
 * Once recorded, [MpvEventReader.stop] never erases or overwrites a terminal failure.
 */
internal sealed interface MpvEventReaderExit {
    data object Stopped : MpvEventReaderExit
    data object ShutdownEventReceived : MpvEventReaderExit
    data class Error(
        val error: EngineError,
        val callbackFailure: Throwable? = null,
    ) : MpvEventReaderExit
    data class UnexpectedFailure(val throwable: Throwable) : MpvEventReaderExit
}

/**
 * Dedicated, single-shot, Kotlin-owned event-reader thread for a single [MpvEventSource].
 *
 * Threading & shutdown invariants:
 * - At most one reader thread is ever started per instance (preserving `libmpv`'s
 *   single-waiter requirement on `mpv_wait_event()`).
 * - Normal shutdown requires calling [stop] before `session.destroy()`.
 * - [lock] is a strict leaf lock: never held during `waitEvent()`, `wakeup()`,
 *   `thread.start()`, `thread.join()`, [onEvent], or [onTerminated].
 * - [onEvent] and [onTerminated] must not synchronously initiate Engine shutdown or
 *   call `session.destroy()`. Self-thread [stop] calls fail fast with
 *   [EngineError.InvalidState] without self-joining.
 * - `stopRequested = true` is written before calling [MpvEventSource.wakeup] so a
 *   woken reader observes the stop request (relying on `libmpv`'s sticky wakeup latch
 *   for pre-entry races).
 * - Unexpected [EngineError.InvalidState] returns when [stop] was not requested are
 *   recorded as terminal failures rather than clean stops.
 * - Terminal failures are preserved permanently; subsequent [stop] calls do not erase them.
 * - [MPV_EVENT_NONE] is filtered internally. [MPV_EVENT_QUEUE_OVERFLOW] is delivered and
 *   the loop continues. [MPV_EVENT_SHUTDOWN] is delivered once and exits cleanly.
 */
internal class MpvEventReader(
    private val source: MpvEventSource,
    private val onEvent: (MpvEventSnapshot) -> Unit,
    private val onTerminated: ((MpvEventReaderExit) -> Unit)? = null,
    private val waitTimeoutSeconds: Double = DEFAULT_WAIT_TIMEOUT_SECONDS,
    private val stopJoinTimeoutMs: Long = DEFAULT_STOP_JOIN_TIMEOUT_MS,
) {
    init {
        require(
            waitTimeoutSeconds.isFinite() &&
                waitTimeoutSeconds > 0.0 &&
                waitTimeoutSeconds <= MpvNativeBridge.MAX_WAIT_TIMEOUT_SECONDS,
        ) {
            "Event reader wait timeout must be finite and within (0.0..${MpvNativeBridge.MAX_WAIT_TIMEOUT_SECONDS}]: $waitTimeoutSeconds"
        }
        require(stopJoinTimeoutMs > 0L) {
            "Event reader stop join timeout must be positive: $stopJoinTimeoutMs"
        }
    }

    private val lock = LifecycleMonitor()

    // Guarded by lock
    private var state: MpvEventReaderState = MpvEventReaderState.Idle
    private var stopRequested: Boolean = false
    private var startInFlight: Boolean = false
    private var readerThread: Thread? = null
    private var terminalExit: MpvEventReaderExit? = null
    private var readerFinished: Boolean = false

    fun currentState(): MpvEventReaderState = lock.withLock { state }

    fun terminalExit(): MpvEventReaderExit? = lock.withLock { terminalExit }

    /**
     * Starts the dedicated daemon event-reader thread exactly once.
     *
     * Must only be called after the underlying `libmpv` session has been initialized.
     * If [Thread.start] throws, records [MpvEventReaderExit.UnexpectedFailure], moves
     * to [MpvEventReaderState.Failed], and rethrows untouched.
     */
    fun start(): EngineResult<Unit> {
        var rejection: EngineResult.Failure? = null
        val thread = lock.withLock {
            if (state !== MpvEventReaderState.Idle) {
                rejection = EngineResult.Failure(
                    EngineError.InvalidState(
                        currentState = state.name,
                        operation = "start",
                        message = "Cannot start event reader while state is ${state.name}",
                    ),
                )
                null
            } else {
                val created = Thread(::runLoop, READER_THREAD_NAME).apply {
                    isDaemon = true
                }
                state = MpvEventReaderState.Starting
                startInFlight = true
                readerThread = created
                created
            }
        }
        val earlyFailure = rejection
        if (earlyFailure != null) {
            return earlyFailure
        }
        val startedThread = checkNotNull(thread)

        try {
            startedThread.start()
        } catch (t: Throwable) {
            lock.withLock {
                startInFlight = false
                readerThread = null
                readerFinished = true
                terminalExit = MpvEventReaderExit.UnexpectedFailure(t)
                state = MpvEventReaderState.Failed
                lock.signalAll()
            }
            throw t
        }

        lock.withLock {
            startInFlight = false
            lock.signalAll()
        }
        return EngineResult.Success(Unit)
    }

    /**
     * Requests the reader to exit, wakes up any blocked `waitEvent()` call, and waits
     * up to [stopJoinTimeoutMs] for the reader thread (including [onTerminated]) to finish.
     *
     * Safe to call before [start], concurrently, or repeatedly. Never erases a previously
     * recorded terminal failure. If called from the reader thread itself, requests stop,
     * issues best-effort wakeup, and returns [EngineError.InvalidState] without self-joining.
     */
    fun stop(): EngineResult<Unit> {
        val caller = Thread.currentThread()

        val selfStop = lock.withLock {
            val active = readerThread
            if (active != null && active === caller) {
                stopRequested = true
                if (state === MpvEventReaderState.Starting || state === MpvEventReaderState.Running) {
                    state = MpvEventReaderState.Stopping
                }
                lock.signalAll()
                true
            } else {
                false
            }
        }
        if (selfStop) {
            try {
                source.wakeup()
            } catch (_: Throwable) {
                // Best-effort wakeup on self-stop; return InvalidState below so caller knows join was skipped.
            }
            return EngineResult.Failure(
                EngineError.InvalidState(
                    currentState = "ReaderThread",
                    operation = "stop",
                    message = "Reentrant stop() from event reader thread is not supported",
                ),
            )
        }

        var idleStopped = false
        var targetThread: Thread? = null
        var shouldWakeup = false
        lock.withLock {
            stopRequested = true
            when (state) {
                MpvEventReaderState.Idle -> {
                    terminalExit = MpvEventReaderExit.Stopped
                    readerFinished = true
                    state = MpvEventReaderState.Stopped
                    idleStopped = true
                    lock.signalAll()
                }

                MpvEventReaderState.Starting,
                MpvEventReaderState.Running,
                -> {
                    state = MpvEventReaderState.Stopping
                    lock.signalAll()
                }

                MpvEventReaderState.Stopping,
                MpvEventReaderState.Stopped,
                MpvEventReaderState.Failed,
                -> Unit
            }

            if (!idleStopped) {
                // Wait for an in-flight Thread.start() so Thread.join() never returns early on a NEW thread.
                lock.awaitUntil { !startInFlight }
                targetThread = readerThread
                shouldWakeup = targetThread != null && !readerFinished
            }
        }

        val threadToJoin = targetThread ?: return EngineResult.Success(Unit)

        var wakeupThrown: Throwable? = null
        if (shouldWakeup) {
            try {
                source.wakeup()
            } catch (t: Throwable) {
                wakeupThrown = t
            }
        }

        val joined = joinBounded(threadToJoin, stopJoinTimeoutMs)
        if (!joined) {
            val timeoutError = EngineError.Resource(
                resource = READER_THREAD_NAME,
                message = "Timed out after ${stopJoinTimeoutMs}ms waiting for event reader thread to stop",
            )
            if (wakeupThrown != null) {
                val timeoutException = IllegalStateException(timeoutError.message)
                addSuppressedSafely(wakeupThrown, timeoutException)
                throw wakeupThrown
            }
            return EngineResult.Failure(timeoutError)
        }

        lock.withLock {
            if (readerThread === threadToJoin) {
                readerThread = null
            }
            lock.signalAll()
        }

        if (wakeupThrown != null) {
            throw wakeupThrown
        }
        return EngineResult.Success(Unit)
    }

    private fun runLoop() {
        val rawEvent = MpvRawEvent()
        var exit: MpvEventReaderExit? = null

        val shouldStartLoop = lock.withLock {
            if (stopRequested) {
                false
            } else {
                state = MpvEventReaderState.Running
                lock.signalAll()
                true
            }
        }

        try {
            if (!shouldStartLoop) {
                exit = MpvEventReaderExit.Stopped
            } else {
                while (true) {
                    if (isStopRequested()) {
                        exit = MpvEventReaderExit.Stopped
                        break
                    }

                    val waitResult = source.waitEvent(waitTimeoutSeconds, rawEvent)
                    if (waitResult is EngineResult.Failure) {
                        val stopping = isStopRequested()
                        exit = if (stopping && waitResult.error is EngineError.InvalidState) {
                            MpvEventReaderExit.Stopped
                        } else {
                            MpvEventReaderExit.Error(waitResult.error)
                        }
                        break
                    }

                    if (rawEvent.eventId == MpvNativeBridge.MPV_EVENT_NONE) {
                        continue
                    }

                    if (isStopRequested()) {
                        exit = MpvEventReaderExit.Stopped
                        break
                    }

                    val snapshot = rawEvent.toSnapshot()
                    onEvent(snapshot)

                    if (snapshot.eventId == MpvNativeBridge.MPV_EVENT_SHUTDOWN) {
                        exit = MpvEventReaderExit.ShutdownEventReceived
                        break
                    }
                }
            }
        } catch (t: Throwable) {
            exit = MpvEventReaderExit.UnexpectedFailure(t)
        } finally {
            val recordedExit = exit ?: MpvEventReaderExit.Stopped
            val terminalState = when (recordedExit) {
                MpvEventReaderExit.Stopped,
                MpvEventReaderExit.ShutdownEventReceived,
                -> MpvEventReaderState.Stopped

                is MpvEventReaderExit.Error,
                is MpvEventReaderExit.UnexpectedFailure,
                -> MpvEventReaderState.Failed
            }

            lock.withLock {
                if (terminalExit == null) {
                    terminalExit = recordedExit
                    state = terminalState
                }
                lock.signalAll()
            }

            val callback = onTerminated
            if (callback != null) {
                try {
                    callback(recordedExit)
                } catch (callbackThrown: Throwable) {
                    lock.withLock {
                        when (val current = terminalExit) {
                            is MpvEventReaderExit.UnexpectedFailure -> {
                                addSuppressedSafely(current.throwable, callbackThrown)
                            }

                            is MpvEventReaderExit.Error -> {
                                val existingCallbackFailure = current.callbackFailure
                                if (existingCallbackFailure == null) {
                                    terminalExit = current.copy(callbackFailure = callbackThrown)
                                } else {
                                    addSuppressedSafely(existingCallbackFailure, callbackThrown)
                                }
                            }

                            MpvEventReaderExit.Stopped,
                            MpvEventReaderExit.ShutdownEventReceived,
                            null,
                            -> {
                                terminalExit = MpvEventReaderExit.UnexpectedFailure(callbackThrown)
                                state = MpvEventReaderState.Failed
                            }
                        }
                        lock.signalAll()
                    }
                }
            }

            lock.withLock {
                readerFinished = true
                lock.signalAll()
            }
        }
    }

    private fun isStopRequested(): Boolean = lock.withLock { stopRequested }

    private fun joinBounded(thread: Thread, timeoutMs: Long): Boolean {
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var interrupted = false
        try {
            while (thread.isAlive) {
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) {
                    return false
                }
                val millis = remainingNs / 1_000_000L
                val nanos = (remainingNs % 1_000_000L).toInt()
                try {
                    thread.join(millis, nanos)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            return true
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun addSuppressedSafely(target: Throwable, suppressed: Throwable) {
        if (target !== suppressed) {
            target.addSuppressed(suppressed)
        }
    }

    internal companion object {
        const val DEFAULT_WAIT_TIMEOUT_SECONDS = 1.0
        const val DEFAULT_STOP_JOIN_TIMEOUT_MS = 6_000L
        const val READER_THREAD_NAME = "natsuyume-mpv-event-reader"
    }
}
