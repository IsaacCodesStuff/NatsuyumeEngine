package com.natsuyume.engine.internal

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.model.PlaybackPosition
import com.natsuyume.engine.model.TrackRef
import com.natsuyume.engine.state.EngineLifecycleState
import com.natsuyume.engine.state.PlaybackState

/**
 * Serializes non-suspending playback command submissions against M4's authoritative
 * [PlaybackStateStore] and an internal [PlaybackBackend].
 *
 * Synchronization invariants:
 * - Only one command execution is active at a time (`commandInFlight == true`), guaranteeing
 *   that [PlaybackStateStore.beginLoading] generation allocation and [PlaybackBackend.submit]
 *   occur in strict order across concurrent callers.
 * - `commandLock` is a strict leaf lock used only to acquire/release the single-owner command
 *   slot, manage `closing`/`closed`, and allocate positive `requestId` values. It is **never**
 *   held while calling [PlaybackStateStore], `Engine`'s lifecycle monitor, `StateFlow`
 *   publication callbacks, or [PlaybackBackend.submit].
 * - [PlaybackStateStore] remains the sole authoritative owner of playback state and
 *   generations; command submission success never fabricates a state transition.
 * - Reentrant command or [close] calls from the active command owner thread are rejected
 *   immediately with [EngineError.InvalidState] without deadlocking.
 */
