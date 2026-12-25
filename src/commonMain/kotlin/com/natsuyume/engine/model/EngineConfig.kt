package com.natsuyume.engine.model

import com.natsuyume.engine.logging.EngineLogger
import com.natsuyume.engine.logging.LogLevel
import com.natsuyume.engine.logging.StdoutLogger

/**
 * Minimal, immutable, platform-independent configuration for a NatsuyumeEngine instance.
 */
data class EngineConfig(
    val initialVolume: Volume = Volume.DEFAULT,
    val logger: EngineLogger = StdoutLogger,
    val minimumLogLevel: LogLevel = LogLevel.INFO,
)
