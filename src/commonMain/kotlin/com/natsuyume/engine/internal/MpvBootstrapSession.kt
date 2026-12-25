package com.natsuyume.engine.internal

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.model.EngineConfig
import com.natsuyume.engine.model.Volume
import kotlin.math.roundToLong

/**
 * Internal, single-instance native bootstrap session owned exclusively by one
 * [LibmpvBackendResource].
 *
 * Implementations hold any platform native handle privately and must ensure [destroy]
 * is safe to call after partial initialization, failed initialization, or repeated calls.
 * Raw native pointers must never cross this boundary into `commonMain`.
 */
internal interface MpvBootstrapSession {
    fun load(): EngineResult<Unit>
    fun create(): EngineResult<Unit>
    fun setOption(name: String, value: String): EngineResult<Unit>
    fun initialize(): EngineResult<Unit>
    fun destroy()
}

/**
 * Returns the platform-default lifecycle resources for a newly constructed engine.
 *
 * Must not eagerly load native libraries or allocate native handles during engine construction.
 */
internal expect fun createDefaultEngineResources(config: EngineConfig): List<EngineResource>

/**
 * Converts a normalized [Volume] (`0.0..1.0`) to libmpv's `0..100` scale using a
 * locale-independent, strictly ASCII decimal representation (no scientific notation).
 */
internal fun formatMpvVolume(volume: Volume): String {
    val scale = 10_000L
    val scaled = (volume.value.toDouble() * 100.0 * scale).roundToLong()
    val clamped = scaled.coerceIn(0L, 100L * scale)
    val whole = clamped / scale
    val fraction = clamped % scale
    if (fraction == 0L) {
        return whole.toString()
    }
    var fracStr = fraction.toString().padStart(4, '0')
    while (fracStr.endsWith('0')) {
        fracStr = fracStr.dropLast(1)
    }
    return "$whole.$fracStr"
}

/**
 * Validates that a bootstrap option name or value is strictly non-NUL 7-bit ASCII.
 *
 * For non-NUL 7-bit ASCII (`0x01..0x7F`), JNI modified UTF-8 and standard UTF-8 are
 * byte-for-byte identical.
 */
internal fun validateAsciiOptionString(
    parameter: String,
    value: String,
    allowEmpty: Boolean,
): EngineResult<Unit> {
    if (!allowEmpty && value.isEmpty()) {
        return EngineResult.Failure(
            EngineError.InvalidArgument(
                parameter = parameter,
                message = "Bootstrap option $parameter must not be empty",
            ),
        )
    }
    for (ch in value) {
        val code = ch.code
        if (code == 0 || code >= 0x80) {
            return EngineResult.Failure(
                EngineError.InvalidArgument(
                    parameter = parameter,
                    message = "Bootstrap option $parameter must contain only non-NUL ASCII characters",
                ),
            )
        }
    }
    return EngineResult.Success(Unit)
}

internal fun isCompatibleLcNumeric(locale: String?): Boolean =
    locale == "C" || locale == "POSIX"
