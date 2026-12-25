package com.natsuyume.engine.error

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame

class EngineErrorAndResultTest {
    @Test
    fun errorSubtypesRetainDiagnosticContextAndAreNotThrowables() {
        val rootCause = IllegalStateException("root")
        val errors: List<EngineError> = listOf(
            EngineError.Initialization("init failed", rootCause),
            EngineError.InvalidArgument("volume", "out of range"),
            EngineError.InvalidState("Shutdown", "play", "engine is shut down"),
            EngineError.Backend(-13, "loadfile", "loading failed", rootCause),
            EngineError.Resource("/missing.flac", "file not found"),
            EngineError.Platform("Linux", "native load failed", rootCause),
        )

        for (error in errors) {
            assertFalse(error is Throwable)
            val label = when (error) {
                is EngineError.Initialization -> "init:${error.message}"
                is EngineError.InvalidArgument -> "arg:${error.parameter}:${error.message}"
                is EngineError.InvalidState -> "state:${error.currentState}:${error.operation}"
                is EngineError.Backend -> "backend:${error.code}:${error.operation}"
                is EngineError.Resource -> "resource:${error.resource}"
                is EngineError.Platform -> "platform:${error.platform}"
            }
            assertEquals(true, label.isNotBlank())
        }

        val backend = errors[3] as EngineError.Backend
        assertEquals(-13, backend.code)
        assertEquals("loadfile", backend.operation)
        assertSame(rootCause, backend.cause)
    }

    @Test
    fun engineResultPreservesExactSuccessValueAndFailureError() {
        val success: EngineResult<String> = EngineResult.Success("ok")
        when (success) {
            is EngineResult.Success -> assertEquals("ok", success.value)
            is EngineResult.Failure -> error("Expected Success")
        }

        val err = EngineError.Backend(code = -1, operation = "seek", message = "seek failed")
        val failure: EngineResult<String> = EngineResult.Failure(err)
        when (failure) {
            is EngineResult.Success -> error("Expected Failure")
            is EngineResult.Failure -> assertSame(err, failure.error)
        }
    }
}
