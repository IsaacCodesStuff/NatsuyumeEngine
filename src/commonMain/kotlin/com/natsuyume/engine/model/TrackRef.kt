package com.natsuyume.engine.model

/**
 * Minimal immutable track reference used by engine contracts.
 *
 * Full library metadata (tags, artwork, lyrics, timestamps) belongs to later milestones.
 */
data class TrackRef(
    val id: TrackId,
    val location: MediaLocation,
    val duration: MediaDuration? = null,
)
