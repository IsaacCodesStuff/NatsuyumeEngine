package com.natsuyume.engine.internal

import com.natsuyume.engine.error.EngineError
import com.natsuyume.engine.error.EngineResult
import com.natsuyume.engine.model.EngineConfig

internal actual fun createDefaultEngineResources(config: EngineConfig): List<EngineResource> =
    listOf(LibmpvBackendResource(config = config, session = JvmMpvBootstrapSession()))

/**
 * JVM-only native library loader and JNI declarations for `libnatsuyume_jni`.
 *
 * Raw native pointers exist solely inside [JvmMpvBootstrapSession] and never escape
 * into `commonMain` or public APIs. Native methods are bound via `RegisterNatives`
 * inside `JNI_OnLoad`.
 */
internal object MpvNativeBridge {
    const val LIBRARY_NAME = "natsuyume_jni"

    const val CREATE_OK = 0
    const val CREATE_ERROR_LOCALE = -1
    const val CREATE_ERROR_MPV_NULL = -2

    const val MPV_FORMAT_NONE = 0
    const val MPV_FORMAT_STRING = 1
    const val MPV_FORMAT_FLAG = 3
    const val MPV_FORMAT_INT64 = 4
    const val MPV_FORMAT_DOUBLE = 5
    const val MPV_FORMAT_NODE_MAP = 8

    const val MPV_EVENT_NONE = 0
    const val MPV_EVENT_SHUTDOWN = 1
    const val MPV_EVENT_LOG_MESSAGE = 2
    const val MPV_EVENT_GET_PROPERTY_REPLY = 3
    const val MPV_EVENT_SET_PROPERTY_REPLY = 4
    const val MPV_EVENT_COMMAND_REPLY = 5
    const val MPV_EVENT_START_FILE = 6
    const val MPV_EVENT_END_FILE = 7
    const val MPV_EVENT_FILE_LOADED = 8
    const val MPV_EVENT_SEEK = 20
    const val MPV_EVENT_PLAYBACK_RESTART = 21
    const val MPV_EVENT_PROPERTY_CHANGE = 22
    const val MPV_EVENT_QUEUE_OVERFLOW = 24

    const val MPV_END_FILE_REASON_EOF = 0
    const val MPV_END_FILE_REASON_STOP = 2
    const val MPV_END_FILE_REASON_QUIT = 3
    const val MPV_END_FILE_REASON_ERROR = 4
    const val MPV_END_FILE_REASON_REDIRECT = 5

    /**
     * Maximum finite timeout accepted by [nativeWaitEvent]. Bounds the duration of an entered
     * `mpv_wait_event()` call (rejecting infinite `< 0.0` waits). `libmpv`'s sticky `mpv_wakeup()`
     * also preserves a pre-entry wakeup; destruction still depends on outstanding lease holders
     * being scheduled and completing their operations.
     */
    const val MAX_WAIT_TIMEOUT_SECONDS = 5.0

    internal fun isSupportedObserveFormat(format: Int): Boolean =
        format == MPV_FORMAT_NONE ||
            format == MPV_FORMAT_FLAG ||
            format == MPV_FORMAT_INT64 ||
            format == MPV_FORMAT_DOUBLE

    internal fun isSupportedGetPropertyFormat(format: Int): Boolean =
        format == MPV_FORMAT_FLAG ||
            format == MPV_FORMAT_INT64 ||
            format == MPV_FORMAT_DOUBLE

    private val loadLock = Any()

    @Volatile
    private var loaded: Boolean = false

