package com.natsuyume.engine.internal

import com.natsuyume.engine.error.EngineResult

/**
 * Deterministic test double for [PlaybackBackend] shared across `commonTest` and `jvmTest`.
 *
 * Records submitted commands with their caller-assigned `requestId` values, allows tests to
 * inject [BackendEvent] observations immediately or via an explicit delayed queue, and never
 * mutates [PlaybackStateStore] directly.
 *
 * Internal state is guarded by [LifecycleMonitor], which is always released before invoking
 * [onSubmit] or delivering events to the registered [BackendEventListener].
 */
internal class FakePlaybackBackend(
    private val onSubmit: (requestId: Long, command: PlaybackCommand) -> EngineResult<Unit> = { _, _ ->
        EngineResult.Success(Unit)
    },
) : PlaybackBackend {
    data class RecordedCommand(
        val requestId: Long,
        val command: PlaybackCommand,
    )

    private val lock = LifecycleMonitor()

    // Guarded by lock
    private val commands = mutableListOf<RecordedCommand>()
    private val delayedEvents = mutableListOf<BackendEvent>()
    private var eventListener: BackendEventListener? = null

    override fun submit(requestId: Long, command: PlaybackCommand): EngineResult<Unit> {
        require(requestId > 0L) { "Submitted requestId must be positive: $requestId" }
        lock.withLock {
            commands.add(RecordedCommand(requestId = requestId, command = command))
        }
        return onSubmit(requestId, command)
    }

    override fun setEventListener(listener: BackendEventListener?) {
        lock.withLock {
            eventListener = listener
        }
    }

    fun recordedCommands(): List<RecordedCommand> = lock.withLock {
        commands.toList()
    }

    fun hasEventListener(): Boolean = lock.withLock {
        eventListener != null
    }

    /**
     * Delivers [event] immediately to the currently registered listener, outside [lock].
     * Returns `true` if a listener was registered and invoked.
     */
    fun emit(event: BackendEvent): Boolean {
        val listener = lock.withLock { eventListener } ?: return false
        listener.onEvent(event)
        return true
    }

    /**
     * Enqueues [event] to simulate a delayed backend observation until [flushDelayed] runs.
     */
    fun queueDelayed(event: BackendEvent) {
        lock.withLock {
            delayedEvents.add(event)
        }
    }

    /**
     * Delivers all queued delayed events in FIFO order to the currently registered listener.
     * If no listener is registered, queued events are retained and `0` is returned.
     * Returns the number of events delivered.
     */
    fun flushDelayed(): Int {
        val (toDeliver, listener) = lock.withLock {
            val activeListener = eventListener ?: return@withLock emptyList<BackendEvent>() to null
            val snapshot = delayedEvents.toList()
            delayedEvents.clear()
            snapshot to activeListener
        }
        if (listener == null) {
            return 0
        }
        for (event in toDeliver) {
            listener.onEvent(event)
        }
        return toDeliver.size
    }
}
