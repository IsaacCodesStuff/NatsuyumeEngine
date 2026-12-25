package com.natsuyume.engine.state

import com.natsuyume.engine.error.EngineError

/**
 * Lifecycle states for a single Engine instance.
 *
 * [Shutdown] is terminal for that instance. [canTransitionTo] is a pure state-kind
 * validation helper; lifecycle execution and shutdown idempotence belong to later milestones.
 */
sealed interface EngineLifecycleState {
    data object Uninitialized : EngineLifecycleState
    data object Initializing : EngineLifecycleState
    data object Ready : EngineLifecycleState
    data class Failed(val error: EngineError) : EngineLifecycleState
    data object ShuttingDown : EngineLifecycleState
    data object Shutdown : EngineLifecycleState

    /**
     * Returns whether transitioning from this lifecycle state to [next] is allowed.
     */
    fun canTransitionTo(next: EngineLifecycleState): Boolean =
        when (this) {
            Uninitialized -> next is Initializing || next is Shutdown
            Initializing -> next is Ready || next is Failed || next is ShuttingDown
            Ready -> next is ShuttingDown || next is Failed
            is Failed -> next is ShuttingDown
            ShuttingDown -> next is Shutdown
            Shutdown -> false
        }
}