    fun ensureLoaded(): EngineResult<Unit> {
        if (loaded) {
            return EngineResult.Success(Unit)
        }
        return synchronized(loadLock) {
            if (loaded) {
                EngineResult.Success(Unit)
            } else {
                try {
                    System.loadLibrary(LIBRARY_NAME)
                    loaded = true
                    EngineResult.Success(Unit)
                } catch (e: UnsatisfiedLinkError) {
                    EngineResult.Failure(
                        EngineError.Platform(
                            platform = "JVM",
                            message = "Failed to load native library '$LIBRARY_NAME': ${e.message ?: "unsatisfied link"}",
                            cause = e,
                        ),
                    )
                } catch (e: SecurityException) {
                    EngineResult.Failure(
                        EngineError.Platform(
                            platform = "JVM",
                            message = "Security policy denied loading native library '$LIBRARY_NAME': ${e.message ?: "security error"}",
                            cause = e,
                        ),
                    )
                }
            }
        }
    }

    @JvmStatic
    internal external fun nativeClientApiVersion(): Long

    @JvmStatic
    internal external fun nativeGetLcNumeric(): String?

    @JvmStatic
    internal external fun nativeCreate(outStatus: IntArray): Long

    @JvmStatic
    internal external fun nativeSetOptionString(handle: Long, name: String, value: String): Int

    @JvmStatic
    internal external fun nativeInitialize(handle: Long): Int

    @JvmStatic
    internal external fun nativeTerminateDestroy(handle: Long)

    @JvmStatic
    internal external fun nativeErrorString(code: Int): String

    @JvmStatic
    internal external fun nativeLoadFileAsync(
        handle: Long,
        requestId: Long,
        utf8Path: ByteArray,
        flag: String,
    ): Int

    @JvmStatic
    internal external fun nativeCommandAsync(
        handle: Long,
        requestId: Long,
        args: Array<String>,
    ): Int

    @JvmStatic
    internal external fun nativeSetPropertyFlagAsync(
        handle: Long,
        requestId: Long,
        name: String,
        value: Boolean,
    ): Int

    @JvmStatic
    internal external fun nativeAbortAsyncCommand(handle: Long, requestId: Long)

    @JvmStatic
    internal external fun nativeGetPropertyAsync(
        handle: Long,
        requestId: Long,
        name: String,
        format: Int,
    ): Int

    @JvmStatic
    internal external fun nativeObserveProperty(
        handle: Long,
        replyUserdata: Long,
        name: String,
        format: Int,
    ): Int

    @JvmStatic
    internal external fun nativeWaitEvent(
        handle: Long,
        timeoutSeconds: Double,
        outEvent: MpvRawEvent,
    ): Int

    @JvmStatic
    internal external fun nativeWakeup(handle: Long)
}

/**
 * Caller-owned, reusable snapshot of one `mpv_event` copied out of libmpv's borrowed memory
 * before [MpvNativeBridge.nativeWaitEvent] returns.
 *
 * Threading contract: [MpvNativeBridge.nativeWaitEvent] calls [reset] and mutates this
 * instance in place. Do not read or write it concurrently while `nativeWaitEvent` is running.
 * No native pointers or borrowed `mpv_node` memory escape JNI.
 */
internal class MpvRawEvent {
    var eventId: Int = MpvNativeBridge.MPV_EVENT_NONE
    var errorCode: Int = 0
    var replyUserdata: Long = 0L

    var hasEntryId: Boolean = false
    var entryId: Long = 0L
    var endReason: Int = 0
    /**
     * Error code copied from `mpv_event_end_file.error` for `MPV_EVENT_END_FILE` events.
     * Distinct from [errorCode], which carries `mpv_event.error` for async replies.
     */
    var endErrorCode: Int = 0

    var propertyFormat: Int = MpvNativeBridge.MPV_FORMAT_NONE
    var propertyName: String? = null
    var flagValue: Boolean = false
    var int64Value: Long = 0L
    var doubleValue: Double = 0.0

    var commandResultFormat: Int = MpvNativeBridge.MPV_FORMAT_NONE
    var commandResultSummary: String? = null
    var commandResultTruncated: Boolean = false
    var hasLoadfileEntryId: Boolean = false
    var loadfileEntryId: Long = 0L

