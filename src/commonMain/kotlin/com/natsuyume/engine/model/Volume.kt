package com.natsuyume.engine.model

import kotlin.jvm.JvmInline

/**
 * Normalized linear playback volume in the inclusive range `0.0..1.0`.
 */
@JvmInline
value class Volume(val value: Float) {
    init {
        require(value.isFinite() && value in 0f..1f) {
            "Volume must be finite and within 0.0..1.0: $value"
        }
    }

    companion object {
        val MUTED = Volume(0f)
        val DEFAULT = Volume(0.8f)
        val MAX = Volume(1f)
    }
}
