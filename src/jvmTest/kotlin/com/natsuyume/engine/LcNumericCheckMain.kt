package com.natsuyume.engine

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.logging.EngineLogger
import com.natsuyume.engine.logging.LogLevel
import com.natsuyume.engine.model.EngineConfig
import com.natsuyume.engine.state.EngineLifecycleState
import kotlin.system.exitProcess

private object QuietLogger : EngineLogger {
    override fun log(level: LogLevel, tag: String, message: String, throwable: Throwable?) = Unit
}

/**
 * Helper entry point executed in a separate JVM with `LC_NUMERIC=en_US.UTF-8`
 * to verify real native locale rejection without mutating process-wide locale state.
 */
fun main() {
    val engine = NatsuyumeEngine(EngineConfig(logger = QuietLogger, minimumLogLevel = LogLevel.ERROR))
    val result = engine.initialize()
    if (result !is EngineResult.Failure) {
        println("EXPECTED_FAILURE_GOT:$result")
        exitProcess(1)
    }
    val error = result.error
    if (error !is EngineError.Initialization ||
        !error.message.contains("Incompatible native LC_NUMERIC locale") ||
        !error.message.contains("LC_NUMERIC=C")
    ) {
        println("UNEXPECTED_ERROR:$error")
        exitProcess(2)
    }
    if (engine.lifecycleState !is EngineLifecycleState.Failed) {
        println("UNEXPECTED_STATE:${engine.lifecycleState}")
        exitProcess(3)
    }
    val shutdownResult = engine.shutdown()
    if (shutdownResult != EngineResult.Success(Unit) || engine.lifecycleState != EngineLifecycleState.Shutdown) {
        println("SHUTDOWN_FAILED:$shutdownResult:${engine.lifecycleState}")
        exitProcess(4)
    }
    println("OK_LC_NUMERIC_REJECTED:${error.message}")
}
