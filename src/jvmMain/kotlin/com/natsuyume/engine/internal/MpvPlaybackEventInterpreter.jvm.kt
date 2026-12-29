package com.natsuyume.engine.internal

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.model.MediaDuration
import com.natsuyume.engine.model.PlaybackPosition
import com.natsuyume.engine.model.TrackRef
import com.natsuyume.engine.state.EngineLifecycleState
import com.natsuyume.engine.state.PlaybackState
import kotlin.math.roundToLong

internal enum class InterpreterHealth {
    Active,
    DegradedOverflow,
    Stopped,
    ReaderFailed,
}

internal enum class EntryPhase {
    AwaitingStartFile,
    Starting,
    Ready,
    Playing,
    Paused,
    Ended,
    Failed,
    Stopped,
}

internal data class PropertyReplyError(
    val requestId: Long,
    val propertyName: String?,
    val errorCode: Int,
)

internal data class EofQueryFailure(
    val requestId: Long?,
    val generation: Long,
    val entryId: Long?,
    val message: String,
    val error: EngineError? = null,
)

internal data class InterpreterDiagnostics(
    val health: InterpreterHealth,
    val activeGeneration: Long?,
    val confirmedEntryId: Long?,
    val activePhase: EntryPhase?,
    val eofObserved: Boolean,
    val pendingEofQueryRequestId: Long?,
    val eofQueryFailureCount: Long,
    val lastEofQueryFailure: EofQueryFailure?,
    val overflowCount: Long,
    val overflowEpoch: Long,
    val evictedRecordCount: Long,
    val uncorrelatedEventCount: Long,
    val terminalReaderExit: MpvEventReaderExit?,
    val lastPropertyReplyError: PropertyReplyError?,
    val pendingCommandCount: Int,
    val pendingByEntryIdCount: Int,
    val unmatchedStartCount: Int,
    val unmatchedEndCount: Int,
)

/**
 * Generation-aware interpreter that consumes immutable [MpvEventSnapshot] values from
 * [MpvEventReader] and applies defensible updates to M4's authoritative [PlaybackStateStore].
 *
 * Ownership & concurrency invariants:
 * - Owns zero native handles, reader threads, or queue state.
 * - [lock] is a strict leaf lock guarding correlation tables and diagnostics only; it is
 *   **never** held while calling [PlaybackStateStore], native APIs, or external callbacks.
 * - Pending loads must be registered via [registerPendingLoad] **before** submitting the
 *   asynchronous native load command, and discarded via [discardPending] if synchronous
 *   submission fails.
 * - Never assumes FIFO ordering between load commands and `START_FILE` events.
 * - Quarantines entry-ID-less events (`FILE_LOADED`, `PLAYBACK_RESTART`, `PROPERTY_CHANGE`)
 *   while an active entry has no confirmed `playlist_entry_id` or while degraded by
 *   `MPV_EVENT_QUEUE_OVERFLOW`.
 * - Tracks a monotonic `overflowEpoch` advanced whenever `MPV_EVENT_QUEUE_OVERFLOW` is
 *   processed. Pre-overflow pending commands, entry-ID mappings, unmatched buffers, and
 *   stale active-entry flags are invalidated; recovery to [InterpreterHealth.Active]
 *   requires a confirmed `START_FILE` for a load registered after the overflow boundary
 *   with a strictly newer generation.
 * - Preserves M1 transition rules (`Ready -> Paused`, `Ready -> Ended`, `Paused -> Ended`
 *   are never attempted).
 * - Keeps reader termination failures strictly distinct from playback track failures and
 *   never mutates `EngineLifecycleState`.
 */
