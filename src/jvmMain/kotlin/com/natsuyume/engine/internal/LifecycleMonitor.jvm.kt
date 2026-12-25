package com.natsuyume.engine.internal

internal actual class LifecycleMonitor {
    private val lock = Object()

    actual fun <T> withLock(block: () -> T): T = synchronized(lock) {
        block()
    }

    actual fun awaitUntil(predicate: () -> Boolean) {
        var interrupted = false
        try {
            while (!predicate()) {
                try {
                    lock.wait()
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt()
            }
        }
    }

    actual fun signalAll() {
        lock.notifyAll()
    }

    actual fun currentThread(): Any = Thread.currentThread()
}
