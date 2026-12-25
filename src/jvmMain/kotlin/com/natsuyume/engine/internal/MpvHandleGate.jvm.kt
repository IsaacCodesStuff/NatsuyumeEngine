package com.natsuyume.engine.internal

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult

/**
 * Minimal native teardown seam used by [MpvHandleGate] so handle lifetime transitions,
 * operation leases, and single-owner destruction can be tested deterministically without
 * loading `libmpv`.
 */
internal interface MpvHandleOps {
    fun wakeup(handle: Long)
    fun terminateDestroy(handle: Long)
}

/**
 * Narrowly scoped lifetime and operation-lease gate protecting a single `mpv_handle*`
 * against concurrent use-after-free during destruction.
 *
 * Lifecycle states:
 * - [State.NoHandle] -> [State.Creating] via [beginCreate]
 * - [State.NoHandle] -> [State.Destroyed] via [destroy] before creation starts
 * - [State.Creating] -> [State.NoHandle] via [abortCreate]
 * - [State.Creating] -> [State.Active] via [finishCreate]
 * - [State.Creating] / [State.Active] -> [State.Closing] via [destroy] (single owner)
 * - [State.Closing] -> [State.Destroyed] (after drain and successful `terminateDestroy`,
 *   or when no handle was created)
 * - [State.Closing] -> [State.DestroyFailed] (if `terminateDestroy` throws; terminal)
 *
 * Synchronization invariants:
 * - `lock` is a strict leaf lock: never held while calling [MpvHandleOps] or caller blocks.
 * - At most one caller ever claims destruction ownership and calls `terminateDestroy`.
 * - Concurrent [destroy] waiters block until the owner reaches [State.Destroyed] or
 *   [State.DestroyFailed], preserving thread interruption status.
 * - A late handle produced while [State.Closing] is handed to the destruction owner via
 *   [finishCreate] so destruction waits for creation and destroys it exactly once.
 * - Ordinary operations require [State.Active]; only closing-capable operations (`wakeup`,
 *   `abortAsyncCommand`) may acquire leases during [State.Closing].
 */
