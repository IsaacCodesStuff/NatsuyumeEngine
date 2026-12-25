package com.natsuyume.engine.internal

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.model.MediaDuration
import com.natsuyume.engine.model.PlaybackPosition
import com.natsuyume.engine.model.TrackRef
import com.natsuyume.engine.state.EngineLifecycleState
import com.natsuyume.engine.state.PlaybackSnapshot
import com.natsuyume.engine.state.PlaybackState
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Explicit outcome of a generation-checked internal playback state update.
 */
internal sealed interface StateUpdateResult {
    data object Applied : StateUpdateResult
    data class IgnoredStale(
        val expectedGeneration: Long,
        val activeGeneration: Long,
    ) : StateUpdateResult
    data class Rejected(val error: EngineError) : StateUpdateResult
}

/**
 * Single authoritative owner of playback state, session generation tracking, and
 * versioned snapshot publication for one [com.natsuyume.engine.NatsuyumeEngine] instance.
 *
 * Shares the Engine's existing [LifecycleMonitor] and reads the authoritative
 * [EngineLifecycleState] via [lifecycleStateProvider] strictly while holding [monitor].
 * Snapshot publication runs strictly outside [monitor] using a versioned
 * [MutableStateFlow.compareAndSet] loop so older snapshots can never overwrite newer ones.
 */
