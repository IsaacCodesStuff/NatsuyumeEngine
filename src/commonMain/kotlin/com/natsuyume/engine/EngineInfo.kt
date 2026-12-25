package com.natsuyume.engine

/**
 * Basic identity and platform contract for NatsuyumeEngine.
 */
object EngineInfo {
    const val NAME: String = "NatsuyumeEngine"
    const val VERSION: String = "0.1.0-SNAPSHOT"
}

/**
 * Returns a human-readable identifier for the active runtime platform.
 */
expect fun platformName(): String
