package com.natsuyume.engine

import com.natsuyume.engine.logging.LogLevel
import com.natsuyume.engine.logging.StdoutLogger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EngineInfoTest {
    @Test
    fun engineIdentityIsDefined() {
        assertEquals("NatsuyumeEngine", EngineInfo.NAME)
        assertTrue(EngineInfo.VERSION.isNotBlank())
    }

    @Test
    fun platformNameIsNonEmpty() {
        assertTrue(platformName().isNotBlank())
    }

    @Test
    fun stdoutLoggerDoesNotThrow() {
        StdoutLogger.log(LogLevel.INFO, "EngineInfoTest", "Milestone 0 logger check")
    }
}
