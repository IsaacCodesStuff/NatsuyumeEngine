package com.natsuyume.engine.model

import kotlin.jvm.JvmInline

/**
 * Playback position expressed in non-negative milliseconds.
 */
@JvmInline
value class PlaybackPosition(val millis: Long) {
    init {
        require(millis >= 0L) { "PlaybackPosition must not be negative: $millis" }
    }

    companion object {
        val ZERO = PlaybackPosition(0L)
    }
}
