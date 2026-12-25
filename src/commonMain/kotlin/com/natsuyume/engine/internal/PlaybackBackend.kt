package com.natsuyume.engine.internal

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.model.MediaDuration
import com.natsuyume.engine.model.PlaybackPosition
import com.natsuyume.engine.model.TrackRef

/**
 * Playback command requests submitted synchronously to a [PlaybackBackend].
 *
 * Every command carries the session [generation] allocated by [PlaybackStateStore] at the
 * time the command was prepared. A successful [PlaybackBackend.submit] call means only that
 * the backend accepted the request for execution; it does not mean the playback state has
 * already transitioned. Confirmed state observations and asynchronous command outcomes arrive
 * later as [BackendEvent] values.
 */
internal sealed interface PlaybackCommand {
    val generation: Long

    /**
     * Requests loading [track]. Defaults to auto-play (`autoPlay = true`) per approved M5 policy.
     */
    data class Load(
        override val generation: Long,
        val track: TrackRef,
        val autoPlay: Boolean = true,
    ) : PlaybackCommand

    /**
     * Requests starting or resuming playback for session [generation].
     */
    data class Play(
        override val generation: Long,
    ) : PlaybackCommand

    /**
     * Requests pausing active playback for session [generation].
     */
    data class Pause(
        override val generation: Long,
    ) : PlaybackCommand

    /**
     * Requests stopping playback and unloading media for session [generation].
     */
    data class Stop(
        override val generation: Long,
    ) : PlaybackCommand

    /**
     * Requests seeking to [position] within session [generation]. Defaults to exact absolute
     * seek (`exact = true`) per approved M5 policy.
     */
    data class Seek(
        override val generation: Long,
        val position: PlaybackPosition,
        val exact: Boolean = true,
    ) : PlaybackCommand
}

/**
 * Reason reported when a backend finishes or aborts a loaded media entry.
 */
internal enum class EndReason {
    EOF,
    STOP,
    QUIT,
    ERROR,
    REDIRECT,
    UNKNOWN,
}

/**
 * Typed observations and asynchronous command replies emitted by a [PlaybackBackend].
 *
 * Events carry only correlation information that a backend can honestly supply:
 * - [CommandCompleted] carries the caller-assigned positive [CommandCompleted.requestId]
 *   passed to [PlaybackBackend.submit].
 * - [FileStarted] and [FileEnded] carry an optional opaque backend-assigned [entryId]
 *   (for example, libmpv's `playlist_entry_id` in M5.3+). This contract does **not** assume
 *   that submitting [PlaybackCommand.Load] synchronously returns an entry ID.
 * - Property and lifecycle notifications without backend entry IDs are correlated by the
 *   event consumer (M5.4) together with [PlaybackStateStore]'s generation token.
 *
 * Note on M1 compatibility: `EOF` reported outside `PlaybackState.Playing` must be handled
 * explicitly in M5.4 without arbitrarily weakening M1's transition graph.
 */
internal sealed interface BackendEvent {
    /**
     * Asynchronous completion reply for a previously submitted command identified by [requestId].
     *
     * [error] is `null` when the backend completed the command successfully.
     */
    data class CommandCompleted(
        val requestId: Long,
        val error: EngineError? = null,
    ) : BackendEvent {
        init {
            require(requestId > 0L) { "CommandCompleted requestId must be positive: $requestId" }
        }
    }

    /**
     * Notification that the backend began loading a media entry.
     *
     * [entryId] is an optional opaque backend-assigned identifier matching a later [FileEnded].
     */
    data class FileStarted(
        val entryId: Long? = null,
    ) : BackendEvent

    /**
     * Notification that the current media entry finished loading headers and is ready/starting.
     */
    data object FileLoaded : BackendEvent

    /**
     * Notification that a media entry ended or was unloaded.
     *
     * When [reason] is [EndReason.ERROR], [error] must be non-null.
     */
    data class FileEnded(
        val reason: EndReason,
        val error: EngineError? = null,
        val entryId: Long? = null,
    ) : BackendEvent {
        init {
            require(reason != EndReason.ERROR || error != null) {
                "FileEnded with EndReason.ERROR must include an EngineError"
            }
        }
    }

    /**
     * Observed change in the backend pause flag.
     */
    data class PauseChanged(val paused: Boolean) : BackendEvent

    /**
     * Observed change in whether the backend playback core is idle.
     */
    data class CoreIdleChanged(val coreIdle: Boolean) : BackendEvent

    /**
     * Observed change in whether no media entry is loaded.
     */
    data class IdleActiveChanged(val idleActive: Boolean) : BackendEvent

    /**
     * Observed playback position update, or `null` when unavailable.
     */
    data class PositionChanged(val position: PlaybackPosition?) : BackendEvent

    /**
     * Observed media duration update, or `null` when unavailable.
     */
    data class DurationChanged(val duration: MediaDuration?) : BackendEvent

    /**
     * Observed change in whether end-of-file has been reached (relevant with `keep-open=yes`).
     */
    data class EofReachedChanged(val eofReached: Boolean) : BackendEvent

    /**
     * Notification that a seek operation began.
     */
    data object SeekStarted : BackendEvent

    /**
     * Notification that playback restarted (for example after load or seek).
     */
    data object PlaybackRestarted : BackendEvent

    /**
     * Notification that the backend dropped at least one event due to queue overflow.
     */
    data object EventQueueOverflow : BackendEvent

    /**
     * Notification that the backend is shutting down.
     */
    data object BackendShutdown : BackendEvent
}

/**
 * Listener receiving [BackendEvent] observations emitted by a [PlaybackBackend].
 */
internal fun interface BackendEventListener {
    fun onEvent(event: BackendEvent)
}

/**
 * Minimal, platform-independent internal boundary between Kotlin playback orchestration and
 * a concrete playback backend.
 *
 * Implementations must keep raw native handles, pointers, and JNI types completely hidden
 * behind this interface and must never mutate [PlaybackStateStore] directly.
 *
 * [submit] is synchronous for submission only; acceptance does not imply the requested state
 * transition has completed. Asynchronous replies and state observations arrive via the
 * listener registered with [setEventListener].
 */
internal interface PlaybackBackend {
    /**
     * Submits [command] tagged with a caller-assigned positive [requestId].
     */
    fun submit(requestId: Long, command: PlaybackCommand): EngineResult<Unit>

    /**
     * Registers or clears (`null`) the single listener receiving [BackendEvent] observations.
     */
    fun setEventListener(listener: BackendEventListener?)
}
