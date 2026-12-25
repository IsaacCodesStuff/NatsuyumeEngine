package com.natsuyume.engine.state

/**
 * Immutable snapshot of an Engine instance's combined lifecycle and playback state.
 *
 * Track identity, position, duration, and playback errors live solely inside [playbackState]
 * so contradictory state combinations cannot be represented.
 */
data class PlaybackSnapshot(
    val lifecycleState: EngineLifecycleState = EngineLifecycleState.Uninitialized,
    val playbackState: PlaybackState = PlaybackState.Idle,
)