internal class PlaybackCoordinator internal constructor(
    private val stateStore: PlaybackStateStore,
    private val backend: PlaybackBackend,
    initialLastRequestId: Long = 0L,
) {
    init {
        require(initialLastRequestId >= 0L) {
            "Initial last request id must not be negative: $initialLastRequestId"
        }
    }

    private val commandLock = LifecycleMonitor()

    // Guarded by commandLock
    private var commandInFlight: Boolean = false
    private var commandOwner: Any? = null
    private var closing: Boolean = false
    private var closed: Boolean = false
    private var lastRequestId: Long = initialLastRequestId

    /**
     * Allocates a new playback generation in [PlaybackStateStore] and submits a
     * [PlaybackCommand.Load] request with auto-play enabled.
     *
     * Returns the backend submission outcome only. On submission failure after generation
     * allocation, transitions that generation to [PlaybackState.Failed]. If submission throws
     * an unexpected exception, attempts to roll the generation back to [PlaybackState.Idle]
     * without fabricating an [EngineError], then rethrows the original exception.
     */
    fun load(track: TrackRef): EngineResult<Unit> = executeCommand("load") {
        val initial = stateStore.currentContext()
        if (initial.lifecycleState !== EngineLifecycleState.Ready) {
            return@executeCommand invalidLifecycle("load", initial.lifecycleState)
        }

        ensureRequestIdAvailable()

        val loadResult = stateStore.beginLoading(track)
        if (loadResult is EngineResult.Failure) {
            return@executeCommand loadResult
        }
        val generation = (loadResult as EngineResult.Success<Long>).value

        val postAlloc = stateStore.currentContext()
        if (postAlloc.lifecycleState !== EngineLifecycleState.Ready) {
            return@executeCommand invalidLifecycle("load", postAlloc.lifecycleState)
        }
        val closedState = closedStateIfClosingOrClosed()
        if (closedState != null) {
            stateStore.transitionTo(generation, PlaybackState.Idle)
            return@executeCommand invalidClosed("load", closedState)
        }

        val requestId = allocateRequestId()
        val command = PlaybackCommand.Load(
            generation = generation,
            track = track,
            autoPlay = true,
        )
        val submitResult = try {
            backend.submit(requestId, command)
        } catch (t: Throwable) {
            try {
                stateStore.transitionTo(generation, PlaybackState.Idle)
            } catch (rollback: Throwable) {
                if (t !== rollback) {
                    t.addSuppressed(rollback)
                }
            }
            throw t
        }

        if (submitResult is EngineResult.Failure) {
            stateStore.transitionTo(
                expectedGeneration = generation,
                next = PlaybackState.Failed(track = track, error = submitResult.error),
            )
        }
        submitResult
    }

    /**
     * Submits a [PlaybackCommand.Play] request for the active session.
     *
     * Does not transition M4 to [PlaybackState.Playing] on submission success.
     */
    fun play(): EngineResult<Unit> = executeCommand("play") {
        val ctx = stateStore.currentContext()
        if (ctx.lifecycleState !== EngineLifecycleState.Ready) {
            return@executeCommand invalidLifecycle("play", ctx.lifecycleState)
        }
        when (val state = ctx.playbackState) {
            is PlaybackState.Ready,
            is PlaybackState.Playing,
            is PlaybackState.Paused,
            is PlaybackState.Ended,
            -> Unit

            PlaybackState.Idle,
            is PlaybackState.Loading,
            is PlaybackState.Failed,
            -> return@executeCommand invalidPlaybackState("play", state)
        }
        submitForActiveSession("play", PlaybackCommand.Play(generation = ctx.activeGeneration))
    }

    /**
     * Submits a [PlaybackCommand.Pause] request for an active playing or paused session.
     *
     * [PlaybackState.Ready] is rejected with [EngineError.InvalidState] per approved M1/M5
     * contract. Does not transition M4 to [PlaybackState.Paused] on submission success.
     */
    fun pause(): EngineResult<Unit> = executeCommand("pause") {
        val ctx = stateStore.currentContext()
        if (ctx.lifecycleState !== EngineLifecycleState.Ready) {
            return@executeCommand invalidLifecycle("pause", ctx.lifecycleState)
        }
        when (val state = ctx.playbackState) {
            is PlaybackState.Playing,
            is PlaybackState.Paused,
            -> Unit

            PlaybackState.Idle,
            is PlaybackState.Loading,
            is PlaybackState.Ready,
            is PlaybackState.Ended,
            is PlaybackState.Failed,
            -> return@executeCommand invalidPlaybackState("pause", state)
        }
        submitForActiveSession("pause", PlaybackCommand.Pause(generation = ctx.activeGeneration))
    }

    /**
     * Submits a [PlaybackCommand.Stop] request when a session is active, or succeeds
     * idempotently without contacting the backend when already [PlaybackState.Idle].
     *
     * Does not transition M4 to [PlaybackState.Idle] on submission success.
     */
    fun stop(): EngineResult<Unit> = executeCommand("stop") {
        val ctx = stateStore.currentContext()
        if (ctx.lifecycleState !== EngineLifecycleState.Ready) {
            return@executeCommand invalidLifecycle("stop", ctx.lifecycleState)
        }
        if (ctx.playbackState === PlaybackState.Idle) {
            return@executeCommand EngineResult.Success(Unit)
        }
        submitForActiveSession("stop", PlaybackCommand.Stop(generation = ctx.activeGeneration))
    }

    /**
     * Submits an exact absolute [PlaybackCommand.Seek] request for the active session.
     *
     * Does not mutate the playback position in M4 on submission success.
     */
    fun seek(position: PlaybackPosition): EngineResult<Unit> = executeCommand("seek") {
        val ctx = stateStore.currentContext()
        if (ctx.lifecycleState !== EngineLifecycleState.Ready) {
            return@executeCommand invalidLifecycle("seek", ctx.lifecycleState)
        }
        when (val state = ctx.playbackState) {
            is PlaybackState.Ready,
            is PlaybackState.Playing,
            is PlaybackState.Paused,
            -> Unit

            PlaybackState.Idle,
            is PlaybackState.Loading,
            is PlaybackState.Ended,
            is PlaybackState.Failed,
            -> return@executeCommand invalidPlaybackState("seek", state)
        }
        submitForActiveSession(
            operation = "seek",
            command = PlaybackCommand.Seek(
                generation = ctx.activeGeneration,
                position = position,
                exact = true,
            ),
        )
    }

    /**
     * Permanently prevents new command submissions and waits until any active non-reentrant
     * submission finishes. Safe to call repeatedly.
     *
     * If invoked reentrantly from the thread currently executing a command callback, marks
     * the coordinator closed and returns [EngineError.InvalidState] without deadlocking.
     */
    fun close(): EngineResult<Unit> = commandLock.withLock {
        closing = true
        if (commandOwner != null && commandOwner === commandLock.currentThread()) {
            closed = true
            commandLock.signalAll()
            return@withLock EngineResult.Failure(
                EngineError.InvalidState(
                    currentState = "InCommand",
                    operation = "close",
                    message = "Reentrant close from playback command callback is not supported",
                ),
            )
        }
        commandLock.signalAll()
        commandLock.awaitUntil { !commandInFlight }
        closed = true
        commandLock.signalAll()
        EngineResult.Success(Unit)
    }

    private fun executeCommand(
        operation: String,
        block: () -> EngineResult<Unit>,
    ): EngineResult<Unit> {
        val slotFailure = acquireCommandSlot(operation)
        if (slotFailure != null) {
            return slotFailure
        }
        return try {
            block()
        } finally {
            releaseCommandSlot()
        }
    }

    private fun acquireCommandSlot(operation: String): EngineResult.Failure? {
        val currentThread = commandLock.currentThread()
        val rejection = commandLock.withLock<AcquireOutcome> {
            if (commandOwner != null && commandOwner === currentThread) {
                return@withLock AcquireOutcome.Reentrant
            }
            commandLock.awaitUntil { !commandInFlight || closing || closed }
            if (closed) {
                return@withLock AcquireOutcome.Closed("Closed")
            }
            if (closing) {
                return@withLock AcquireOutcome.Closed("Closing")
            }
            commandInFlight = true
            commandOwner = currentThread
            AcquireOutcome.Acquired
        }

        return when (rejection) {
            AcquireOutcome.Acquired -> null
            AcquireOutcome.Reentrant -> EngineResult.Failure(
                EngineError.InvalidState(
                    currentState = "InCommand",
                    operation = operation,
                    message = "Reentrant call to $operation from playback command callback is not supported",
                ),
            )
            is AcquireOutcome.Closed -> {
                val lifecycle = stateStore.currentContext().lifecycleState
                if (lifecycle !== EngineLifecycleState.Ready) {
                    invalidLifecycle(operation, lifecycle)
                } else {
                    invalidClosed(operation, rejection.label)
                }
            }
        }
    }

    private fun releaseCommandSlot() {
        commandLock.withLock {
            commandInFlight = false
            commandOwner = null
            commandLock.signalAll()
        }
    }

    private fun submitForActiveSession(
        operation: String,
        command: PlaybackCommand,
    ): EngineResult<Unit> {
        val recheck = stateStore.currentContext()
        if (recheck.lifecycleState !== EngineLifecycleState.Ready) {
            return invalidLifecycle(operation, recheck.lifecycleState)
        }
        val closedState = closedStateIfClosingOrClosed()
        if (closedState != null) {
            return invalidClosed(operation, closedState)
        }
        val requestId = allocateRequestId()
        return backend.submit(requestId, command)
    }

    private fun closedStateIfClosingOrClosed(): String? = commandLock.withLock {
        when {
            closed -> "Closed"
            closing -> "Closing"
            else -> null
        }
    }

    private fun ensureRequestIdAvailable() {
        commandLock.withLock {
            check(lastRequestId < Long.MAX_VALUE) {
                "Playback request id overflow"
            }
        }
    }

    private fun allocateRequestId(): Long = commandLock.withLock {
        check(lastRequestId < Long.MAX_VALUE) {
            "Playback request id overflow"
        }
        val next = lastRequestId + 1L
        lastRequestId = next
        next
    }

    private fun invalidLifecycle(
        operation: String,
        state: EngineLifecycleState,
    ): EngineResult.Failure = EngineResult.Failure(
        EngineError.InvalidState(
            currentState = lifecycleLabel(state),
            operation = operation,
            message = "Cannot execute '$operation' while Engine lifecycle is ${lifecycleLabel(state)}",
        ),
    )

    private fun invalidPlaybackState(
        operation: String,
        state: PlaybackState,
    ): EngineResult.Failure = EngineResult.Failure(
        EngineError.InvalidState(
            currentState = playbackLabel(state),
            operation = operation,
            message = "Cannot execute '$operation' while playback state is ${playbackLabel(state)}",
        ),
    )

    private fun invalidClosed(
        operation: String,
        stateLabel: String,
    ): EngineResult.Failure = EngineResult.Failure(
        EngineError.InvalidState(
            currentState = stateLabel,
            operation = operation,
            message = "Cannot execute '$operation' while playback coordinator is $stateLabel",
        ),
    )

    private fun lifecycleLabel(target: EngineLifecycleState): String = when (target) {
        EngineLifecycleState.Uninitialized -> "Uninitialized"
        EngineLifecycleState.Initializing -> "Initializing"
        EngineLifecycleState.Ready -> "Ready"
        is EngineLifecycleState.Failed -> "Failed"
        EngineLifecycleState.ShuttingDown -> "ShuttingDown"
        EngineLifecycleState.Shutdown -> "Shutdown"
    }

    private fun playbackLabel(target: PlaybackState): String = when (target) {
        PlaybackState.Idle -> "Idle"
        is PlaybackState.Loading -> "Loading"
        is PlaybackState.Ready -> "Ready"
        is PlaybackState.Playing -> "Playing"
        is PlaybackState.Paused -> "Paused"
        is PlaybackState.Ended -> "Ended"
        is PlaybackState.Failed -> "Failed"
    }

    private sealed interface AcquireOutcome {
        data object Acquired : AcquireOutcome
        data object Reentrant : AcquireOutcome
        data class Closed(val label: String) : AcquireOutcome
    }
}
