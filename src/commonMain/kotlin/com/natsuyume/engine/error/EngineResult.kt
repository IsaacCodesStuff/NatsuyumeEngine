package com.natsuyume.engine.error

/**
 * Minimal outcome type for fallible engine operations.
 */
sealed interface EngineResult<out T> {
    data class Success<T>(val value: T) : EngineResult<T>
    data class Failure(val error: EngineError) : EngineResult<Nothing>
}
