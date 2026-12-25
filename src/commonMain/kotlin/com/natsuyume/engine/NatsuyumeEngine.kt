package com.natsuyume.engine

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.internal.EngineResource
import com.natsuyume.engine.internal.LifecycleMonitor
import com.natsuyume.engine.internal.PlaybackStateStore
import com.natsuyume.engine.internal.createDefaultEngineResources
import com.natsuyume.engine.logging.LogLevel
import com.natsuyume.engine.model.EngineConfig
import com.natsuyume.engine.state.EngineLifecycleState
import com.natsuyume.engine.state.PlaybackSnapshot
import kotlinx.coroutines.flow.StateFlow

/**
 * Owns the lifecycle and internal resources of a single NatsuyumeEngine instance.
 *
 * Lifecycle transitions are synchronous and serialized by an instance-local monitor.
 * [EngineLifecycleState.Shutdown] is permanent for this instance; repeated [shutdown]
 * calls are idempotent no-ops, and concurrent [shutdown] calls wait until teardown
 * completes and [lifecycleState] reaches [EngineLifecycleState.Shutdown].
 */
class NatsuyumeEngine internal constructor(
    val config: EngineConfig,
    private val resources: List<EngineResource>,
) {
    constructor(config: EngineConfig = EngineConfig()) : this(
        config = config,
        resources = createDefaultEngineResources(config),
    )

    private val monitor = LifecycleMonitor()

    // Guarded by monitor
    private var state: EngineLifecycleState = EngineLifecycleState.Uninitialized
    private var shutdownRequested: Boolean = false
    private var cleanupInProgress: Boolean = false
    private var callbackOwner: Any? = null
    private val attemptedResources: MutableList<EngineResource> = mutableListOf()

    internal val stateStore: PlaybackStateStore = PlaybackStateStore(
        monitor = monitor,
        lifecycleStateProvider = { state },
    )

    /**
     * Narrowly scoped internal hook invoked outside [monitor] immediately after a concurrent
     * [shutdown] registers its wait request. Used by concurrency tests to establish ordering
     * deterministically without arbitrary sleeps.
     */
    internal var onShutdownWaiting: (() -> Unit)? = null

    val lifecycleState: EngineLifecycleState
        get() = monitor.withLock { state }

    val playbackSnapshot: StateFlow<PlaybackSnapshot>
        get() = stateStore.snapshot

    fun initialize(): EngineResult<Unit> {
        var shouldPublish = false
        val earlyFailure = monitor.withLock<EngineResult<Unit>?> {
            val reentrant = reentrancyFailureLocked("initialize")
            if (reentrant != null) {
                reentrant
            } else if (state !== EngineLifecycleState.Uninitialized) {
                EngineResult.Failure(
                    EngineError.InvalidState(
                        currentState = stateLabel(state),
                        operation = "initialize",
                        message = "Cannot initialize Engine while in state ${stateLabel(state)}",
                    ),
                )
            } else {
                shouldPublish = transitionToLocked(EngineLifecycleState.Initializing)
                null
            }
        }
        if (earlyFailure != null) {
            return earlyFailure
        }
        if (shouldPublish) {
            stateStore.publishLatest()
        }

        val currentThread = monitor.currentThread()
        var initFailure: EngineError? = null

        try {
            for (resource in resources) {
                var abortForShutdown = false
                monitor.withLock {
                    if (shutdownRequested) {
                        abortForShutdown = true
                    } else {
                        attemptedResources.add(resource)
                        callbackOwner = currentThread
                    }
                }
                if (abortForShutdown) {
                    break
                }

                val result = try {
                    resource.initialize()
                } finally {
                    monitor.withLock {
                        callbackOwner = null
                    }
                }

                if (result is EngineResult.Failure) {
                    initFailure = result.error
                    break
                }
            }
        } catch (t: Throwable) {
            var shouldPublishRollback = false
            val toRelease = monitor.withLock {
                shouldPublishRollback = if (shutdownRequested) {
                    transitionToLocked(EngineLifecycleState.ShuttingDown)
                } else {
                    transitionToLocked(
                        EngineLifecycleState.Failed(
                            EngineError.Initialization(
                                message = t.message ?: "Unexpected exception during initialization",
                                cause = t,
                            ),
                        ),
                    )
                }
                cleanupInProgress = true
                drainAttemptedResourcesLocked()
            }

            var finalizedPublish = false
            try {
                try {
                    if (shouldPublishRollback) {
                        stateStore.publishLatest()
                    }
                } finally {
                    releaseAll(toRelease, primaryThrowable = t)
                }
            } finally {
                monitor.withLock {
                    finalizedPublish = finalizeAfterCleanupLocked()
                }
                if (finalizedPublish) {
                    stateStore.publishLatest()
                }
            }
            throw t
        }

        var toRelease: List<EngineResource> = emptyList()
        var needsRollback = false
        var shouldPublishOutcome = false

        monitor.withLock {
            if (initFailure != null) {
                shouldPublishOutcome = if (shutdownRequested) {
                    transitionToLocked(EngineLifecycleState.ShuttingDown)
                } else {
                    transitionToLocked(EngineLifecycleState.Failed(initFailure))
                }
                cleanupInProgress = true
                toRelease = drainAttemptedResourcesLocked()
                needsRollback = true
            } else if (shutdownRequested) {
                shouldPublishOutcome = transitionToLocked(EngineLifecycleState.ShuttingDown)
                cleanupInProgress = true
                toRelease = drainAttemptedResourcesLocked()
                needsRollback = true
            } else {
                shouldPublishOutcome = transitionToLocked(EngineLifecycleState.Ready)
                monitor.signalAll()
            }
        }

        if (!needsRollback) {
            if (shouldPublishOutcome) {
                stateStore.publishLatest()
            }
            logIfEnabled(LogLevel.INFO, "Engine initialized")
            return EngineResult.Success(Unit)
        }

        var finalizedPublish = false
        var cleanupOutcome: CleanupOutcome? = null
        try {
            try {
                if (shouldPublishOutcome) {
                    stateStore.publishLatest()
                }
            } finally {
                cleanupOutcome = releaseAll(toRelease, primaryThrowable = null)
            }
        } finally {
            monitor.withLock {
                finalizedPublish = finalizeAfterCleanupLocked()
            }
            if (finalizedPublish) {
                stateStore.publishLatest()
            }
        }
        val cleanup = checkNotNull(cleanupOutcome)

        if (cleanup.firstThrown != null) {
            if (initFailure != null) {
                logIfEnabled(
                    LogLevel.ERROR,
                    "Initialization error superseded by unexpected cleanup exception: ${initFailure.message}",
                    initFailure.cause,
                )
            }
            throw cleanup.firstThrown
        }

        return if (initFailure != null) {
            EngineResult.Failure(initFailure)
        } else {
            logIfEnabled(LogLevel.WARN, "Initialization aborted by shutdown")
            EngineResult.Failure(
                EngineError.InvalidState(
                    currentState = "ShuttingDown",
                    operation = "initialize",
                    message = "Initialization aborted by shutdown",
                ),
            )
        }
    }

    fun shutdown(): EngineResult<Unit> {
        var shouldWait = false
        var waitHook: (() -> Unit)? = null
        var toRelease: List<EngineResource> = emptyList()
        var ownsCleanup = false
        var shouldPublishShutdown = false
        var publishOnEarlyReturn = false

        val earlyResult = monitor.withLock<EngineResult<Unit>?> {
            val reentrant = reentrancyFailureLocked("shutdown")
            if (reentrant != null) {
                reentrant
            } else {
                when (state) {
                    EngineLifecycleState.Uninitialized -> {
                        shutdownRequested = true
                        shouldPublishShutdown = transitionToLocked(EngineLifecycleState.Shutdown)
                        publishOnEarlyReturn = shouldPublishShutdown
                        monitor.signalAll()
                        EngineResult.Success(Unit)
                    }

                    EngineLifecycleState.Initializing -> {
                        shutdownRequested = true
                        waitHook = onShutdownWaiting
                        shouldWait = true
                        null
                    }

                    EngineLifecycleState.Ready -> {
                        shutdownRequested = true
                        cleanupInProgress = true
                        shouldPublishShutdown = transitionToLocked(EngineLifecycleState.ShuttingDown)
                        toRelease = drainAttemptedResourcesLocked()
                        ownsCleanup = true
                        null
                    }

                    is EngineLifecycleState.Failed -> {
                        if (cleanupInProgress) {
                            shutdownRequested = true
                            waitHook = onShutdownWaiting
                            shouldWait = true
                        } else {
                            shutdownRequested = true
                            cleanupInProgress = true
                            shouldPublishShutdown = transitionToLocked(EngineLifecycleState.ShuttingDown)
                            toRelease = drainAttemptedResourcesLocked()
                            ownsCleanup = true
                        }
                        null
                    }

                    EngineLifecycleState.ShuttingDown -> {
                        waitHook = onShutdownWaiting
                        shouldWait = true
                        null
                    }

                    EngineLifecycleState.Shutdown -> {
                        publishOnEarlyReturn = true
                        EngineResult.Success(Unit)
                    }
                }
            }
        }
        if (earlyResult != null) {
            if (publishOnEarlyReturn) {
                stateStore.publishLatest()
            }
            return earlyResult
        }

        if (shouldWait) {
            try {
                waitHook?.invoke()
            } catch (t: Throwable) {
                logIfEnabled(
                    LogLevel.ERROR,
                    "Unexpected exception in internal shutdown wait hook",
                    t,
                )
            }
            monitor.withLock {
                monitor.awaitUntil { state === EngineLifecycleState.Shutdown }
            }
            stateStore.publishLatest()
            return EngineResult.Success(Unit)
        }

        check(ownsCleanup)
        var finalizedPublish = false
        var cleanupOutcome: CleanupOutcome? = null
        try {
            try {
                if (shouldPublishShutdown) {
                    stateStore.publishLatest()
                }
            } finally {
                cleanupOutcome = releaseAll(toRelease, primaryThrowable = null)
            }
        } finally {
            monitor.withLock {
                finalizedPublish = finalizeAfterCleanupLocked()
            }
            if (finalizedPublish) {
                stateStore.publishLatest()
            }
        }
        val cleanup = checkNotNull(cleanupOutcome)

        if (cleanup.firstThrown != null) {
            throw cleanup.firstThrown
        }
        if (cleanup.firstError != null) {
            return EngineResult.Failure(cleanup.firstError)
        }
        logIfEnabled(LogLevel.INFO, "Engine shut down")
        return EngineResult.Success(Unit)
    }

    private fun releaseAll(
        toRelease: List<EngineResource>,
        primaryThrowable: Throwable?,
    ): CleanupOutcome {
        var firstError: EngineError? = null
        var firstThrown: Throwable? = primaryThrowable
        val currentThread = monitor.currentThread()

        for (resource in toRelease) {
            monitor.withLock {
                callbackOwner = currentThread
            }
            val result: EngineResult<Unit>? = try {
                resource.release()
            } catch (t: Throwable) {
                logIfEnabled(
                    LogLevel.ERROR,
                    "Unexpected exception while releasing resource '${resource.name}'",
                    t,
                )
                if (firstThrown == null) {
                    firstThrown = t
                } else {
                    addSuppressedSafely(firstThrown, t)
                }
                null
            } finally {
                monitor.withLock {
                    callbackOwner = null
                }
            }

            if (result is EngineResult.Failure) {
                logIfEnabled(
                    LogLevel.ERROR,
                    "Failed to release resource '${resource.name}': ${result.error.message}",
                    result.error.cause,
                )
                if (firstError == null) {
                    firstError = result.error
                }
            }
        }

        return CleanupOutcome(
            firstError = firstError,
            firstThrown = if (primaryThrowable != null) null else firstThrown,
        )
    }

    private fun finalizeAfterCleanupLocked(): Boolean {
        cleanupInProgress = false
        var changed = false
        if (state === EngineLifecycleState.ShuttingDown) {
            changed = transitionToLocked(EngineLifecycleState.Shutdown)
        } else if (state is EngineLifecycleState.Failed && shutdownRequested) {
            val toShuttingDown = transitionToLocked(EngineLifecycleState.ShuttingDown)
            val toShutdown = transitionToLocked(EngineLifecycleState.Shutdown)
            changed = toShuttingDown || toShutdown
        }
        monitor.signalAll()
        return changed
    }

    private fun drainAttemptedResourcesLocked(): List<EngineResource> {
        val drained = attemptedResources.asReversed().toList()
        attemptedResources.clear()
        return drained
    }

    private fun transitionToLocked(next: EngineLifecycleState): Boolean {
        check(state.canTransitionTo(next)) {
            "Invalid lifecycle transition from ${stateLabel(state)} to ${stateLabel(next)}"
        }
        val changed = stateStore.onLifecycleChangedLocked(next)
        state = next
        return changed
    }

    private fun reentrancyFailureLocked(operation: String): EngineResult.Failure? {
        if (callbackOwner != null && callbackOwner === monitor.currentThread()) {
            return EngineResult.Failure(
                EngineError.InvalidState(
                    currentState = stateLabel(state),
                    operation = operation,
                    message = "Reentrant call to $operation from resource callback is not supported",
                ),
            )
        }
        return null
    }

    private fun logIfEnabled(level: LogLevel, message: String, throwable: Throwable? = null) {
        if (level.ordinal < config.minimumLogLevel.ordinal) return
        try {
            config.logger.log(level, LOG_TAG, message, throwable)
        } catch (_: Throwable) {
            // Logging must never interrupt lifecycle transitions or resource cleanup.
        }
    }

    private fun addSuppressedSafely(target: Throwable, suppressed: Throwable) {
        if (target !== suppressed) {
            target.addSuppressed(suppressed)
        }
    }

    private fun stateLabel(target: EngineLifecycleState): String = when (target) {
        EngineLifecycleState.Uninitialized -> "Uninitialized"
        EngineLifecycleState.Initializing -> "Initializing"
        EngineLifecycleState.Ready -> "Ready"
        is EngineLifecycleState.Failed -> "Failed"
        EngineLifecycleState.ShuttingDown -> "ShuttingDown"
        EngineLifecycleState.Shutdown -> "Shutdown"
    }

    private data class CleanupOutcome(
        val firstError: EngineError?,
        val firstThrown: Throwable?,
    )

    private companion object {
        const val LOG_TAG = "NatsuyumeEngine"
    }
}
