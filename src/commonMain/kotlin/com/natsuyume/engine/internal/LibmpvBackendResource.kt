package com.natsuyume.engine.internal

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.model.EngineConfig

/**
 * Owns the complete libmpv bootstrap lifecycle for a single [com.natsuyume.engine.NatsuyumeEngine]
 * instance as one [EngineResource].
 *
 * Ordering guarantees rely on `NatsuyumeEngine`'s synchronous monitor-serialized lifecycle:
 * [initialize] runs at most once, and [release] runs at most once during shutdown or rollback.
 */
internal class LibmpvBackendResource(
    config: EngineConfig,
    private val session: MpvBootstrapSession,
    private val options: List<Pair<String, String>> = defaultBootstrapOptions(config),
) : EngineResource {
    override val name: String = RESOURCE_NAME

    private val stateLock = LifecycleMonitor()

    // Guarded by stateLock
    private var createAttempted: Boolean = false
    private var released: Boolean = false

    override fun initialize(): EngineResult<Unit> {
        val releasedBeforeLoad = stateLock.withLock { released }
        if (releasedBeforeLoad) {
            return EngineResult.Failure(
                EngineError.InvalidState(
                    currentState = "Released",
                    operation = "initialize",
                    message = "Cannot initialize libmpv backend after release",
                ),
            )
        }

        val loadResult = session.load()
        if (loadResult is EngineResult.Failure) {
            return loadResult
        }

        val alreadyReleased = stateLock.withLock {
            if (released) {
                true
            } else {
                createAttempted = true
                false
            }
        }
        if (alreadyReleased) {
            return EngineResult.Failure(
                EngineError.InvalidState(
                    currentState = "Released",
                    operation = "initialize",
                    message = "Cannot initialize libmpv backend after release",
                ),
            )
        }

        val createResult = session.create()
        if (createResult is EngineResult.Failure) {
            return createResult
        }

        for ((optionName, optionValue) in options) {
            val nameValidation = validateAsciiOptionString(
                parameter = "option.name",
                value = optionName,
                allowEmpty = false,
            )
            if (nameValidation is EngineResult.Failure) {
                return nameValidation
            }
            val valueValidation = validateAsciiOptionString(
                parameter = "option.value($optionName)",
                value = optionValue,
                allowEmpty = true,
            )
            if (valueValidation is EngineResult.Failure) {
                return valueValidation
            }
            val optionResult = session.setOption(optionName, optionValue)
            if (optionResult is EngineResult.Failure) {
                return optionResult
            }
        }

        return session.initialize()
    }

    override fun release(): EngineResult<Unit> {
        val shouldDestroy = stateLock.withLock {
            if (released) {
                false
            } else {
                released = true
                createAttempted
            }
        }

        if (shouldDestroy) {
            session.destroy()
        }
        return EngineResult.Success(Unit)
    }

    internal companion object {
        const val RESOURCE_NAME = "libmpv"

        fun defaultBootstrapOptions(config: EngineConfig): List<Pair<String, String>> = listOf(
            "vo" to "null",
            "vid" to "no",
            "audio-display" to "no",
            "volume" to formatMpvVolume(config.initialVolume),
        )
    }
}
