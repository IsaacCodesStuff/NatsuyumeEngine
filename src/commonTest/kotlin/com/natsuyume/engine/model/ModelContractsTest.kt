package com.natsuyume.engine.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class ModelContractsTest {
    @Test
    fun trackIdAcceptsValidAndRejectsBlank() {
        val id1 = TrackId("track-001")
        val id2 = TrackId("track-001")
        val id3 = TrackId("track-002")

        assertEquals(id1, id2)
        assertEquals(id1.hashCode(), id2.hashCode())
        assertNotEquals(id1, id3)

        assertFailsWith<IllegalArgumentException> { TrackId("") }
        assertFailsWith<IllegalArgumentException> { TrackId("   \t\n") }
    }

    @Test
    fun mediaLocationAcceptsPathsAndUrisAndRejectsBlank() {
        val path = MediaLocation("/music/album/song.flac")
        val uri = MediaLocation("content://media/external/audio/media/42")

        assertEquals("/music/album/song.flac", path.value)
        assertEquals("content://media/external/audio/media/42", uri.value)
        assertEquals(MediaLocation("/a/b.mp3"), MediaLocation("/a/b.mp3"))
        assertNotEquals(path, uri)

        assertFailsWith<IllegalArgumentException> { MediaLocation("") }
        assertFailsWith<IllegalArgumentException> { MediaLocation("  ") }
    }

    @Test
    fun playbackPositionAndMediaDurationEnforceNonNegativeInvariants() {
        assertEquals(0L, PlaybackPosition.ZERO.millis)
        assertEquals(0L, MediaDuration.ZERO.millis)
        assertEquals(PlaybackPosition(1500L), PlaybackPosition(1500L))
        assertEquals(MediaDuration(180_000L), MediaDuration(180_000L))

        assertFailsWith<IllegalArgumentException> { PlaybackPosition(-1L) }
        assertFailsWith<IllegalArgumentException> { PlaybackPosition(Long.MIN_VALUE) }
        assertFailsWith<IllegalArgumentException> { MediaDuration(-1L) }
        assertFailsWith<IllegalArgumentException> { MediaDuration(Long.MIN_VALUE) }
    }

    @Test
    fun volumeEnforcesFiniteUnitRange() {
        assertEquals(0f, Volume.MUTED.value)
        assertEquals(0.8f, Volume.DEFAULT.value)
        assertEquals(1f, Volume.MAX.value)
        assertEquals(Volume(0.5f), Volume(0.5f))

        assertFailsWith<IllegalArgumentException> { Volume(-0.01f) }
        assertFailsWith<IllegalArgumentException> { Volume(1.01f) }
        assertFailsWith<IllegalArgumentException> { Volume(Float.NaN) }
        assertFailsWith<IllegalArgumentException> { Volume(Float.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { Volume(Float.NEGATIVE_INFINITY) }
    }

    @Test
    fun trackRefSupportsOptionalDurationAndImmutableCopy() {
        val id = TrackId("t1")
        val location = MediaLocation("/music/t1.flac")
        val withoutDuration = TrackRef(id = id, location = location)
        assertNull(withoutDuration.duration)

        val withDuration = withoutDuration.copy(duration = MediaDuration(240_000L))
        assertNull(withoutDuration.duration)
        assertEquals(MediaDuration(240_000L), withDuration.duration)
        assertEquals(TrackRef(id, location, MediaDuration(240_000L)), withDuration)
        assertNotEquals(withoutDuration, withDuration)
    }
}