internal class MpvPlaybackEventInterpreter(
    private val stateStore: PlaybackStateStore,
    private val errorStringProvider: (Int) -> String = { code -> "mpv error $code" },
    private val maxPendingEntries: Int = DEFAULT_MAX_PENDING_ENTRIES,
    private val maxUnmatchedEntries: Int = DEFAULT_MAX_UNMATCHED_ENTRIES,
    private val requestIdProvider: (() -> Long)? = null,
    private val propertyQuerySubmitter: ((requestId: Long, propertyName: String, format: Int) -> EngineResult<Unit>)? = null,
    private val beforeExecuteStoreAction: (() -> Unit)? = null,
) {
    init {
        require(maxPendingEntries > 0) { "maxPendingEntries must be positive: $maxPendingEntries" }
        require(maxUnmatchedEntries > 0) { "maxUnmatchedEntries must be positive: $maxUnmatchedEntries" }
    }

    private sealed interface PendingCommand {
        val requestId: Long
        val generation: Long
        val overflowEpoch: Long

        data class Load(
            override val requestId: Long,
            override val generation: Long,
            override val overflowEpoch: Long,
            val track: TrackRef,
            val autoPlay: Boolean,
            val entryId: Long? = null,
        ) : PendingCommand

        data class Stop(
            override val requestId: Long,
            override val generation: Long,
            override val overflowEpoch: Long,
        ) : PendingCommand

        data class GetProperty(
            override val requestId: Long,
            override val generation: Long,
            override val overflowEpoch: Long,
            val propertyName: String,
            val entryId: Long? = null,
            val purpose: GetPropertyPurpose = GetPropertyPurpose.General,
        ) : PendingCommand
    }

    private enum class GetPropertyPurpose {
        General,
        EofDisambiguation,
    }

    private data class UnmatchedStart(
        val entryId: Long,
    )

    private data class UnmatchedEnd(
        val entryId: Long,
        val reason: Int,
        val endErrorCode: Int,
    )

    private data class ActiveEntry(
        val generation: Long,
        val overflowEpoch: Long,
        var track: TrackRef,
        val autoPlay: Boolean,
        var phase: EntryPhase,
        var entryId: Long? = null,
        var stopRequested: Boolean = false,
        var eofObserved: Boolean = false,
        var lastPause: Boolean? = null,
        var lastPosition: PlaybackPosition? = null,
        val isReplacement: Boolean = false,
        var positionSynced: Boolean = false,
        var durationSynced: Boolean = false,
        var pendingEofQueryRequestId: Long? = null,
    )

    private sealed interface StoreAction {
        data object None : StoreAction
        data class RequestEofDisambiguationQuery(
            val generation: Long,
            val entryId: Long,
        ) : StoreAction

        data class Transition(
            val generation: Long,
            val overflowEpoch: Long,
            val nextState: PlaybackState,
            val onAppliedPhase: EntryPhase?,
            val clearActiveOnApplied: Boolean = false,
        ) : StoreAction

        data class UpdatePosition(
            val generation: Long,
            val overflowEpoch: Long,
            val position: PlaybackPosition,
        ) : StoreAction

        data class UpdateDuration(
            val generation: Long,
            val overflowEpoch: Long,
            val duration: MediaDuration,
        ) : StoreAction
    }

    private val lock = LifecycleMonitor()

    // Guarded by lock
    private var health: InterpreterHealth = InterpreterHealth.Active
    private var latestLoadGeneration: Long = 0L
    private var overflowEpoch: Long = 0L
    private var overflowGeneration: Long = -1L
    private var inFlightStoreActions: Int = 0
    private var overflowWaiters: Int = 0
    private var lastConfirmedEntryId: Long? = null
    // Captured strictly before any load has ever been registered or promoted (initial observeProperty value).
    // Cleared as soon as the first confirmed entry is promoted (or any second load is registered).
    private var initialPauseBeforeAnyLoad: Boolean? = null
    private var activeEntry: ActiveEntry? = null
    private val pendingCommands = LinkedHashMap<Long, PendingCommand>()
    private val pendingByEntryId = LinkedHashMap<Long, PendingCommand.Load>()
    private val unmatchedStarts = LinkedHashMap<Long, UnmatchedStart>()
    private val unmatchedEnds = LinkedHashMap<Long, UnmatchedEnd>()
    private var overflowCount: Long = 0L
    private var evictedRecordCount: Long = 0L
    private var uncorrelatedEventCount: Long = 0L
    private var terminalReaderExit: MpvEventReaderExit? = null
    private var lastPropertyReplyError: PropertyReplyError? = null
    private var eofQueryFailureCount: Long = 0L
    private var lastEofQueryFailure: EofQueryFailure? = null

    fun diagnostics(): InterpreterDiagnostics = lock.withLock {
        InterpreterDiagnostics(
            health = health,
            activeGeneration = activeEntry?.generation,
            confirmedEntryId = activeEntry?.entryId,
            activePhase = activeEntry?.phase,
            eofObserved = activeEntry?.eofObserved ?: false,
            pendingEofQueryRequestId = activeEntry?.pendingEofQueryRequestId?.takeIf { it > 0L },
            eofQueryFailureCount = eofQueryFailureCount,
            lastEofQueryFailure = lastEofQueryFailure,
            overflowCount = overflowCount,
            overflowEpoch = overflowEpoch,
            evictedRecordCount = evictedRecordCount,
            uncorrelatedEventCount = uncorrelatedEventCount,
            terminalReaderExit = terminalReaderExit,
            lastPropertyReplyError = lastPropertyReplyError,
            pendingCommandCount = pendingCommands.size,
            pendingByEntryIdCount = pendingByEntryId.size,
            unmatchedStartCount = unmatchedStarts.size,
            unmatchedEndCount = unmatchedEnds.size,
        )
    }

    /**
     * Registers a pending load **before** submitting the native asynchronous `loadfile` command.
     *
     * Calling this before submission ensures events arriving before `submit()` returns can be
     * correlated safely. Supersedes any older active entry correlation state.
     */
    fun registerPendingLoad(
        requestId: Long,
        generation: Long,
        track: TrackRef,
        autoPlay: Boolean = true,
    ) {
        require(requestId > 0L) { "requestId must be positive: $requestId" }
        require(generation > 0L) { "generation must be positive: $generation" }
        lock.withLock {
            if (health === InterpreterHealth.ReaderFailed || health === InterpreterHealth.Stopped) {
                return@withLock
            }
            val load = PendingCommand.Load(
                requestId = requestId,
                generation = generation,
                overflowEpoch = overflowEpoch,
                track = track,
                autoPlay = autoPlay,
            )
            putBounded(pendingCommands, requestId, load, maxPendingEntries, ::onPendingCommandEvictedLocked)
            if (generation >= latestLoadGeneration) {
                if (latestLoadGeneration > 0L) {
                    initialPauseBeforeAnyLoad = null
                }
                latestLoadGeneration = generation
                // Quarantine entry-ID-less events until START_FILE confirms the new entry ID.
                activeEntry = ActiveEntry(
                    generation = generation,
                    overflowEpoch = overflowEpoch,
                    track = track,
                    autoPlay = autoPlay,
                    phase = EntryPhase.AwaitingStartFile,
                    isReplacement = lastConfirmedEntryId != null,
                )
            }
        }
    }

    /**
     * Registers an explicit stop request **before** submitting the native `stop` command so
     * an explicit stop can be distinguished from a replacement-induced `END_FILE(STOP)`.
     */
    fun registerPendingStop(
        requestId: Long,
        generation: Long,
    ) {
        require(requestId > 0L) { "requestId must be positive: $requestId" }
        require(generation > 0L) { "generation must be positive: $generation" }
        lock.withLock {
            if (health === InterpreterHealth.ReaderFailed || health === InterpreterHealth.Stopped) {
                return@withLock
            }
            putBounded(
                pendingCommands,
                requestId,
                PendingCommand.Stop(
                    requestId = requestId,
                    generation = generation,
                    overflowEpoch = overflowEpoch,
                ),
                maxPendingEntries,
                ::onPendingCommandEvictedLocked,
            )
            val current = activeEntry
            if (current != null &&
                current.generation == generation &&
                current.overflowEpoch == overflowEpoch
            ) {
                current.stopRequested = true
            }
        }
    }

    /**
     * Registers an asynchronous property query **before** calling `getPropertyAsync()`.
     */
    fun registerPendingGetProperty(
        requestId: Long,
        generation: Long,
        propertyName: String,
    ) {
        require(requestId > 0L) { "requestId must be positive: $requestId" }
        require(generation >= 0L) { "generation must not be negative: $generation" }
        require(propertyName.isNotBlank()) { "propertyName must not be blank" }
        lock.withLock {
            if (health === InterpreterHealth.ReaderFailed || health === InterpreterHealth.Stopped) {
                return@withLock
            }
            putBounded(
                pendingCommands,
                requestId,
                PendingCommand.GetProperty(
                    requestId = requestId,
                    generation = generation,
                    overflowEpoch = overflowEpoch,
                    propertyName = propertyName,
                ),
                maxPendingEntries,
                ::onPendingCommandEvictedLocked,
            )
        }
    }

    /**
     * Discards a pending registration after synchronous submission failure.
     *
     * Does not fabricate any [PlaybackStateStore] transition.
     */
    fun discardPending(requestId: Long) {
        lock.withLock {
            val removed = pendingCommands.remove(requestId) ?: return@withLock
            when (removed) {
                is PendingCommand.Load -> {
                    val entryId = removed.entryId
                    if (entryId != null && removed.overflowEpoch == overflowEpoch) {
                        pendingByEntryId.remove(entryId)
                    }
                    val current = activeEntry
                    if (current != null &&
                        current.generation == removed.generation &&
                        current.overflowEpoch == removed.overflowEpoch &&
                        current.entryId == null
                    ) {
                        activeEntry = null
                    }
                }

                is PendingCommand.Stop -> {
                    val current = activeEntry
                    if (current != null &&
                        current.generation == removed.generation &&
                        current.overflowEpoch == removed.overflowEpoch
                    ) {
                        current.stopRequested = false
                    }
                }

                is PendingCommand.GetProperty -> {
                    if (removed.purpose === GetPropertyPurpose.EofDisambiguation) {
                        clearPendingEofQueryGuardLocked(removed.generation, removed.entryId, removed.requestId)
                    }
                }
            }
        }
    }

    /**
     * Consumes one immutable [MpvEventSnapshot] delivered by [MpvEventReader].
     *
     * Reads [PlaybackStateStore.currentContext] and applies resulting state updates strictly
     * outside [lock]. Unexpected exceptions from [PlaybackStateStore] propagate untouched.
     */
    fun onEvent(snapshot: MpvEventSnapshot) {
        val ctx = stateStore.currentContext()
        val action = lock.withLock {
            if (health === InterpreterHealth.ReaderFailed || health === InterpreterHealth.Stopped) {
                return@withLock StoreAction.None
            }
            if (ctx.lifecycleState !== EngineLifecycleState.Ready) {
                clearCorrelationTablesLocked()
                return@withLock StoreAction.None
            }

            when (snapshot.eventId) {
                MpvNativeBridge.MPV_EVENT_NONE -> StoreAction.None
                MpvNativeBridge.MPV_EVENT_COMMAND_REPLY -> handleCommandReplyLocked(snapshot, ctx)
                MpvNativeBridge.MPV_EVENT_START_FILE -> handleStartFileLocked(snapshot, ctx)
                MpvNativeBridge.MPV_EVENT_END_FILE -> handleEndFileLocked(snapshot, ctx)
                MpvNativeBridge.MPV_EVENT_FILE_LOADED -> handleFileLoadedLocked(ctx)
                MpvNativeBridge.MPV_EVENT_PLAYBACK_RESTART -> handlePlaybackRestartLocked(ctx)
                MpvNativeBridge.MPV_EVENT_PROPERTY_CHANGE -> handlePropertyChangeLocked(snapshot, ctx)
                MpvNativeBridge.MPV_EVENT_GET_PROPERTY_REPLY -> handleGetPropertyReplyLocked(snapshot, ctx)
                MpvNativeBridge.MPV_EVENT_QUEUE_OVERFLOW -> handleQueueOverflowLocked(ctx)
                MpvNativeBridge.MPV_EVENT_SHUTDOWN -> StoreAction.None
                else -> StoreAction.None
            }
        }

        if (action !== StoreAction.None) {
            beforeExecuteStoreAction?.invoke()
        }
        executeStoreAction(action)
    }

    /**
     * Records terminal exit information from [MpvEventReader.onTerminated].
     *
     * Reader failures remain distinct from playback track failures and never mutate
     * [PlaybackStateStore] or `EngineLifecycleState`. Terminal failures are never erased.
     */
    fun onReaderTerminated(exit: MpvEventReaderExit) {
        lock.withLock {
            when (exit) {
                is MpvEventReaderExit.Error,
                is MpvEventReaderExit.UnexpectedFailure,
                -> {
                    if (terminalReaderExit !is MpvEventReaderExit.Error &&
                        terminalReaderExit !is MpvEventReaderExit.UnexpectedFailure
                    ) {
                        terminalReaderExit = exit
                    }
                    health = InterpreterHealth.ReaderFailed
                    clearCorrelationTablesLocked()
                }

                MpvEventReaderExit.Stopped,
                MpvEventReaderExit.ShutdownEventReceived,
                -> {
                    if (health !== InterpreterHealth.ReaderFailed) {
                        terminalReaderExit = exit
                        health = InterpreterHealth.Stopped
                        clearCorrelationTablesLocked()
                    }
                }
            }
            lock.signalAll()
        }
    }

    private fun handleCommandReplyLocked(
        snapshot: MpvEventSnapshot,
        ctx: PlaybackStateStore.PlaybackContext,
    ): StoreAction {
        val pending = pendingCommands.remove(snapshot.replyUserdata)
        if (pending == null) {
            uncorrelatedEventCount++
            return StoreAction.None
        }
        if (pending.overflowEpoch != overflowEpoch) {
            uncorrelatedEventCount++
            return StoreAction.None
        }
        return when (pending) {
            is PendingCommand.Load -> {
                if (pending.generation < latestLoadGeneration || pending.generation != ctx.activeGeneration) {
                    // Superseded by a newer generation; never let an old reply mutate newer state.
                    uncorrelatedEventCount++
                    return StoreAction.None
                }
                if (health === InterpreterHealth.DegradedOverflow && pending.generation <= overflowGeneration) {
                    // Pre-overflow generation cannot repopulate entry mappings or mutate state.
                    uncorrelatedEventCount++
                    return StoreAction.None
                }
                if (snapshot.errorCode < 0) {
                    val error = backendError(
                        code = snapshot.errorCode,
                        operation = "loadfile",
                        prefix = "loadfile command failed",
                    )
                    return StoreAction.Transition(
                        generation = pending.generation,
                        overflowEpoch = pending.overflowEpoch,
                        nextState = PlaybackState.Failed(pending.track, error),
                        onAppliedPhase = EntryPhase.Failed,
                    )
                }

                // Command acceptance (errorCode == 0) does NOT mean media loaded.
                if (snapshot.hasLoadfileEntryId && snapshot.loadfileEntryId > 0L) {
                    val entryId = snapshot.loadfileEntryId
                    val bound = pending.copy(entryId = entryId)
                    putBounded(pendingByEntryId, entryId, bound, maxPendingEntries)

                    // Reconcile buffered START_FILE / END_FILE that arrived before COMMAND_REPLY.
                    val matchedStart = unmatchedStarts.remove(entryId)
                    if (matchedStart != null) {
                        promoteConfirmedEntryLocked(bound, entryId, ctx)
                    }
                    val matchedEnd = unmatchedEnds.remove(entryId)
                    if (matchedEnd != null) {
                        return interpretEndFileLocked(
                            targetGeneration = bound.generation,
                            targetEpoch = bound.overflowEpoch,
                            targetTrack = bound.track,
                            entryId = entryId,
                            reason = matchedEnd.reason,
                            endErrorCode = matchedEnd.endErrorCode,
                            ctx = ctx,
                        )
                    }
                } else {
                    // Missing or malformed playlist_entry_id: never fabricate an ID, assume FIFO,
                    // or infer ownership from an unmatched START_FILE (even when only one load is pending).
                    uncorrelatedEventCount++
                }
                StoreAction.None
            }

            is PendingCommand.Stop -> {
                if (health === InterpreterHealth.DegradedOverflow && pending.generation <= overflowGeneration) {
                    uncorrelatedEventCount++
                    return StoreAction.None
                }
                if (snapshot.errorCode < 0) {
                    val current = activeEntry
                    if (current != null &&
                        current.generation == pending.generation &&
                        current.overflowEpoch == pending.overflowEpoch
                    ) {
                        current.stopRequested = false
                    }
                }
                StoreAction.None
            }

            is PendingCommand.GetProperty -> StoreAction.None
        }
    }

    private fun handleStartFileLocked(
        snapshot: MpvEventSnapshot,
        ctx: PlaybackStateStore.PlaybackContext,
    ): StoreAction {
        if (!snapshot.hasEntryId || snapshot.entryId <= 0L) {
            uncorrelatedEventCount++
            return StoreAction.None
        }
        val entryId = snapshot.entryId
        val current = activeEntry

        // Duplicate START_FILE for the already-confirmed active entry is a no-op.
        if (current != null &&
            current.overflowEpoch == overflowEpoch &&
            current.entryId == entryId &&
            current.generation == ctx.activeGeneration
        ) {
            return StoreAction.None
        }

        val mapped = pendingByEntryId.remove(entryId)
        if (mapped != null) {
            if (mapped.overflowEpoch != overflowEpoch ||
                mapped.generation < latestLoadGeneration ||
                mapped.generation != ctx.activeGeneration
            ) {
                // Skipped, pre-overflow, or superseded intermediate entry.
                if (mapped.overflowEpoch != overflowEpoch) {
                    uncorrelatedEventCount++
                }
                return StoreAction.None
            }
            promoteConfirmedEntryLocked(mapped, entryId, ctx)
            return StoreAction.None
        }

        // START_FILE arrived before COMMAND_REPLY (or command reply lacked playlist_entry_id).
        if (entryId == lastConfirmedEntryId) {
            // Do not re-attribute a previously confirmed entry ID to a newer generation.
            uncorrelatedEventCount++
            return StoreAction.None
        }
        putBounded(unmatchedStarts, entryId, UnmatchedStart(entryId), maxUnmatchedEntries)
        return StoreAction.None
    }

    private fun handleEndFileLocked(
        snapshot: MpvEventSnapshot,
        ctx: PlaybackStateStore.PlaybackContext,
    ): StoreAction {
        if (!snapshot.hasEntryId || snapshot.entryId <= 0L) {
            uncorrelatedEventCount++
            return StoreAction.None
        }
        val entryId = snapshot.entryId
        val current = activeEntry
        if (current != null && current.entryId == entryId) {
            if (health !== InterpreterHealth.Active || current.overflowEpoch != overflowEpoch) {
                // Do not accept END_FILE for a pre-overflow or unconfirmed entry while degraded.
                uncorrelatedEventCount++
                return StoreAction.None
            }
            return interpretEndFileLocked(
                targetGeneration = current.generation,
                targetEpoch = current.overflowEpoch,
                targetTrack = current.track,
                entryId = entryId,
                reason = snapshot.endReason,
                endErrorCode = snapshot.endErrorCode,
                ctx = ctx,
            )
        }

        val mapped = pendingByEntryId.remove(entryId)
        if (mapped != null) {
            if (mapped.overflowEpoch != overflowEpoch ||
                mapped.generation != ctx.activeGeneration ||
                (health === InterpreterHealth.DegradedOverflow && mapped.generation <= overflowGeneration)
            ) {
                if (mapped.overflowEpoch != overflowEpoch ||
                    (health === InterpreterHealth.DegradedOverflow && mapped.generation <= overflowGeneration)
                ) {
                    uncorrelatedEventCount++
                }
                return StoreAction.None
            }
            return interpretEndFileLocked(
                targetGeneration = mapped.generation,
                targetEpoch = mapped.overflowEpoch,
                targetTrack = mapped.track,
                entryId = entryId,
                reason = snapshot.endReason,
                endErrorCode = snapshot.endErrorCode,
                ctx = ctx,
            )
        }

        // Stale END_FILE from an older replaced entry or END_FILE arriving before COMMAND_REPLY.
        if (entryId == lastConfirmedEntryId) {
            return StoreAction.None
        }
        putBounded(
            unmatchedEnds,
            entryId,
            UnmatchedEnd(
                entryId = entryId,
                reason = snapshot.endReason,
                endErrorCode = snapshot.endErrorCode,
            ),
            maxUnmatchedEntries,
        )
        return StoreAction.None
    }

    private fun interpretEndFileLocked(
        targetGeneration: Long,
        targetEpoch: Long,
        targetTrack: TrackRef,
        entryId: Long,
        reason: Int,
        endErrorCode: Int,
        ctx: PlaybackStateStore.PlaybackContext,
    ): StoreAction {
        if (targetEpoch != overflowEpoch) {
            uncorrelatedEventCount++
            return StoreAction.None
        }
        if (health === InterpreterHealth.DegradedOverflow && targetGeneration <= overflowGeneration) {
            uncorrelatedEventCount++
            return StoreAction.None
        }
        if (targetGeneration != ctx.activeGeneration) {
            return StoreAction.None
        }
        unmatchedStarts.remove(entryId)
        pendingByEntryId.remove(entryId)

        val current = activeEntry
        val isMatchingActive = current != null &&
            current.overflowEpoch == overflowEpoch &&
            current.generation == targetGeneration &&
            current.entryId != null &&
            current.entryId == entryId
        return when (reason) {
            MpvNativeBridge.MPV_END_FILE_REASON_ERROR -> {
                val error = backendError(
                    code = endErrorCode.takeIf { it < 0 },
                    operation = "mpv_end_file",
                    prefix = "Media playback/loading failed",
                )
                StoreAction.Transition(
                    generation = targetGeneration,
                    overflowEpoch = targetEpoch,
                    nextState = PlaybackState.Failed(targetTrack, error),
                    onAppliedPhase = EntryPhase.Failed,
                )
            }

            MpvNativeBridge.MPV_END_FILE_REASON_EOF -> {
                if (isMatchingActive && current!!.eofObserved) {
                    return StoreAction.None
                }
                if (isMatchingActive) {
                    current!!.eofObserved = true
                }
                if (ctx.playbackState is PlaybackState.Playing) {
                    StoreAction.Transition(
                        generation = targetGeneration,
                        overflowEpoch = targetEpoch,
                        nextState = PlaybackState.Ended(targetTrack),
                        onAppliedPhase = EntryPhase.Ended,
                    )
                } else {
                    StoreAction.None
                }
            }

            MpvNativeBridge.MPV_END_FILE_REASON_STOP -> {
                // Only an explicit Stop request transitions to Idle; replacement-induced stops do not.
                if (isMatchingActive && current!!.stopRequested) {
                    StoreAction.Transition(
                        generation = targetGeneration,
                        overflowEpoch = targetEpoch,
                        nextState = PlaybackState.Idle,
                        onAppliedPhase = EntryPhase.Stopped,
                        clearActiveOnApplied = true,
                    )
                } else {
                    StoreAction.None
                }
            }

            MpvNativeBridge.MPV_END_FILE_REASON_QUIT -> {
                if (isMatchingActive) {
                    StoreAction.Transition(
                        generation = targetGeneration,
                        overflowEpoch = targetEpoch,
                        nextState = PlaybackState.Idle,
                        onAppliedPhase = EntryPhase.Stopped,
                        clearActiveOnApplied = true,
                    )
                } else {
                    uncorrelatedEventCount++
                    StoreAction.None
                }
            }

            MpvNativeBridge.MPV_END_FILE_REASON_REDIRECT -> StoreAction.None

            else -> {
                uncorrelatedEventCount++
                StoreAction.None
            }
        }
    }

    private fun handleFileLoadedLocked(
        ctx: PlaybackStateStore.PlaybackContext,
    ): StoreAction {
        val current = attributableActiveEntryLocked(ctx) ?: return StoreAction.None
        if (current.phase !== EntryPhase.Starting || ctx.playbackState !is PlaybackState.Loading) {
            return StoreAction.None
        }
        val initialPos = current.lastPosition ?: PlaybackPosition.ZERO
        return StoreAction.Transition(
            generation = current.generation,
            overflowEpoch = current.overflowEpoch,
            nextState = PlaybackState.Ready(current.track, initialPos),
            onAppliedPhase = EntryPhase.Ready,
        )
    }

    private fun handlePlaybackRestartLocked(
        ctx: PlaybackStateStore.PlaybackContext,
    ): StoreAction {
        val current = attributableActiveEntryLocked(ctx) ?: return StoreAction.None
        // Do not infer Playing blindly from PLAYBACK_RESTART (also fires on seek / paused load).
        if (ctx.playbackState is PlaybackState.Ready &&
            current.phase === EntryPhase.Ready &&
            !current.eofObserved &&
            current.lastPause == false
        ) {
            return StoreAction.Transition(
                generation = current.generation,
                overflowEpoch = current.overflowEpoch,
                nextState = PlaybackState.Playing(current.track, current.lastPosition ?: ctx.playbackState.position),
                onAppliedPhase = EntryPhase.Playing,
            )
        }
        return StoreAction.None
    }

    private fun handlePropertyChangeLocked(
        snapshot: MpvEventSnapshot,
        ctx: PlaybackStateStore.PlaybackContext,
    ): StoreAction {
        if (snapshot.errorCode < 0) {
            return StoreAction.None
        }
        // Only cache the initial observeProperty("pause") value when NO load has ever been
        // registered or promoted yet. After any load begins, unkeyed pause observations during
        // quarantine must never be cached because they may belong to an older entry.
        if (health === InterpreterHealth.Active &&
            latestLoadGeneration == 0L &&
            lastConfirmedEntryId == null &&
            activeEntry == null &&
            ctx.playbackState === PlaybackState.Idle &&
            snapshot.propertyName == "pause" &&
            snapshot.propertyFormat == MpvNativeBridge.MPV_FORMAT_FLAG
        ) {
            initialPauseBeforeAnyLoad = snapshot.flagValue
            return StoreAction.None
        }
        val current = attributableActiveEntryLocked(ctx) ?: return StoreAction.None
        return interpretPropertyValueLocked(current, snapshot, ctx, fromCorrelatedQuery = false)
    }

    private fun handleGetPropertyReplyLocked(
        snapshot: MpvEventSnapshot,
        ctx: PlaybackStateStore.PlaybackContext,
    ): StoreAction {
        val pending = pendingCommands.remove(snapshot.replyUserdata)
        // Verified on libmpv 2.6.0: GET_PROPERTY_REPLY errors echo requested propertyFormat
        // with null data, so errorCode MUST be checked before trusting propertyFormat or values.
        if (snapshot.errorCode < 0) {
            val resolvedName = snapshot.propertyName ?: (pending as? PendingCommand.GetProperty)?.propertyName
            lastPropertyReplyError = PropertyReplyError(
                requestId = snapshot.replyUserdata,
                propertyName = resolvedName,
                errorCode = snapshot.errorCode,
            )
            if (pending is PendingCommand.GetProperty && pending.purpose === GetPropertyPurpose.EofDisambiguation) {
                clearPendingEofQueryGuardLocked(pending.generation, pending.entryId, pending.requestId)
                recordEofQueryFailureLocked(
                    requestId = pending.requestId,
                    generation = pending.generation,
                    entryId = pending.entryId,
                    message = "eof-reached query reply failed: ${errorStringProvider(snapshot.errorCode)}",
                    error = backendError(
                        code = snapshot.errorCode,
                        operation = "mpv_get_property_async:eof-reached",
                        prefix = "eof-reached query failed",
                    ),
                )
            }
            return StoreAction.None
        }
        if (pending !is PendingCommand.GetProperty) {
            uncorrelatedEventCount++
            return StoreAction.None
        }
        if (pending.overflowEpoch != overflowEpoch) {
            uncorrelatedEventCount++
            return StoreAction.None
        }
        if (pending.purpose === GetPropertyPurpose.EofDisambiguation) {
            return handleEofDisambiguationReplyLocked(pending, snapshot, ctx)
        }
        if (pending.generation != ctx.activeGeneration) {
            return StoreAction.None
        }
        if (snapshot.propertyName != pending.propertyName) {
            uncorrelatedEventCount++
            return StoreAction.None
        }
        val current = attributableActiveEntryLocked(ctx) ?: return StoreAction.None
        return interpretPropertyValueLocked(current, snapshot, ctx, fromCorrelatedQuery = true)
    }

    private fun handleEofDisambiguationReplyLocked(
        pending: PendingCommand.GetProperty,
        snapshot: MpvEventSnapshot,
        ctx: PlaybackStateStore.PlaybackContext,
    ): StoreAction {
        clearPendingEofQueryGuardLocked(pending.generation, pending.entryId, pending.requestId)
        if (pending.generation != ctx.activeGeneration) {
            return StoreAction.None
        }
        if (snapshot.propertyName != EOF_REACHED_PROPERTY) {
            uncorrelatedEventCount++
            recordEofQueryFailureLocked(
                requestId = pending.requestId,
                generation = pending.generation,
                entryId = pending.entryId,
                message = "eof-reached query reply had mismatched property name '${snapshot.propertyName}'",
            )
            return StoreAction.None
        }
        val current = attributableActiveEntryLocked(ctx) ?: return StoreAction.None
        if (pending.entryId == null || current.entryId != pending.entryId) {
            uncorrelatedEventCount++
            return StoreAction.None
        }
        if (snapshot.propertyFormat != MpvNativeBridge.MPV_FORMAT_FLAG) {
            recordEofQueryFailureLocked(
                requestId = pending.requestId,
                generation = pending.generation,
                entryId = pending.entryId,
                message = "eof-reached query reply had unexpected format ${snapshot.propertyFormat}",
            )
            return StoreAction.None
        }
        if (snapshot.flagValue) {
            if (current.eofObserved || ctx.playbackState is PlaybackState.Ended) {
                return StoreAction.None
            }
            current.eofObserved = true
            return if (ctx.playbackState is PlaybackState.Playing) {
                StoreAction.Transition(
                    generation = current.generation,
                    overflowEpoch = current.overflowEpoch,
                    nextState = PlaybackState.Ended(current.track),
                    onAppliedPhase = EntryPhase.Ended,
                )
            } else {
                StoreAction.None
            }
        } else {
            if (ctx.playbackState !is PlaybackState.Ended) {
                current.eofObserved = false
            }
            val playback = ctx.playbackState
            return if (playback is PlaybackState.Playing &&
                !current.eofObserved &&
                !current.stopRequested &&
                current.lastPause == true
            ) {
                StoreAction.Transition(
                    generation = current.generation,
                    overflowEpoch = current.overflowEpoch,
                    nextState = PlaybackState.Paused(current.track, playback.position),
                    onAppliedPhase = EntryPhase.Paused,
                )
            } else {
                StoreAction.None
            }
        }
    }

    private fun interpretPropertyValueLocked(
        current: ActiveEntry,
        snapshot: MpvEventSnapshot,
        ctx: PlaybackStateStore.PlaybackContext,
        fromCorrelatedQuery: Boolean,
    ): StoreAction {
        return when (snapshot.propertyName) {
        "pause" -> {
            if (snapshot.propertyFormat != MpvNativeBridge.MPV_FORMAT_FLAG) {
                return StoreAction.None
            }
            val paused = snapshot.flagValue
            current.lastPause = paused
            when (val playback = ctx.playbackState) {
                is PlaybackState.Playing -> {
                    if (paused && !current.eofObserved) {
                        if (current.pendingEofQueryRequestId != null) {
                            StoreAction.None
                        } else {
                            val entryId = current.entryId
                            if (entryId == null || requestIdProvider == null || propertyQuerySubmitter == null) {
                                recordEofQueryFailureLocked(
                                    requestId = null,
                                    generation = current.generation,
                                    entryId = entryId,
                                    message = "Cannot disambiguate pause=true from keep-open EOF: property query submitter not configured",
                                )
                                StoreAction.None
                            } else {
                                // Reserve guard under lock; allocate requestId and submit strictly outside lock.
                                current.pendingEofQueryRequestId = EOF_QUERY_RESERVING
                                StoreAction.RequestEofDisambiguationQuery(
                                    generation = current.generation,
                                    entryId = entryId,
                                )
                            }
                        }
                    } else {
                        StoreAction.None
                    }
                }

                is PlaybackState.Paused -> {
                    if (!paused && !current.eofObserved) {
                        StoreAction.Transition(
                            generation = current.generation,
                            overflowEpoch = current.overflowEpoch,
                            nextState = PlaybackState.Playing(current.track, playback.position),
                            onAppliedPhase = EntryPhase.Playing,
                        )
                    } else {
                        StoreAction.None
                    }
                }

                is PlaybackState.Ready -> {
                    // M1 forbids Ready -> Paused; only transition Ready -> Playing on unpaused confirmation.
                    if (!paused && !current.eofObserved && current.phase === EntryPhase.Ready) {
                        StoreAction.Transition(
                            generation = current.generation,
                            overflowEpoch = current.overflowEpoch,
                            nextState = PlaybackState.Playing(current.track, playback.position),
                            onAppliedPhase = EntryPhase.Playing,
                        )
                    } else {
                        StoreAction.None
                    }
                }

                // Keep-open emits pause=true after EOF; never overwrite Ended with Paused.
                is PlaybackState.Ended,
                is PlaybackState.Loading,
                is PlaybackState.Failed,
                PlaybackState.Idle,
                -> StoreAction.None
            }
        }

        "eof-reached" -> {
            if (snapshot.propertyFormat != MpvNativeBridge.MPV_FORMAT_FLAG) {
                return StoreAction.None
            }
            if (snapshot.flagValue) {
                if (current.eofObserved || ctx.playbackState is PlaybackState.Ended) {
                    return StoreAction.None
                }
                current.eofObserved = true
                current.pendingEofQueryRequestId = null
                if (ctx.playbackState is PlaybackState.Playing) {
                    StoreAction.Transition(
                        generation = current.generation,
                        overflowEpoch = current.overflowEpoch,
                        nextState = PlaybackState.Ended(current.track),
                        onAppliedPhase = EntryPhase.Ended,
                    )
                } else {
                    // Do not fabricate Playing or violate M1 Ready/Paused -> Ended.
                    StoreAction.None
                }
            } else {
                if (ctx.playbackState !is PlaybackState.Ended) {
                    current.eofObserved = false
                }
                StoreAction.None
            }
        }

        "time-pos" -> {
            if (snapshot.propertyFormat != MpvNativeBridge.MPV_FORMAT_DOUBLE) {
                return StoreAction.None
            }
            // Quarantine unkeyed time-pos before FILE_LOADED, and on replacements until a
            // correlated GET_PROPERTY_REPLY confirms the new entry's position.
            if (!fromCorrelatedQuery) {
                if (current.phase === EntryPhase.AwaitingStartFile || current.phase === EntryPhase.Starting) {
                    return StoreAction.None
                }
                if (current.isReplacement && !current.positionSynced) {
                    return StoreAction.None
                }
            }
            val millis = toNonNegativeMillisOrNull(snapshot.doubleValue) ?: return StoreAction.None
            val position = PlaybackPosition(millis)
            if (fromCorrelatedQuery) {
                current.positionSynced = true
            }
            when (ctx.playbackState) {
                is PlaybackState.Ready,
                is PlaybackState.Playing,
                is PlaybackState.Paused,
                -> {
                    current.lastPosition = position
                    StoreAction.UpdatePosition(current.generation, current.overflowEpoch, position)
                }

                PlaybackState.Idle,
                is PlaybackState.Loading,
                is PlaybackState.Ended,
                is PlaybackState.Failed,
                -> StoreAction.None
            }
        }

        "duration" -> {
            if (snapshot.propertyFormat != MpvNativeBridge.MPV_FORMAT_DOUBLE) {
                return StoreAction.None
            }
            // Quarantine unkeyed duration before FILE_LOADED, and on replacements until a
            // correlated GET_PROPERTY_REPLY confirms the new entry's duration.
            if (!fromCorrelatedQuery) {
                if (current.phase === EntryPhase.AwaitingStartFile || current.phase === EntryPhase.Starting) {
                    return StoreAction.None
                }
                if (current.isReplacement && !current.durationSynced) {
                    return StoreAction.None
                }
            }
            val millis = toNonNegativeMillisOrNull(snapshot.doubleValue) ?: return StoreAction.None
            val duration = MediaDuration(millis)
            if (fromCorrelatedQuery) {
                current.durationSynced = true
            }
            when (ctx.playbackState) {
                is PlaybackState.Loading,
                is PlaybackState.Ready,
                is PlaybackState.Playing,
                is PlaybackState.Paused,
                -> StoreAction.UpdateDuration(current.generation, current.overflowEpoch, duration)

                PlaybackState.Idle,
                is PlaybackState.Ended,
                is PlaybackState.Failed,
                -> StoreAction.None
            }
        }

        else -> StoreAction.None
        }
    }

    private fun handleQueueOverflowLocked(
        ctx: PlaybackStateStore.PlaybackContext,
    ): StoreAction {
        // Wait for any already-leased store mutation to finish outside lock before
        // committing the new overflow boundary (never holds lock across stateStore calls).
        if (inFlightStoreActions > 0) {
            overflowWaiters++
            try {
                lock.awaitUntil {
                    inFlightStoreActions == 0 ||
                        health === InterpreterHealth.ReaderFailed ||
                        health === InterpreterHealth.Stopped
                }
            } finally {
                overflowWaiters--
            }
            if (health === InterpreterHealth.ReaderFailed || health === InterpreterHealth.Stopped) {
                return StoreAction.None
            }
        }
        overflowCount++
        check(overflowEpoch < Long.MAX_VALUE) { "Overflow epoch overflow" }
        overflowEpoch++
        health = InterpreterHealth.DegradedOverflow
        overflowGeneration = maxOf(ctx.activeGeneration, latestLoadGeneration)

        var recordedEofInvalidation = false
        val iterator = pendingCommands.entries.iterator()
        while (iterator.hasNext()) {
            val cmd = iterator.next().value
            if (cmd.overflowEpoch < overflowEpoch) {
                if (cmd is PendingCommand.GetProperty && cmd.purpose === GetPropertyPurpose.EofDisambiguation) {
                    recordedEofInvalidation = true
                    recordEofQueryFailureLocked(
                        requestId = cmd.requestId,
                        generation = cmd.generation,
                        entryId = cmd.entryId,
                        message = "eof-reached query invalidated by MPV_EVENT_QUEUE_OVERFLOW",
                    )
                }
                iterator.remove()
            }
        }

        val current = activeEntry
        if (current != null) {
            val hadPendingEof = current.pendingEofQueryRequestId != null
            current.pendingEofQueryRequestId = null
            current.stopRequested = false
            if (hadPendingEof && !recordedEofInvalidation) {
                recordEofQueryFailureLocked(
                    requestId = null,
                    generation = current.generation,
                    entryId = current.entryId,
                    message = "eof-reached query reservation invalidated by MPV_EVENT_QUEUE_OVERFLOW",
                )
            }
        }

        initialPauseBeforeAnyLoad = null
        pendingByEntryId.clear()
        unmatchedStarts.clear()
        unmatchedEnds.clear()
        return StoreAction.None
    }

    private fun promoteConfirmedEntryLocked(
        load: PendingCommand.Load,
        entryId: Long,
        ctx: PlaybackStateStore.PlaybackContext,
    ) {
        if (load.generation != ctx.activeGeneration) {
            return
        }
        if (load.overflowEpoch != overflowEpoch) {
            uncorrelatedEventCount++
            return
        }
        // A confirmed START_FILE for a post-overflow load with strictly newer generation
        // establishes a clean attribution boundary without reconstructing dropped history.
        if (health === InterpreterHealth.DegradedOverflow) {
            if (load.generation <= overflowGeneration) {
                uncorrelatedEventCount++
                return
            }
            health = InterpreterHealth.Active
        }
        val isReplacement = lastConfirmedEntryId != null
        val seedPause = if (!isReplacement) initialPauseBeforeAnyLoad else null
        initialPauseBeforeAnyLoad = null
        lastConfirmedEntryId = entryId
        activeEntry = ActiveEntry(
            generation = load.generation,
            overflowEpoch = load.overflowEpoch,
            track = load.track,
            autoPlay = load.autoPlay,
            phase = EntryPhase.Starting,
            entryId = entryId,
            lastPause = seedPause,
            isReplacement = isReplacement,
        )
    }

    private fun attributableActiveEntryLocked(
        ctx: PlaybackStateStore.PlaybackContext,
    ): ActiveEntry? {
        if (health !== InterpreterHealth.Active) {
            return null
        }
        val current = activeEntry ?: return null
        if (current.entryId == null ||
            current.overflowEpoch != overflowEpoch ||
            current.generation != ctx.activeGeneration
        ) {
            return null
        }
        return current
    }

    private fun canAcquireStoreActionLeaseLocked(
        actionEpoch: Long,
        actionGeneration: Long,
    ): Boolean {
        if (overflowWaiters > 0) {
            return false
        }
        if (health === InterpreterHealth.ReaderFailed || health === InterpreterHealth.Stopped) {
            return false
        }
        if (actionEpoch != overflowEpoch) {
            return false
        }
        if (health === InterpreterHealth.DegradedOverflow && actionGeneration <= overflowGeneration) {
            return false
        }
        return true
    }

    private fun acquireStoreActionLease(
        actionEpoch: Long,
        actionGeneration: Long,
    ): Boolean = lock.withLock {
        if (!canAcquireStoreActionLeaseLocked(actionEpoch, actionGeneration)) {
            uncorrelatedEventCount++
            false
        } else {
            check(inFlightStoreActions < Int.MAX_VALUE) { "In-flight store action counter overflow" }
            inFlightStoreActions++
            true
        }
    }

    private fun releaseStoreActionLease(
        onAppliedUpdate: (() -> Unit)? = null,
    ) {
        lock.withLock {
            try {
                onAppliedUpdate?.invoke()
            } finally {
                check(inFlightStoreActions > 0) { "In-flight store action counter underflow" }
                inFlightStoreActions--
                if (inFlightStoreActions == 0) {
                    lock.signalAll()
                }
            }
        }
    }

    private fun executeStoreAction(action: StoreAction) {
        when (action) {
            StoreAction.None -> Unit

            is StoreAction.RequestEofDisambiguationQuery -> {
                submitEofDisambiguationQuery(action.generation, action.entryId)
            }

            is StoreAction.Transition -> {
                if (!acquireStoreActionLease(action.overflowEpoch, action.generation)) {
                    return
                }
                var applied = false
                try {
                    applied = stateStore.transitionTo(action.generation, action.nextState) is StateUpdateResult.Applied
                } finally {
                    releaseStoreActionLease {
                        if (applied) {
                            val current = activeEntry
                            if (current != null &&
                                current.generation == action.generation &&
                                current.overflowEpoch == action.overflowEpoch &&
                                current.overflowEpoch == overflowEpoch
                            ) {
                                if (action.clearActiveOnApplied) {
                                    activeEntry = null
                                } else if (action.onAppliedPhase != null) {
                                    current.phase = action.onAppliedPhase
                                }
                            }
                        }
                    }
                }
            }

            is StoreAction.UpdatePosition -> {
                if (!acquireStoreActionLease(action.overflowEpoch, action.generation)) {
                    return
                }
                try {
                    stateStore.updatePosition(action.generation, action.position)
                } finally {
                    releaseStoreActionLease()
                }
            }

            is StoreAction.UpdateDuration -> {
                if (!acquireStoreActionLease(action.overflowEpoch, action.generation)) {
                    return
                }
                var applied = false
                try {
                    applied = stateStore.updateDuration(action.generation, action.duration) is StateUpdateResult.Applied
                } finally {
                    releaseStoreActionLease {
                        if (applied &&
                            health !== InterpreterHealth.ReaderFailed &&
                            health !== InterpreterHealth.Stopped
                        ) {
                            val current = activeEntry
                            if (current != null &&
                                current.generation == action.generation &&
                                current.overflowEpoch == action.overflowEpoch &&
                                current.overflowEpoch == overflowEpoch
                            ) {
                                current.track = current.track.copy(duration = action.duration)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun submitEofDisambiguationQuery(generation: Long, entryId: Long) {
        val allocateId = requestIdProvider
        val submit = propertyQuerySubmitter
        if (allocateId == null || submit == null) {
            lock.withLock {
                clearPendingEofQueryGuardLocked(generation, entryId, EOF_QUERY_RESERVING)
                recordEofQueryFailureLocked(
                    requestId = null,
                    generation = generation,
                    entryId = entryId,
                    message = "Cannot disambiguate pause=true from keep-open EOF: property query submitter not configured",
                )
            }
            return
        }

        val requestId = try {
            allocateId()
        } catch (t: Throwable) {
            lock.withLock {
                clearPendingEofQueryGuardLocked(generation, entryId, EOF_QUERY_RESERVING)
                recordEofQueryFailureLocked(
                    requestId = null,
                    generation = generation,
                    entryId = entryId,
                    message = "Failed to allocate requestId for eof-reached query: ${t.message ?: t::class.simpleName}",
                )
            }
            throw t
        }
        if (requestId <= 0L) {
            lock.withLock {
                clearPendingEofQueryGuardLocked(generation, entryId, EOF_QUERY_RESERVING)
                recordEofQueryFailureLocked(
                    requestId = requestId,
                    generation = generation,
                    entryId = entryId,
                    message = "Invalid non-positive requestId $requestId for eof-reached query",
                )
            }
            return
        }

        val ctx = stateStore.currentContext()
        val registered = lock.withLock {
            val current = activeEntry
            val stillValid = health === InterpreterHealth.Active &&
                ctx.lifecycleState === EngineLifecycleState.Ready &&
                ctx.activeGeneration == generation &&
                ctx.playbackState is PlaybackState.Playing &&
                current != null &&
                current.generation == generation &&
                current.entryId == entryId &&
                current.pendingEofQueryRequestId == EOF_QUERY_RESERVING &&
                !current.eofObserved &&
                !current.stopRequested
            if (!stillValid) {
                clearPendingEofQueryGuardLocked(generation, entryId, EOF_QUERY_RESERVING)
                false
            } else {
                current!!.pendingEofQueryRequestId = requestId
                putBounded(
                    pendingCommands,
                    requestId,
                    PendingCommand.GetProperty(
                        requestId = requestId,
                        generation = generation,
                        overflowEpoch = overflowEpoch,
                        propertyName = EOF_REACHED_PROPERTY,
                        entryId = entryId,
                        purpose = GetPropertyPurpose.EofDisambiguation,
                    ),
                    maxPendingEntries,
                    ::onPendingCommandEvictedLocked,
                )
                true
            }
        }
        if (!registered) {
            return
        }

        val result = try {
            submit(requestId, EOF_REACHED_PROPERTY, MpvNativeBridge.MPV_FORMAT_FLAG)
        } catch (t: Throwable) {
            lock.withLock {
                val existing = pendingCommands[requestId]
                if (existing is PendingCommand.GetProperty &&
                    existing.generation == generation &&
                    existing.entryId == entryId &&
                    existing.purpose === GetPropertyPurpose.EofDisambiguation
                ) {
                    pendingCommands.remove(requestId)
                }
                clearPendingEofQueryGuardLocked(generation, entryId, requestId)
                recordEofQueryFailureLocked(
                    requestId = requestId,
                    generation = generation,
                    entryId = entryId,
                    message = "eof-reached query submission threw: ${t.message ?: t::class.simpleName}",
                )
            }
            throw t
        }
        if (result is EngineResult.Failure) {
            lock.withLock {
                val existing = pendingCommands[requestId]
                if (existing is PendingCommand.GetProperty &&
                    existing.generation == generation &&
                    existing.entryId == entryId &&
                    existing.purpose === GetPropertyPurpose.EofDisambiguation
                ) {
                    pendingCommands.remove(requestId)
                }
                clearPendingEofQueryGuardLocked(generation, entryId, requestId)
                recordEofQueryFailureLocked(
                    requestId = requestId,
                    generation = generation,
                    entryId = entryId,
                    message = "eof-reached query submission failed: ${result.error.message}",
                    error = result.error,
                )
            }
        }
    }

    private fun onPendingCommandEvictedLocked(evicted: PendingCommand) {
        when (evicted) {
            is PendingCommand.Load -> {
                if (evicted.entryId != null) {
                    pendingByEntryId.remove(evicted.entryId)
                }
            }

            is PendingCommand.GetProperty -> {
                if (evicted.purpose === GetPropertyPurpose.EofDisambiguation) {
                    clearPendingEofQueryGuardLocked(evicted.generation, evicted.entryId, evicted.requestId)
                }
            }

            is PendingCommand.Stop -> Unit
        }
    }

    private fun clearPendingEofQueryGuardLocked(generation: Long, entryId: Long?, expectedRequestId: Long) {
        val current = activeEntry ?: return
        if (current.generation == generation &&
            current.entryId == entryId &&
            current.pendingEofQueryRequestId == expectedRequestId
        ) {
            current.pendingEofQueryRequestId = null
        }
    }

    private fun recordEofQueryFailureLocked(
        requestId: Long?,
        generation: Long,
        entryId: Long?,
        message: String,
        error: EngineError? = null,
    ) {
        eofQueryFailureCount++
        lastEofQueryFailure = EofQueryFailure(
            requestId = requestId,
            generation = generation,
            entryId = entryId,
            message = message,
            error = error,
        )
    }

    private fun clearCorrelationTablesLocked() {
        activeEntry = null
        initialPauseBeforeAnyLoad = null
        pendingCommands.clear()
        pendingByEntryId.clear()
        unmatchedStarts.clear()
        unmatchedEnds.clear()
    }

    private fun <K, V> putBounded(
        map: LinkedHashMap<K, V>,
        key: K,
        value: V,
        limit: Int,
        onEvict: ((V) -> Unit)? = null,
    ) {
        if (!map.containsKey(key) && map.size >= limit) {
            val iterator = map.entries.iterator()
            if (iterator.hasNext()) {
                val evicted = iterator.next().value
                iterator.remove()
                evictedRecordCount++
                onEvict?.invoke(evicted)
            }
        }
        map[key] = value
    }

    private fun backendError(
        code: Int?,
        operation: String,
        prefix: String,
    ): EngineError.Backend {
        val detail = if (code != null) errorStringProvider(code) else "unknown backend error"
        return EngineError.Backend(
            code = code,
            operation = operation,
            message = "$prefix: $detail",
        )
    }

    private fun toNonNegativeMillisOrNull(seconds: Double): Long? {
        if (!seconds.isFinite() || seconds < 0.0) {
            return null
        }
        // Long.MAX_VALUE.toDouble() rounds up to 2^63, which overflows Long on conversion.
        if (seconds > MAX_SAFE_SECONDS) {
            return null
        }
        val scaled = seconds * 1_000.0
        if (!scaled.isFinite() || scaled < 0.0 || scaled >= MAX_SAFE_MILLIS_DOUBLE) {
            return null
        }
        val millis = scaled.roundToLong()
        return millis.takeIf { it >= 0L }
    }

    internal companion object {
        const val DEFAULT_MAX_PENDING_ENTRIES = 64
        const val DEFAULT_MAX_UNMATCHED_ENTRIES = 16
        private const val EOF_REACHED_PROPERTY = "eof-reached"
        private const val EOF_QUERY_RESERVING = -1L
        private const val MAX_SAFE_MILLIS_DOUBLE = 9_223_372_036_854_774_784.0
        private const val MAX_SAFE_SECONDS = MAX_SAFE_MILLIS_DOUBLE / 1_000.0
    }
}