    fun reset() {
        eventId = MpvNativeBridge.MPV_EVENT_NONE
        errorCode = 0
        replyUserdata = 0L
        hasEntryId = false
        entryId = 0L
        endReason = 0
        endErrorCode = 0
        propertyFormat = MpvNativeBridge.MPV_FORMAT_NONE
        propertyName = null
        flagValue = false
        int64Value = 0L
        doubleValue = 0.0
        commandResultFormat = MpvNativeBridge.MPV_FORMAT_NONE
        commandResultSummary = null
        commandResultTruncated = false
        hasLoadfileEntryId = false
        loadfileEntryId = 0L
    }
}

/**
 * Holds at most one native `mpv_handle*` as a private [Long] for a single
 * [LibmpvBackendResource] instance, guarded by [MpvHandleGate] so native calls
 * can never overlap with `mpv_terminate_destroy()`.
 */
internal class JvmMpvBootstrapSession : MpvBootstrapSession, MpvEventSource {
    private val handleGate = MpvHandleGate(
        ops = object : MpvHandleOps {
            override fun wakeup(handle: Long) {
                MpvNativeBridge.nativeWakeup(handle)
            }

            override fun terminateDestroy(handle: Long) {
                MpvNativeBridge.nativeTerminateDestroy(handle)
            }
        },
    )

    override fun load(): EngineResult<Unit> = MpvNativeBridge.ensureLoaded()

    override fun create(): EngineResult<Unit> {
        val begin = handleGate.beginCreate()
        if (begin is EngineResult.Failure) {
            return begin
        }

        val status = IntArray(1)
        val created = try {
            MpvNativeBridge.nativeCreate(status)
        } catch (t: Throwable) {
            handleGate.abortCreate()
            throw t
        }
        if (created != 0L) {
            val activated = handleGate.finishCreate(created)
            if (!activated) {
                return EngineResult.Failure(
                    EngineError.InvalidState(
                        currentState = "Closing",
                        operation = "create",
                        message = "libmpv handle creation completed after destruction began",
                    ),
                )
            }
            return EngineResult.Success(Unit)
        }

        handleGate.abortCreate()
        return when (status[0]) {
            MpvNativeBridge.CREATE_ERROR_LOCALE -> {
                val currentLocale = MpvNativeBridge.nativeGetLcNumeric()
                EngineResult.Failure(
                    EngineError.Initialization(
                        message = "Incompatible native LC_NUMERIC locale '${currentLocale ?: "null"}'. " +
                            "libmpv requires LC_NUMERIC=C (or POSIX), and JNI does not mutate the " +
                            "process-wide locale. Launch the host process with LC_NUMERIC=C.",
                    ),
                )
            }

            MpvNativeBridge.CREATE_ERROR_MPV_NULL -> EngineResult.Failure(
                EngineError.Initialization(
                    message = "mpv_create() returned null while native LC_NUMERIC was compatible " +
                        "(out of memory or internal libmpv initialization error)",
                ),
            )

            else -> EngineResult.Failure(
                EngineError.Initialization(
                    message = "Unexpected native handle creation failure (status=${status[0]})",
                ),
            )
        }
    }

    override fun setOption(name: String, value: String): EngineResult<Unit> {
        val leased = handleGate.withActiveHandle("mpv_set_option_string:$name") { activeHandle ->
            MpvNativeBridge.nativeSetOptionString(activeHandle, name, value)
        }
        val rc = when (leased) {
            is EngineResult.Failure -> return leased
            is EngineResult.Success -> leased.value
        }
        if (rc < 0) {
            val detail = MpvNativeBridge.nativeErrorString(rc)
            return EngineResult.Failure(
                EngineError.Backend(
                    code = rc,
                    operation = "mpv_set_option_string:$name",
                    message = "mpv_set_option_string('$name'='$value') failed: $detail",
                ),
            )
        }
        return EngineResult.Success(Unit)
    }

