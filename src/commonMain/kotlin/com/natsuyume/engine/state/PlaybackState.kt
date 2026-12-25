package com.natsuyume.engine.state

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.model.PlaybackPosition
import com.natsuyume.engine.model.TrackRef

/**
 * Mutually exclusive playback states representing established engine/backend conditions,
 * rather than merely submitted user commands.
 *
 * [canTransitionTo] is a pure state-kind validation helper and not a playback controller.
 * Data updates within the same state (such as position advancing while [Playing]) are not
 * state-kind transitions.
 */
sealed interface PlaybackState {
    data object Idle : PlaybackState
    data class Loading(val track: TrackRef) : PlaybackState
    data class Ready(val track: TrackRef, val position: PlaybackPosition) : PlaybackState
    data class Playing(val track: TrackRef, val position: PlaybackPosition) : PlaybackState
    data class Paused(val track: TrackRef, val position: PlaybackPosition) : PlaybackState
    data class Ended(val track: TrackRef) : PlaybackState
    data class Failed(val track: TrackRef?, val error: EngineError) : PlaybackState

    /**
     * Returns whether transitioning from this playback state kind to [next]'s state kind is allowed.
     *
     * Note: `Ready -> Paused` is disallowed. Position updates within the same state are data updates,
     * not lifecycle transitions.
     */
    fun canTransitionTo(next: PlaybackState): Boolean =
        when (this) {
            Idle -> next is Loading || next is Failed
            is Loading -> next is Loading || next is Ready || next is Playing || next is Failed || next is Idle
            is Ready -> next is Playing || next is Loading || next is Idle || next is Failed
            is Playing -> next is Paused || next is Ended || next is Loading || next is Idle || next is Failed
            is Paused -> next is Playing || next is Loading || next is Idle || next is Failed
            is Ended -> next is Loading || next is Playing || next is Idle || next is Failed
            is Failed -> next is Loading || next is Idle
        }
}
