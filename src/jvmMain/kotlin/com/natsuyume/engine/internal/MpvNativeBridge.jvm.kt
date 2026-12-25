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
}

/**
 * Holds at most one native `mpv_handle*` as a private [Long] for a single
 * [LibmpvBackendResource] instance, guarded by [MpvHandleGate] so native calls
 * can never overlap with `mpv_terminate_destroy()`.
 */
internal class JvmMpvBootstrapSession : MpvBootstrapSession {
    private val handleGate = MpvHandleGate(
        ops = object : MpvHandleOps {
            // nativeWakeup is introduced in M5.2.2; M5.2.1 has no blocking event waits yet.
            override fun wakeup(handle: Long) = Unit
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
}
