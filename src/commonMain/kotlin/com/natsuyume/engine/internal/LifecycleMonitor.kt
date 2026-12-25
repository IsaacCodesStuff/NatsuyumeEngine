package com.natsuyume.engine.internal

/**
 * Minimal platform monitor providing mutual exclusion, condition waiting, notification,
 * and caller-thread identity for lifecycle synchronization and reentrancy detection.
 */
internal expect class LifecycleMonitor() {
    fun <T> withLock(block: () -> T): T

    /**
     * Blocks until [predicate] returns `true`. Must be called while holding this monitor's lock.
     * Implementations must handle spurious wakeups, must not return before [predicate] is `true`,
     * and must preserve thread interruption status once the condition has been met.
     */
    fun awaitUntil(predicate: () -> Boolean)

    /**
     * Wakes all threads waiting on this monitor. Must be called while holding this monitor's lock.
     */
    fun signalAll()

    /**
     * Returns an opaque identity token for the current calling thread.
     */
    fun currentThread(): Any
}
