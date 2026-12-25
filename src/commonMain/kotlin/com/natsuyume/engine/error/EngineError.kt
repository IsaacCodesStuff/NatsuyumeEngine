package com.natsuyume.engine.error

/**
 * Structured engine error hierarchy independent of [Throwable].
 *
 * Unexpected programming errors and coroutine cancellation must not be swallowed
 * or converted into [EngineError] values.
 */
sealed interface EngineError {
    val message: String
    val cause: Throwable?

    data class Initialization(
        override val message: String,
        override val cause: Throwable? = null,
    ) : EngineError

    data class InvalidArgument(
        val parameter: String,
        override val message: String,
        override val cause: Throwable? = null,
    ) : EngineError

    data class InvalidState(
        val currentState: String,
        val operation: String,
        override val message: String,
        override val cause: Throwable? = null,
    ) : EngineError

    data class Backend(
        val code: Int?,
        val operation: String,
        override val message: String,
        override val cause: Throwable? = null,
    ) : EngineError

    data class Resource(
        val resource: String,
        override val message: String,
        override val cause: Throwable? = null,
    ) : EngineError

    data class Platform(
        val platform: String,
        override val message: String,
        override val cause: Throwable? = null,
    ) : EngineError
}
