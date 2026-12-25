package com.natsuyume.engine.internal

import com.natsuyume.engine.error.EngineResult

/**
 * Internal lifecycle-managed resource owned exclusively by a single Engine instance.
 *
 * Implementations must ensure [release] is safe to call after successful, failed, or partial
 * initialization. The Engine invokes [release] at most once, and only for resources whose
 * [initialize] call was started. Resource callbacks are never invoked while the lifecycle
 * monitor lock is held.
 */
internal interface EngineResource {
    val name: String
    fun initialize(): EngineResult<Unit>
    fun release(): EngineResult<Unit>
}