    override fun initialize(): EngineResult<Unit> {
        val leased = handleGate.withActiveHandle("mpv_initialize") { activeHandle ->
            MpvNativeBridge.nativeInitialize(activeHandle)
        }
        val rc = when (leased) {
            is EngineResult.Failure -> return leased
            is EngineResult.Success -> leased.value
        }
        if (rc < 0) {
            val detail = MpvNativeBridge.nativeErrorString(rc)
            return EngineResult.Failure(
                EngineError.Backend(
                    code = rc,
                    operation = "mpv_initialize",
                    message = "mpv_initialize() failed: $detail",
                ),
            )
        }
        return EngineResult.Success(Unit)
    }

    override fun destroy() {
        handleGate.destroy()
    }

    internal fun loadFileAsync(
        requestId: Long,
        path: String,
        flag: String = "replace",
    ): EngineResult<Unit> {
        if (requestId <= 0L) {
            return EngineResult.Failure(
                EngineError.InvalidArgument(
                    parameter = "requestId",
                    message = "Async command requestId must be positive: $requestId",
                ),
            )
        }
        val encodedPath = when (val encoded = encodeUtf8NonNulPath(path)) {
            is EngineResult.Failure -> return encoded
            is EngineResult.Success -> encoded.value
        }
        val flagValidation = validateAsciiOptionString("loadfile.flag", flag, allowEmpty = false)
        if (flagValidation is EngineResult.Failure) {
            return flagValidation
        }
        val leased = handleGate.withActiveHandle("mpv_command_async:loadfile") { activeHandle ->
            MpvNativeBridge.nativeLoadFileAsync(activeHandle, requestId, encodedPath, flag)
        }
        return mapNativeResult(leased, "mpv_command_async:loadfile", "loadfile submission failed")
    }

    internal fun commandAsync(
        requestId: Long,
        args: Array<String>,
    ): EngineResult<Unit> {
        if (requestId <= 0L) {
            return EngineResult.Failure(
                EngineError.InvalidArgument(
                    parameter = "requestId",
                    message = "Async command requestId must be positive: $requestId",
                ),
            )
        }
        if (args.isEmpty()) {
            return EngineResult.Failure(
                EngineError.InvalidArgument(
                    parameter = "args",
                    message = "Async command args must not be empty",
                ),
            )
        }
        for (i in args.indices) {
            val validation = validateAsciiOptionString(
                parameter = "args[$i]",
                value = args[i],
                allowEmpty = i > 0,
            )
            if (validation is EngineResult.Failure) {
                return validation
            }
        }
        val op = "mpv_command_async:${args[0]}"
        val leased = handleGate.withActiveHandle(op) { activeHandle ->
            MpvNativeBridge.nativeCommandAsync(activeHandle, requestId, args)
        }
        return mapNativeResult(leased, op, "mpv_command_async('${args[0]}') failed")
    }

    internal fun setPropertyFlagAsync(
        requestId: Long,
        name: String,
        value: Boolean,
    ): EngineResult<Unit> {
        if (requestId <= 0L) {
            return EngineResult.Failure(
                EngineError.InvalidArgument(
                    parameter = "requestId",
                    message = "Async property requestId must be positive: $requestId",
                ),
            )
        }
        val validation = validateAsciiOptionString("property.name", name, allowEmpty = false)
        if (validation is EngineResult.Failure) {
            return validation
        }
        val op = "mpv_set_property_async:$name"
        val leased = handleGate.withActiveHandle(op) { activeHandle ->
            MpvNativeBridge.nativeSetPropertyFlagAsync(activeHandle, requestId, name, value)
        }
        return mapNativeResult(leased, op, "mpv_set_property_async('$name'=$value) failed")
    }

