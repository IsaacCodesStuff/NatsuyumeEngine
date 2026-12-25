package com.natsuyume.engine.model

import kotlin.jvm.JvmInline

/**
 * Total media duration expressed in non-negative milliseconds.
 */
@JvmInline
value class MediaDuration(val millis: Long) {
    init {
        require(millis >= 0L) { "MediaDuration must not be negative: $millis" }
    }

    companion object {
        val ZERO = MediaDuration(0L)
    }
}
