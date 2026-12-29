package com.natsuyume.engine

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.internal.JvmMpvBootstrapSession
import com.natsuyume.engine.internal.MpvNativeBridge
import com.natsuyume.engine.internal.MpvRawEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

class MpvRawEventAndSessionGuardsTest {
    @Test
    fun rawEventResetClearsEveryFieldToExplicitAbsentDefaults() {
        val event = MpvRawEvent().apply {
            eventId = MpvNativeBridge.MPV_EVENT_COMMAND_REPLY
            errorCode = -13
            replyUserdata = 99L
            hasEntryId = true
            entryId = 42L
            endReason = MpvNativeBridge.MPV_END_FILE_REASON_ERROR
            endErrorCode = -13
            propertyFormat = MpvNativeBridge.MPV_FORMAT_DOUBLE
            propertyName = "time-pos"
            flagValue = true
            int64Value = 12345L
            doubleValue = 12.34
            commandResultFormat = MpvNativeBridge.MPV_FORMAT_NODE_MAP
            commandResultSummary = "playlist_entry_id=int64=42"
            commandResultTruncated = true
            hasLoadfileEntryId = true
            loadfileEntryId = 42L
        }

        event.reset()

        assertEquals(MpvNativeBridge.MPV_EVENT_NONE, event.eventId)
        assertEquals(0, event.errorCode)
        assertEquals(0L, event.replyUserdata)
        assertFalse(event.hasEntryId)
        assertEquals(0L, event.entryId)
        assertEquals(0, event.endReason)
        assertEquals(0, event.endErrorCode)
        assertEquals(MpvNativeBridge.MPV_FORMAT_NONE, event.propertyFormat)
        assertNull(event.propertyName)
        assertFalse(event.flagValue)
        assertEquals(0L, event.int64Value)
        assertEquals(0.0, event.doubleValue)
        assertEquals(MpvNativeBridge.MPV_FORMAT_NONE, event.commandResultFormat)
        assertNull(event.commandResultSummary)
        assertFalse(event.commandResultTruncated)
        assertFalse(event.hasLoadfileEntryId)
        assertEquals(0L, event.loadfileEntryId)
    }