    internal fun getPropertyAsync(
        requestId: Long,
        name: String,
        format: Int,
    ): EngineResult<Unit> {
        if (requestId <= 0L) {
            return EngineResult.Failure(
                EngineError.InvalidArgument(
                    parameter = "requestId",
                    message = "Async property requestId must be positive: $requestId",
                ),
            )
        }
        if (!MpvNativeBridge.isSupportedGetPropertyFormat(format)) {
            return EngineResult.Failure(
                EngineError.InvalidArgument(
                    parameter = "format",
                    message = "Unsupported async get_property format: $format (supported: FLAG, INT64, DOUBLE)",
                ),
            )
        }
        val validation = validateAsciiOptionString("property.name", name, allowEmpty = false)
        if (validation is EngineResult.Failure) {
            return validation
        }
        val op = "mpv_get_property_async:$name"
        val leased = handleGate.withActiveHandle(op) { activeHandle ->
            MpvNativeBridge.nativeGetPropertyAsync(activeHandle, requestId, name, format)
        }
        return mapNativeResult(leased, op, "mpv_get_property_async('$name') failed")
    }

    internal fun observeProperty(
        replyUserdata: Long,
        name: String,
        format: Int,
    ): EngineResult<Unit> {
        if (replyUserdata <= 0L) {
            return EngineResult.Failure(
                EngineError.InvalidArgument(
                    parameter = "replyUserdata",
                    message = "Property observation replyUserdata must be positive: $replyUserdata",
                ),
            )
        }
        if (!MpvNativeBridge.isSupportedObserveFormat(format)) {
            return EngineResult.Failure(
                EngineError.InvalidArgument(
                    parameter = "format",
                    message = "Unsupported property observe format: $format (supported: NONE, FLAG, INT64, DOUBLE)",
                ),
            )
        }
        val validation = validateAsciiOptionString("property.name", name, allowEmpty = false)
        if (validation is EngineResult.Failure) {
            return validation
        }
        val op = "mpv_observe_property:$name"
        val leased = handleGate.withActiveHandle(op) { activeHandle ->
            MpvNativeBridge.nativeObserveProperty(activeHandle, replyUserdata, name, format)
        }
        return mapNativeResult(leased, op, "mpv_observe_property('$name') failed")
    }

    override fun waitEvent(
        timeoutSeconds: Double,
        outEvent: MpvRawEvent,
    ): EngineResult<Unit> {
        if (!timeoutSeconds.isFinite() ||
            timeoutSeconds < 0.0 ||
            timeoutSeconds > MpvNativeBridge.MAX_WAIT_TIMEOUT_SECONDS
        ) {
            outEvent.reset()
            return EngineResult.Failure(
                EngineError.InvalidArgument(
                    parameter = "timeoutSeconds",
                    message = "Event wait timeout must be finite and within 0.0..${MpvNativeBridge.MAX_WAIT_TIMEOUT_SECONDS}: $timeoutSeconds",
                ),
            )
        }
        val leased = handleGate.withActiveHandle("mpv_wait_event") { activeHandle ->
            MpvNativeBridge.nativeWaitEvent(activeHandle, timeoutSeconds, outEvent)
        }
        return mapNativeResult(leased, "mpv_wait_event", "mpv_wait_event() failed")
    }

    internal fun abortAsyncCommand(requestId: Long): Boolean {
        if (requestId <= 0L) {
            return false
        }
        return handleGate.withClosingCapableHandle { leasedHandle ->
            MpvNativeBridge.nativeAbortAsyncCommand(leasedHandle, requestId)
        }
    }

    override fun wakeup(): Boolean = handleGate.withClosingCapableHandle { leasedHandle ->
        MpvNativeBridge.nativeWakeup(leasedHandle)
    }

    private fun mapNativeResult(
        leased: EngineResult<Int>,
        operation: String,
        failurePrefix: String,
    ): EngineResult<Unit> {
        val rc = when (leased) {
            is EngineResult.Failure -> return leased
            is EngineResult.Success -> leased.value
        }
        if (rc < 0) {
            val detail = MpvNativeBridge.nativeErrorString(rc)
            return EngineResult.Failure(
                EngineError.Backend(
                    code = rc,
                    operation = operation,
                    message = "$failurePrefix: $detail",
                ),
            )
        }
        return EngineResult.Success(Unit)
    }
}