internal class MpvHandleGate(
    private val ops: MpvHandleOps,
) {
    internal enum class State {
        NoHandle,
        Creating,
        Active,
        Closing,
        Destroyed,
        DestroyFailed,
    }

    private val lock = LifecycleMonitor()

    // Guarded by lock
    private var state: State = State.NoHandle
    private var handle: Long = 0L
    private var creating: Boolean = false
    private var inFlightOps: Int = 0
    private var destroyOwned: Boolean = false
    private var destroyFailure: Throwable? = null

    internal fun currentState(): State = lock.withLock { state }

    internal fun beginCreate(): EngineResult<Unit> = lock.withLock {
        if (state !== State.NoHandle || creating) {
            EngineResult.Failure(
                EngineError.InvalidState(
                    currentState = state.name,
                    operation = "create",
                    message = "Cannot create libmpv handle while handle state is ${state.name}",
                ),
            )
        } else {
            state = State.Creating
            creating = true
            EngineResult.Success(Unit)
        }
    }

    /**
     * Completes an in-flight handle creation with a non-zero [createdHandle].
     *
     * Returns `true` if the gate transitioned to [State.Active]. Returns `false` if [destroy]
     * claimed closing ownership concurrently; in that case ownership of [createdHandle] is
     * transferred to the destruction owner, which destroys it as part of cleanup.
     */
    internal fun finishCreate(createdHandle: Long): Boolean = lock.withLock {
        check(creating) { "finishCreate() called without an active beginCreate()" }
        require(createdHandle != 0L) { "Created handle must be non-zero" }
        creating = false
        when (state) {
            State.Creating -> {
                handle = createdHandle
                state = State.Active
                lock.signalAll()
                true
            }

            State.Closing -> {
                handle = createdHandle
                lock.signalAll()
                false
            }

            else -> error("Unexpected handle state during finishCreate(): $state")
        }
    }

    /**
     * Records that an in-flight handle creation returned null or threw before producing a handle.
     */
    internal fun abortCreate() {
        lock.withLock {
            check(creating) { "abortCreate() called without an active beginCreate()" }
            creating = false
            if (state === State.Creating) {
                state = State.NoHandle
            }
            lock.signalAll()
        }
    }

    /**
     * Executes [block] with a leased handle while the gate is [State.Active].
     *
     * Rejects calls in all other states without invoking [block]. Exceptions thrown by [block]
     * release the lease and propagate untouched.
     */
    internal fun <T> withActiveHandle(
        operation: String,
        block: (Long) -> T,
    ): EngineResult<T> {
        var rejection: EngineResult.Failure? = null
        val activeHandle = lock.withLock {
            if (state !== State.Active || handle == 0L) {
                rejection = EngineResult.Failure(
                    EngineError.InvalidState(
                        currentState = state.name,
                        operation = operation,
                        message = "Cannot execute '$operation' while handle state is ${state.name}",
                    ),
                )
                0L
            } else {
                check(inFlightOps < Int.MAX_VALUE) { "In-flight native operation counter overflow" }
                inFlightOps++
                handle
            }
        }
        val earlyFailure = rejection
        if (earlyFailure != null) {
            return earlyFailure
        }
        return try {
            EngineResult.Success(block(activeHandle))
        } finally {
            releaseLease()
        }
    }

    /**
     * Executes [block] with a leased handle while the gate is [State.Active] or [State.Closing].
     *
     * Intended strictly for closing-capable libmpv primitives (`mpv_wakeup`,
     * `mpv_abort_async_command`). Returns `false` without invoking [block] when no handle is
     * available ([State.NoHandle], [State.Creating], [State.Destroyed], [State.DestroyFailed]).
     */
    internal fun withClosingCapableHandle(block: (Long) -> Unit): Boolean {
        val leasedHandle = lock.withLock {
            if ((state !== State.Active && state !== State.Closing) || handle == 0L) {
                0L
            } else {
                check(inFlightOps < Int.MAX_VALUE) { "In-flight native operation counter overflow" }
                inFlightOps++
                handle
            }
        }
        if (leasedHandle == 0L) {
            return false
        }
        return try {
            block(leasedHandle)
            true
        } finally {
            releaseLease()
        }
    }

    /**
     * Destroys the owned handle exactly once after any in-flight creation and leased operations
     * drain. Concurrent callers wait until teardown reaches [State.Destroyed] or
     * [State.DestroyFailed] without invoking native teardown themselves.
     *
     * If `ops.wakeup` throws, cleanup still proceeds to wait and invoke `ops.terminateDestroy`.
     * If `ops.terminateDestroy` throws, the gate transitions to terminal [State.DestroyFailed]
     * (never [State.Destroyed]) and both the owner and waiting callers throw.
     */
    internal fun destroy() {
        var wasActive = false
        val isOwner = lock.withLock<Boolean> {
            when (state) {
                State.Destroyed -> false

                State.DestroyFailed -> throw IllegalStateException(
                    "Native handle destruction previously failed",
                    destroyFailure,
                )

                State.NoHandle -> {
                    state = State.Destroyed
                    destroyOwned = true
                    lock.signalAll()
                    false
                }

                State.Closing -> {
                    lock.awaitUntil { state === State.Destroyed || state === State.DestroyFailed }
                    if (state === State.DestroyFailed) {
                        throw IllegalStateException(
                            "Native handle destruction failed",
                            destroyFailure,
                        )
                    }
                    false
                }

                State.Creating -> {
                    check(!destroyOwned) { "Destruction owner already assigned" }
                    wasActive = false
                    state = State.Closing
                    destroyOwned = true
                    lock.signalAll()
                    true
                }

                State.Active -> {
                    check(!destroyOwned) { "Destruction owner already assigned" }
                    wasActive = true
                    state = State.Closing
                    destroyOwned = true
                    lock.signalAll()
                    true
                }
            }
        }
        if (!isOwner) {
            return
        }

        var firstThrown: Throwable? = null
        if (wasActive) {
            try {
                withClosingCapableHandle { ops.wakeup(it) }
            } catch (t: Throwable) {
                firstThrown = t
            }
        }

        val toDestroy = lock.withLock {
            lock.awaitUntil { !creating && inFlightOps == 0 }
            val extracted = handle
            handle = 0L
            extracted
        }

        if (toDestroy == 0L) {
            lock.withLock {
                state = State.Destroyed
                lock.signalAll()
            }
        } else {
            var teardownThrown: Throwable? = null
            try {
                ops.terminateDestroy(toDestroy)
            } catch (t: Throwable) {
                teardownThrown = t
                if (firstThrown == null) {
                    firstThrown = t
                } else if (firstThrown !== t) {
                    firstThrown.addSuppressed(t)
                }
            } finally {
                lock.withLock {
                    if (teardownThrown != null) {
                        destroyFailure = teardownThrown
                        state = State.DestroyFailed
                    } else {
                        state = State.Destroyed
                    }
                    lock.signalAll()
                }
            }
        }

        if (firstThrown != null) {
            throw firstThrown
        }
    }

    private fun releaseLease() {
        lock.withLock {
            check(inFlightOps > 0) { "In-flight native operation counter underflow" }
            inFlightOps--
            if (inFlightOps == 0) {
                lock.signalAll()
            }
        }
    }
}

/**
 * Encodes a media path as standard non-empty UTF-8 bytes without embedded NUL (`0x00`).
 *
 * Used for transporting arbitrary media paths across JNI as `jbyteArray` instead of relying
 * on JNI modified UTF-8 or the bootstrap ASCII-only validator.
 */
internal fun encodeUtf8NonNulPath(path: String): EngineResult<ByteArray> {
    if (path.isBlank()) {
        return EngineResult.Failure(
            EngineError.InvalidArgument(
                parameter = "path",
                message = "Media path must not be blank",
            ),
        )
    }
    if (path.indexOf('\u0000') >= 0) {
        return EngineResult.Failure(
            EngineError.InvalidArgument(
                parameter = "path",
                message = "Media path must not contain embedded NUL characters",
            ),
        )
    }
    val bytes = try {
        path.encodeToByteArray(throwOnInvalidSequence = true)
    } catch (e: CharacterCodingException) {
        return EngineResult.Failure(
            EngineError.InvalidArgument(
                parameter = "path",
                message = "Media path contains malformed UTF-16 sequence and cannot be strictly encoded as UTF-8",
                cause = e,
            ),
        )
    }
    if (bytes.isEmpty()) {
        return EngineResult.Failure(
            EngineError.InvalidArgument(
                parameter = "path",
                message = "Encoded UTF-8 media path must not be empty",
            ),
        )
    }
    for (b in bytes) {
        if (b == 0.toByte()) {
            return EngineResult.Failure(
                EngineError.InvalidArgument(
                    parameter = "path",
                    message = "Encoded UTF-8 media path must not contain embedded NUL bytes",
                ),
            )
        }
    }
    return EngineResult.Success(bytes)
}
