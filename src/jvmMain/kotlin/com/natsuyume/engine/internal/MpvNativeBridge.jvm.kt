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
    internal external fun nativeCreate(): Long

    @JvmStatic
    internal external fun nativeSetPropertyString(handle: Long, name: String, value: String): Int

    @JvmStatic
    internal external fun nativeInitialize(handle: Long): Int

    @JvmStatic
    internal external fun nativeTerminateDestroy(handle: Long)

    @JvmStatic
    internal external fun nativeErrorString(code: Int): String
}

/**
 * Holds at most one native `mpv_handle*` as a private [Long] for a single
 * [LibmpvBackendResource] instance.
 */
internal class JvmMpvBootstrapSession : MpvBootstrapSession {
    private val handleLock = Any()
    private var handle: Long = 0L

    override fun load(): EngineResult<Unit> = MpvNativeBridge.ensureLoaded()

    override fun create(): EngineResult<Unit> {
        val currentLocale = MpvNativeBridge.nativeGetLcNumeric()
        if (!isCompatibleLcNumeric(currentLocale)) {
            return EngineResult.Failure(
                EngineError.Initialization(
                    message = "Incompatible native LC_NUMERIC locale '${currentLocale ?: "null"}'. " +
                        "libmpv requires LC_NUMERIC=C (or POSIX), and JNI does not mutate the " +
                        "process-wide locale. Launch the host process with LC_NUMERIC=C.",
                ),
            )
        }

        val created = MpvNativeBridge.nativeCreate()
        if (created == 0L) {
            return EngineResult.Failure(
                EngineError.Initialization(
                    message = "mpv_create() returned null (out of memory or incompatible LC_NUMERIC locale)",
                ),
            )
        }

        synchronized(handleLock) {
            handle = created
        }
        return EngineResult.Success(Unit)
    }

    override fun setOption(name: String, value: String): EngineResult<Unit> {
        val activeHandle = synchronized(handleLock) { handle }
        if (activeHandle == 0L) {
            return EngineResult.Failure(
                EngineError.InvalidState(
                    currentState = "NoHandle",
                    operation = "setOption:$name",
                    message = "Cannot set option '$name' without an active libmpv handle",
                ),
            )
        }

        val rc = MpvNativeBridge.nativeSetPropertyString(activeHandle, name, value)
        if (rc < 0) {
            val detail = MpvNativeBridge.nativeErrorString(rc)
            return EngineResult.Failure(
                EngineError.Backend(
                    code = rc,
                    operation = "setOption:$name",
                    message = "Failed to set libmpv option '$name'='$value': $detail",
                ),
            )
        }
        return EngineResult.Success(Unit)
    }

    override fun initialize(): EngineResult<Unit> {
        val activeHandle = synchronized(handleLock) { handle }
        if (activeHandle == 0L) {
            return EngineResult.Failure(
                EngineError.InvalidState(
                    currentState = "NoHandle",
                    operation = "mpv_initialize",
                    message = "Cannot initialize libmpv without an active handle",
                ),
            )
        }

        val rc = MpvNativeBridge.nativeInitialize(activeHandle)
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
        val toDestroy = synchronized(handleLock) {
            val current = handle
            handle = 0L
            current
        }
        if (toDestroy != 0L) {
            MpvNativeBridge.nativeTerminateDestroy(toDestroy)
        }
    }
}
