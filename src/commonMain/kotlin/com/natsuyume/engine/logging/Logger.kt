package com.natsuyume.engine.logging

enum class LogLevel {
    DEBUG,
    INFO,
    WARN,
    ERROR,
}

interface EngineLogger {
    fun log(level: LogLevel, tag: String, message: String, throwable: Throwable? = null)
}

/**
 * Minimal stdout-backed logger for early engine bring-up.
 */
object StdoutLogger : EngineLogger {
    override fun log(level: LogLevel, tag: String, message: String, throwable: Throwable?) {
        val line = "[${level.name}][$tag] $message"
        println(line)
        throwable?.printStackTrace()
    }
}
