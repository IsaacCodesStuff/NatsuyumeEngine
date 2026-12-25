package com.natsuyume.engine.model

import kotlin.jvm.JvmInline

/**
 * Stable identity for a track within the engine, independent of mutable metadata.
 */
@JvmInline
value class TrackId(val value: String) {
    init {
        require(value.isNotBlank()) { "TrackId must not be blank" }
    }
}
