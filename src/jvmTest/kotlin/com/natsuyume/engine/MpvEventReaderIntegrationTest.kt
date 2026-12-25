package com.natsuyume.engine

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.internal.JvmMpvBootstrapSession
import com.natsuyume.engine.internal.MpvEventReader
import com.natsuyume.engine.internal.MpvEventReaderExit
import com.natsuyume.engine.internal.MpvEventReaderState
import com.natsuyume.engine.internal.MpvEventSnapshot
import com.natsuyume.engine.internal.MpvNativeBridge
import com.natsuyume.engine.internal.MpvRawEvent
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MpvEventReaderIntegrationTest {
    private fun createInitializedSession(): JvmMpvBootstrapSession {
        val session = JvmMpvBootstrapSession()
        try {
            assertEquals(EngineResult.Success(Unit), session.load())
            assertEquals(EngineResult.Success(Unit), session.create())
            assertEquals(EngineResult.Success(Unit), session.setOption("vo", "null"))
            assertEquals(EngineResult.Success(Unit), session.setOption("vid", "no"))
            assertEquals(EngineResult.Success(Unit), session.setOption("audio-display", "no"))
            assertEquals(EngineResult.Success(Unit), session.setOption("ao", "null"))
            assertEquals(EngineResult.Success(Unit), session.initialize())
            return session
        } catch (primary: Throwable) {
            try {
                session.destroy()
            } catch (cleanup: Throwable) {
                if (primary !== cleanup) {
                    primary.addSuppressed(cleanup)
                }
            }
            throw primary
        }
    }

    private fun cleanupReaderAndSession(
        reader: MpvEventReader,
        session: JvmMpvBootstrapSession,
        primaryFailure: Throwable?,
    ) {
        var failure = primaryFailure
        try {
            reader.stop()
        } catch (cleanup: Throwable) {
            if (failure == null) {
                failure = cleanup
            } else if (failure !== cleanup) {
                failure.addSuppressed(cleanup)
            }
        } finally {
            try {
                session.destroy()
            } catch (cleanup: Throwable) {
                if (failure == null) {
                    failure = cleanup
                } else if (failure !== cleanup) {
                    failure.addSuppressed(cleanup)
                }
            }
        }
        if (primaryFailure == null && failure != null) {
            throw failure
        }
    }

    @Test
    fun deliversImmutableRawEventsFromRealLibmpvAndStopsCleanlyBeforeDestroy() {
        val session = createInitializedSession()
        val received = Collections.synchronizedList(mutableListOf<MpvEventSnapshot>())
        val sawPauseTrue = CountDownLatch(1)
        val sawSetPropReply = CountDownLatch(1)
        val sawCommandReply = CountDownLatch(1)

        val reader = MpvEventReader(
            source = session,
            onEvent = { ev ->
                received.add(ev)
                when (ev.eventId) {
                    MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE -> {
                        if (ev.replyUserdata == 10L &&
                            ev.propertyName == "pause" &&
                            ev.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG &&
                            ev.flagValue
                        ) {
                            sawPauseTrue.countDown()
                        }
                    }

                    MpvNativeBridge.MPV_EVENT_SET_PROPERTY_REPLY -> {
                        if (ev.replyUserdata == 20L && ev.errorCode == 0) {
                            sawSetPropReply.countDown()
                        }
                    }

                    MpvNativeBridge.MPV_EVENT_COMMAND_REPLY -> {
                        if (ev.replyUserdata == 30L && ev.errorCode == 0) {
                            sawCommandReply.countDown()
                        }
                    }
                }
            },
        )

        var primaryFailure: Throwable? = null
        try {
            assertEquals(EngineResult.Success(Unit), reader.start())
            assertEquals(
                EngineResult.Success(Unit),
                session.observeProperty(10L, "pause", MpvNativeBridge.MPV_FORMAT_FLAG),
            )
            assertEquals(
                EngineResult.Success(Unit),
                session.setPropertyFlagAsync(20L, "pause", true),
            )
            assertEquals(
                EngineResult.Success(Unit),
                session.commandAsync(30L, arrayOf("stop")),
            )

            assertTrue(sawPauseTrue.await(5, TimeUnit.SECONDS), "Expected pause=true property event")
            assertTrue(sawSetPropReply.await(5, TimeUnit.SECONDS), "Expected SET_PROPERTY_REPLY(20)")
            assertTrue(sawCommandReply.await(5, TimeUnit.SECONDS), "Expected COMMAND_REPLY(30)")

            // Normal shutdown order: reader.stop() before session.destroy()
            val stopStartNs = System.nanoTime()
            assertEquals(EngineResult.Success(Unit), reader.stop())
            val stopElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStartNs)
            assertTrue(stopElapsedMs < 1_000L, "Expected wakeup-driven stop < 1000ms, took ${stopElapsedMs}ms")
            assertEquals(MpvEventReaderState.Stopped, reader.currentState())
            assertEquals(MpvEventReaderExit.Stopped, reader.terminalExit())
        } catch (t: Throwable) {
            primaryFailure = t
            throw t
        } finally {
            cleanupReaderAndSession(reader, session, primaryFailure)
        }

        // Verify snapshots stayed immutable with no MPV_EVENT_NONE leakage or field carryover
        val snapshotCopy = received.toList()
        assertTrue(snapshotCopy.none { it.eventId == MpvNativeBridge.MPV_EVENT_NONE })
        val reply = snapshotCopy.first { it.eventId == MpvNativeBridge.MPV_EVENT_COMMAND_REPLY && it.replyUserdata == 30L }
        assertFalse(reply.hasEntryId)
        assertNull(reply.propertyName)

        // Post-destroy waitEvent is rejected cleanly
        val probe = MpvRawEvent()
        assertIs<EngineError.InvalidState>(
            assertIs<EngineResult.Failure>(session.waitEvent(0.0, probe)).error,
        )
    }

    @Test
    fun quitCommandDeliversShutdownEventOnceAndTerminatesReaderCleanly() {
        val session = createInitializedSession()
        val shutdownEvents = Collections.synchronizedList(mutableListOf<MpvEventSnapshot>())
        val terminated = CountDownLatch(1)
        val reader = MpvEventReader(
            source = session,
            onEvent = { ev ->
                if (ev.eventId == MpvNativeBridge.MPV_EVENT_SHUTDOWN) {
                    shutdownEvents.add(ev)
                }
            },
            onTerminated = { terminated.countDown() },
        )

        var primaryFailure: Throwable? = null
        try {
            assertEquals(EngineResult.Success(Unit), reader.start())
            assertEquals(EngineResult.Success(Unit), session.commandAsync(1L, arrayOf("quit")))

            assertTrue(terminated.await(5, TimeUnit.SECONDS), "Expected reader to exit on MPV_EVENT_SHUTDOWN")
            assertEquals(EngineResult.Success(Unit), reader.stop())
            assertEquals(1, shutdownEvents.size)
            assertEquals(MpvEventReaderState.Stopped, reader.currentState())
            assertEquals(MpvEventReaderExit.ShutdownEventReceived, reader.terminalExit())
        } catch (t: Throwable) {
            primaryFailure = t
            throw t
        } finally {
            cleanupReaderAndSession(reader, session, primaryFailure)
        }
    }

    @Test
    fun destroyWithoutPriorStopRecordsUnexpectedInvalidStateFailureAndPreservesIt() {
        val session = createInitializedSession()
        val terminated = CountDownLatch(1)
        val reader = MpvEventReader(
            source = session,
            onEvent = {},
            onTerminated = { terminated.countDown() },
        )

        var primaryFailure: Throwable? = null
        try {
            assertEquals(EngineResult.Success(Unit), reader.start())
            // Intentionally bypass normal order (destroy before stop) to verify gate safety and failure preservation.
            session.destroy()

            assertTrue(terminated.await(5, TimeUnit.SECONDS), "Expected reader to exit after session.destroy()")
            assertEquals(MpvEventReaderState.Failed, reader.currentState())
            val exit = assertIs<MpvEventReaderExit.Error>(reader.terminalExit())
            assertIs<EngineError.InvalidState>(exit.error)

            // Subsequent stop() must not erase the terminal failure.
            assertEquals(EngineResult.Success(Unit), reader.stop())
            assertEquals(MpvEventReaderState.Failed, reader.currentState())
            assertEquals(exit, reader.terminalExit())
        } catch (t: Throwable) {
            primaryFailure = t
            throw t
        } finally {
            cleanupReaderAndSession(reader, session, primaryFailure)
        }
    }
}