internal class PlaybackStateStore internal constructor(
    private val monitor: LifecycleMonitor,
    private val lifecycleStateProvider: () -> EngineLifecycleState,
    initialGeneration: Long = 0L,
    initialSnapshotVersion: Long = 0L,
) {
    init {
        require(initialGeneration >= 0L) {
            "Initial generation must not be negative: $initialGeneration"
        }
        require(initialSnapshotVersion >= 0L) {
            "Initial snapshot version must not be negative: $initialSnapshotVersion"
        }
    }

    private data class VersionedSnapshot(
        val version: Long,
        val snapshot: PlaybackSnapshot,
    )

    // Guarded by monitor
    private var playbackState: PlaybackState = PlaybackState.Idle
    private var activeGeneration: Long = initialGeneration
    private var latestSnapshot: VersionedSnapshot = VersionedSnapshot(
        version = initialSnapshotVersion,
        snapshot = PlaybackSnapshot(
            lifecycleState = lifecycleStateProvider(),
            playbackState = playbackState,
        ),
    )

    private val _versioned = MutableStateFlow(latestSnapshot)

    val snapshot: StateFlow<PlaybackSnapshot> = SnapshotStateFlow(_versioned)

    internal data class PlaybackContext(
        val lifecycleState: EngineLifecycleState,
        val playbackState: PlaybackState,
        val activeGeneration: Long,
    )

    internal fun currentGeneration(): Long = monitor.withLock { activeGeneration }

    /**
     * Reads the authoritative lifecycle state, playback state, and session generation
     * atomically while holding [monitor].
     */
    internal fun currentContext(): PlaybackContext = monitor.withLock {
        PlaybackContext(
            lifecycleState = lifecycleStateProvider(),
            playbackState = playbackState,
            activeGeneration = activeGeneration,
        )
    }

    /**
     * Records an authoritative Engine lifecycle transition while [monitor] is held.
     *
     * Must be called strictly inside [monitor.withLock] immediately before assigning the
     * Engine's lifecycle field to [next]. Returns `true` if the snapshot changed and
     * [publishLatest] must be called after releasing [monitor].
     */
    internal fun onLifecycleChangedLocked(next: EngineLifecycleState): Boolean {
        val nextPlaybackState: PlaybackState
        val nextGeneration: Long
        if (next !== EngineLifecycleState.Ready && playbackState !== PlaybackState.Idle) {
            nextGeneration = nextGenerationLocked()
            nextPlaybackState = PlaybackState.Idle
        } else {
            nextGeneration = activeGeneration
            nextPlaybackState = playbackState
        }
        return commitIfChangedLocked(
            lifecycleState = next,
            nextPlaybackState = nextPlaybackState,
            nextGeneration = nextGeneration,
        )
    }

    /**
     * Starts or replaces a playback loading session with a new generation token.
     *
     * Replacing an active session with the same [com.natsuyume.engine.model.TrackId] still
     * allocates a new generation so delayed updates from the prior session are rejected.
     */
    internal fun beginLoading(track: TrackRef): EngineResult<Long> {
        var shouldPublish = false
        val result = monitor.withLock {
            val lifecycle = lifecycleStateProvider()
            if (lifecycle !== EngineLifecycleState.Ready) {
                return@withLock EngineResult.Failure(
                    EngineError.InvalidState(
                        currentState = lifecycleLabel(lifecycle),
                        operation = "beginLoading",
                        message = "Cannot begin loading while Engine lifecycle is ${lifecycleLabel(lifecycle)}",
                    ),
                )
            }
            val nextState = PlaybackState.Loading(track)
            if (!playbackState.canTransitionTo(nextState)) {
                return@withLock EngineResult.Failure(
                    EngineError.InvalidState(
                        currentState = playbackLabel(playbackState),
                        operation = "beginLoading",
                        message = "Cannot transition playback state from ${playbackLabel(playbackState)} to Loading",
                    ),
                )
            }
            val nextGeneration = nextGenerationLocked()
            shouldPublish = commitIfChangedLocked(
                lifecycleState = lifecycle,
                nextPlaybackState = nextState,
                nextGeneration = nextGeneration,
            )
            EngineResult.Success(nextGeneration)
        }
        if (shouldPublish) {
            publishLatest()
        }
        return result
    }

    /**
     * Applies a generation-checked playback state transition validated against M1's
     * [PlaybackState.canTransitionTo] graph and track identity rules.
     *
     * Direct transitions to [PlaybackState.Loading] are rejected; callers must use [beginLoading].
     */
    internal fun transitionTo(
        expectedGeneration: Long,
        next: PlaybackState,
    ): StateUpdateResult {
        var shouldPublish = false
        val result = monitor.withLock {
            val lifecycle = lifecycleStateProvider()
            if (lifecycle !== EngineLifecycleState.Ready) {
                return@withLock StateUpdateResult.Rejected(
                    EngineError.InvalidState(
                        currentState = lifecycleLabel(lifecycle),
                        operation = "transitionTo",
                        message = "Cannot transition playback state while Engine lifecycle is ${lifecycleLabel(lifecycle)}",
                    ),
                )
            }
            if (expectedGeneration != activeGeneration) {
                return@withLock StateUpdateResult.IgnoredStale(
                    expectedGeneration = expectedGeneration,
                    activeGeneration = activeGeneration,
                )
            }
            if (next is PlaybackState.Loading) {
                return@withLock StateUpdateResult.Rejected(
                    EngineError.InvalidState(
                        currentState = playbackLabel(playbackState),
                        operation = "transitionTo",
                        message = "Direct transition to Loading is not allowed; use beginLoading()",
                    ),
                )
            }
            if (!playbackState.canTransitionTo(next)) {
                return@withLock StateUpdateResult.Rejected(
                    EngineError.InvalidState(
                        currentState = playbackLabel(playbackState),
                        operation = "transitionTo",
                        message = "Cannot transition playback state from ${playbackLabel(playbackState)} to ${playbackLabel(next)}",
                    ),
                )
            }
            val trackError = validateTrackIdentity(playbackState, next)
            if (trackError != null) {
                return@withLock StateUpdateResult.Rejected(trackError)
            }

            val nextGeneration = if (next === PlaybackState.Idle) {
                nextGenerationLocked()
            } else {
                activeGeneration
            }
            shouldPublish = commitIfChangedLocked(
                lifecycleState = lifecycle,
                nextPlaybackState = next,
                nextGeneration = nextGeneration,
            )
            StateUpdateResult.Applied
        }
        if (shouldPublish) {
            publishLatest()
        }
        return result
    }

    /**
     * Updates the current playback position within [PlaybackState.Ready],
     * [PlaybackState.Playing], or [PlaybackState.Paused] without changing the state kind.
     */
    internal fun updatePosition(
        expectedGeneration: Long,
        position: PlaybackPosition,
    ): StateUpdateResult {
        var shouldPublish = false
        val result = monitor.withLock {
            val lifecycle = lifecycleStateProvider()
            if (lifecycle !== EngineLifecycleState.Ready) {
                return@withLock StateUpdateResult.Rejected(
                    EngineError.InvalidState(
                        currentState = lifecycleLabel(lifecycle),
                        operation = "updatePosition",
                        message = "Cannot update playback position while Engine lifecycle is ${lifecycleLabel(lifecycle)}",
                    ),
                )
            }
            if (expectedGeneration != activeGeneration) {
                return@withLock StateUpdateResult.IgnoredStale(
                    expectedGeneration = expectedGeneration,
                    activeGeneration = activeGeneration,
                )
            }
            val nextState = when (val current = playbackState) {
                is PlaybackState.Ready -> current.copy(position = position)
                is PlaybackState.Playing -> current.copy(position = position)
                is PlaybackState.Paused -> current.copy(position = position)
                PlaybackState.Idle,
                is PlaybackState.Loading,
                is PlaybackState.Ended,
                is PlaybackState.Failed,
                -> return@withLock StateUpdateResult.Rejected(
                    EngineError.InvalidState(
                        currentState = playbackLabel(current),
                        operation = "updatePosition",
                        message = "Cannot update playback position while playback state is ${playbackLabel(current)}",
                    ),
                )
            }
            shouldPublish = commitIfChangedLocked(
                lifecycleState = lifecycle,
                nextPlaybackState = nextState,
                nextGeneration = activeGeneration,
            )
            StateUpdateResult.Applied
        }
        if (shouldPublish) {
            publishLatest()
        }
        return result
    }

    /**
     * Updates the active track's [MediaDuration] within [PlaybackState.Loading],
     * [PlaybackState.Ready], [PlaybackState.Playing], or [PlaybackState.Paused]
     * without changing the playback state kind or incrementing [activeGeneration].
     *
     * Identical duration values do not increment the snapshot version or publish a
     * redundant snapshot.
     */
    internal fun updateDuration(
        expectedGeneration: Long,
        duration: MediaDuration,
    ): StateUpdateResult {
        var shouldPublish = false
        val result = monitor.withLock {
            val lifecycle = lifecycleStateProvider()
            if (lifecycle !== EngineLifecycleState.Ready) {
                return@withLock StateUpdateResult.Rejected(
                    EngineError.InvalidState(
                        currentState = lifecycleLabel(lifecycle),
                        operation = "updateDuration",
                        message = "Cannot update media duration while Engine lifecycle is ${lifecycleLabel(lifecycle)}",
                    ),
                )
            }
            if (expectedGeneration != activeGeneration) {
                return@withLock StateUpdateResult.IgnoredStale(
                    expectedGeneration = expectedGeneration,
                    activeGeneration = activeGeneration,
                )
            }
            val nextState = when (val current = playbackState) {
                is PlaybackState.Loading -> current.copy(track = current.track.copy(duration = duration))
                is PlaybackState.Ready -> current.copy(track = current.track.copy(duration = duration))
                is PlaybackState.Playing -> current.copy(track = current.track.copy(duration = duration))
                is PlaybackState.Paused -> current.copy(track = current.track.copy(duration = duration))
                PlaybackState.Idle,
                is PlaybackState.Ended,
                is PlaybackState.Failed,
                -> return@withLock StateUpdateResult.Rejected(
                    EngineError.InvalidState(
                        currentState = playbackLabel(current),
                        operation = "updateDuration",
                        message = "Cannot update media duration while playback state is ${playbackLabel(current)}",
                    ),
                )
            }
            shouldPublish = commitIfChangedLocked(
                lifecycleState = lifecycle,
                nextPlaybackState = nextState,
                nextGeneration = activeGeneration,
            )
            StateUpdateResult.Applied
        }
        if (shouldPublish) {
            publishLatest()
        }
        return result
    }

    /**
     * Publishes the latest committed snapshot strictly outside [monitor].
     *
     * Comparing monotonic version numbers inside [MutableStateFlow.compareAndSet] prevents
     * older snapshots from overwriting newer ones and supports reentrant `Unconfined`
     * collectors without requiring an extra lock or reentrant monitor semantics.
     */
    internal fun publishLatest() {
        while (true) {
            val current = _versioned.value
            val candidate = monitor.withLock { latestSnapshot }
            if (current.version >= candidate.version) return
            if (_versioned.compareAndSet(current, candidate)) return
        }
    }

    private fun nextGenerationLocked(): Long {
        check(activeGeneration < Long.MAX_VALUE) {
            "Playback generation overflow"
        }
        return activeGeneration + 1L
    }

    private fun commitIfChangedLocked(
        lifecycleState: EngineLifecycleState,
        nextPlaybackState: PlaybackState,
        nextGeneration: Long,
    ): Boolean {
        val nextSnapshot = PlaybackSnapshot(
            lifecycleState = lifecycleState,
            playbackState = nextPlaybackState,
        )
        val changed = nextSnapshot != latestSnapshot.snapshot
        if (changed) {
            check(latestSnapshot.version < Long.MAX_VALUE) {
                "Playback snapshot version overflow"
            }
            latestSnapshot = VersionedSnapshot(
                version = latestSnapshot.version + 1L,
                snapshot = nextSnapshot,
            )
        }
        playbackState = nextPlaybackState
        activeGeneration = nextGeneration
        return changed
    }

    private fun validateTrackIdentity(
        current: PlaybackState,
        next: PlaybackState,
    ): EngineError? {
        val currentTrack = trackOf(current)
        return when (next) {
            PlaybackState.Idle,
            is PlaybackState.Loading,
            -> null

            is PlaybackState.Ready,
            is PlaybackState.Playing,
            is PlaybackState.Paused,
            is PlaybackState.Ended,
            -> {
                val nextTrack = trackOf(next)!!
                if (currentTrack == null || currentTrack.id != nextTrack.id) {
                    EngineError.InvalidArgument(
                        parameter = "next.track.id",
                        message = "Track id '${nextTrack.id.value}' does not match active track " +
                            "'${currentTrack?.id?.value ?: "none"}'",
                    )
                } else {
                    null
                }
            }

            is PlaybackState.Failed -> {
                val nextTrack = next.track
                if (nextTrack != null && (currentTrack == null || currentTrack.id != nextTrack.id)) {
                    EngineError.InvalidArgument(
                        parameter = "next.track.id",
                        message = "Failure track id '${nextTrack.id.value}' does not match active track " +
                            "'${currentTrack?.id?.value ?: "none"}'",
                    )
                } else {
                    null
                }
            }
        }
    }

    private fun trackOf(target: PlaybackState): TrackRef? = when (target) {
        PlaybackState.Idle -> null
        is PlaybackState.Loading -> target.track
        is PlaybackState.Ready -> target.track
        is PlaybackState.Playing -> target.track
        is PlaybackState.Paused -> target.track
        is PlaybackState.Ended -> target.track
        is PlaybackState.Failed -> target.track
    }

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

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class SnapshotStateFlow(
        private val source: StateFlow<VersionedSnapshot>,
    ) : StateFlow<PlaybackSnapshot> {
        override val value: PlaybackSnapshot
            get() = source.value.snapshot

        override val replayCache: List<PlaybackSnapshot>
            get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<PlaybackSnapshot>): Nothing {
            var hasEmitted = false
            var lastEmitted: PlaybackSnapshot? = null
            source.collect { entry ->
                val snapshot = entry.snapshot
                if (!hasEmitted || lastEmitted != snapshot) {
                    hasEmitted = true
                    lastEmitted = snapshot
                    collector.emit(snapshot)
                }
            }
        }
    }
}