    @Test
    fun sessionRejectsInvalidArgumentsAndClosedStateWithoutTouchingNativeLibrary() {
        val session = JvmMpvBootstrapSession()
        val event = MpvRawEvent().apply { eventId = MpvNativeBridge.MPV_EVENT_FILE_LOADED }

        // Argument validation runs before handle leasing
        assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(session.loadFileAsync(0L, "/music/a.wav")).error,
        )
        assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(session.loadFileAsync(-1L, "/music/a.wav")).error,
        )
        assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(session.loadFileAsync(1L, "   ")).error,
        )
        assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(session.loadFileAsync(1L, "/music/a\u0000b.wav")).error,
        )
        assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(session.loadFileAsync(1L, "/music/a\uD83Cb.wav")).error,
        )
        assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(session.loadFileAsync(1L, "/music/a.wav", "rep\u00E9at")).error,
        )
        assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(session.commandAsync(0L, arrayOf("stop"))).error,
        )
        assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(session.commandAsync(1L, emptyArray())).error,
        )
        assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(session.commandAsync(1L, arrayOf(""))).error,
        )
        assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(session.setPropertyFlagAsync(0L, "pause", true)).error,
        )
        assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(session.setPropertyFlagAsync(1L, "pa\u00E9se", true)).error,
        )
        assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(session.observeProperty(0L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG)).error,
        )
        assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(session.getPropertyAsync(0L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG)).error,
        )
        assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(session.getPropertyAsync(1L, "", MpvNativeBridge.MPV_FORMAT_FLAG)).error,
        )
        assertIs<EngineError.InvalidArgument>(
            assertIs<EngineResult.Failure>(session.getPropertyAsync(1L, "pa\u00E9se", MpvNativeBridge.MPV_FORMAT_FLAG)).error,
        )
        // Unsupported observe formats must be rejected before handle leasing (INT64 is now supported)
        val unsupportedObserveFormats = listOf(
            MpvNativeBridge.MPV_FORMAT_STRING,
            MpvNativeBridge.MPV_FORMAT_NODE_MAP,
            -1,
            99,
        )
        for (format in unsupportedObserveFormats) {
            val err = assertIs<EngineError.InvalidArgument>(
                assertIs<EngineResult.Failure>(session.observeProperty(1L, "prop", format)).error,
            )
            assertEquals("format", err.parameter, "Expected format rejection for $format")
        }
        // getPropertyAsync rejects MPV_FORMAT_NONE in addition to unsupported observe formats
        for (format in listOf(MpvNativeBridge.MPV_FORMAT_NONE) + unsupportedObserveFormats) {
            val err = assertIs<EngineError.InvalidArgument>(
                assertIs<EngineResult.Failure>(session.getPropertyAsync(1L, "prop", format)).error,
            )
            assertEquals("format", err.parameter, "Expected getPropertyAsync format rejection for $format")
        }
        // Invalid timeouts (NaN, Infinity, negative infinite, above MAX_WAIT_TIMEOUT_SECONDS) must reset outEvent
        val invalidTimeouts = listOf(
            Double.NaN,
            Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY,
            -1.0,
            MpvNativeBridge.MAX_WAIT_TIMEOUT_SECONDS + 1.0,
        )
        for (timeout in invalidTimeouts) {
            event.eventId = MpvNativeBridge.MPV_EVENT_FILE_LOADED
            assertIs<EngineError.InvalidArgument>(
                assertIs<EngineResult.Failure>(session.waitEvent(timeout, event)).error,
            )
            assertEquals(MpvNativeBridge.MPV_EVENT_NONE, event.eventId, "Invalid timeout $timeout must reset outEvent")
        }

        // Closing-capable ops are safe no-ops without a handle
        assertFalse(session.wakeup())
        assertFalse(session.abortAsyncCommand(0L))
        assertFalse(session.abortAsyncCommand(1L))

        // Ordinary ops return InvalidState before create()
        assertEquals(
            "NoHandle",
            assertIs<EngineError.InvalidState>(
                assertIs<EngineResult.Failure>(session.commandAsync(1L, arrayOf("stop"))).error,
            ).currentState,
        )
        assertEquals(
            "NoHandle",
            assertIs<EngineError.InvalidState>(
                assertIs<EngineResult.Failure>(session.loadFileAsync(1L, "/music/a.wav")).error,
            ).currentState,
        )
        assertEquals(
            "NoHandle",
            assertIs<EngineError.InvalidState>(
                assertIs<EngineResult.Failure>(session.setPropertyFlagAsync(1L, "pause", true)).error,
            ).currentState,
        )
        assertEquals(
            "NoHandle",
            assertIs<EngineError.InvalidState>(
                assertIs<EngineResult.Failure>(session.observeProperty(1L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG)).error,
            ).currentState,
        )
        assertEquals(
            "NoHandle",
            assertIs<EngineError.InvalidState>(
                assertIs<EngineResult.Failure>(session.getPropertyAsync(1L, "playlist-count", MpvNativeBridge.MPV_FORMAT_INT64)).error,
            ).currentState,
        )
        assertEquals(
            "NoHandle",
            assertIs<EngineError.InvalidState>(
                assertIs<EngineResult.Failure>(session.waitEvent(0.0, event)).error,
            ).currentState,
        )

        // After destroy(), all ops stay rejected
        session.destroy()
        assertEquals(
            "Destroyed",
            assertIs<EngineError.InvalidState>(
                assertIs<EngineResult.Failure>(session.commandAsync(1L, arrayOf("stop"))).error,
            ).currentState,
        )
        assertEquals(
            "Destroyed",
            assertIs<EngineError.InvalidState>(
                assertIs<EngineResult.Failure>(session.getPropertyAsync(1L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG)).error,
            ).currentState,
        )
        assertFalse(session.wakeup())
        assertFalse(session.abortAsyncCommand(1L))
    }
}
