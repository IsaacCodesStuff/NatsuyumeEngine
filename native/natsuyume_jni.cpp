#include <cstdint>
#include <cstring>
#include <clocale>
#include <type_traits>

#include <jni.h>
#include <mpv/client.h>

namespace {

constexpr const char* kBridgeClassName = "com/natsuyume/engine/internal/MpvNativeBridge";

constexpr jint kCreateOk = 0;
constexpr jint kCreateErrorLocale = -1;
constexpr jint kCreateErrorMpvNull = -2;

class ScopedUtfChars {
public:
    ScopedUtfChars(JNIEnv* env, jstring str)
        : env_(env),
          str_(str),
          chars_(str ? env->GetStringUTFChars(str, nullptr) : nullptr) {}

    ~ScopedUtfChars() {
        if (chars_ != nullptr) {
            env_->ReleaseStringUTFChars(str_, chars_);
        }
    }

    ScopedUtfChars(const ScopedUtfChars&) = delete;
    ScopedUtfChars& operator=(const ScopedUtfChars&) = delete;

    const char* get() const { return chars_; }

private:
    JNIEnv* env_;
    jstring str_;
    const char* chars_;
};

bool isCompatibleLcNumeric(const char* locale) {
    if (locale == nullptr) {
        return false;
    }
    return std::strcmp(locale, "C") == 0 || std::strcmp(locale, "POSIX") == 0;
}

bool isValidNonNulAscii(JNIEnv* env, jstring str, const char* utfChars, bool allowEmpty) {
    const jsize charLen = env->GetStringLength(str);
    const jsize utfLen = env->GetStringUTFLength(str);
    if (!allowEmpty && charLen == 0) {
        return false;
    }
    // In JNI modified UTF-8, U+0000 encodes as 2 bytes (0xC0 0x80) and non-ASCII
    // characters encode as 2+ bytes. Requiring charLen == utfLen and checking each
    // byte is in 0x01..0x7F guarantees byte-for-byte equivalence with standard UTF-8.
    if (charLen != utfLen) {
        return false;
    }
    for (jsize i = 0; i < utfLen; ++i) {
        const auto byte = static_cast<unsigned char>(utfChars[i]);
        if (byte == 0x00 || byte >= 0x80) {
            return false;
        }
    }
    return true;
}

mpv_handle* toMpvHandle(jlong rawHandle) {
    if (rawHandle == 0) {
        return nullptr;
    }
    return reinterpret_cast<mpv_handle*>(static_cast<uintptr_t>(rawHandle));
}

jlong JNICALL nativeClientApiVersion(JNIEnv*, jclass) {
    return static_cast<jlong>(mpv_client_api_version());
}

jstring JNICALL nativeGetLcNumeric(JNIEnv* env, jclass) {
    // Read-only query: never mutates process-wide locale state.
    const char* current = std::setlocale(LC_NUMERIC, nullptr);
    if (current == nullptr) {
        return nullptr;
    }
    return env->NewStringUTF(current);
}

bool writeCreateStatus(JNIEnv* env, jintArray outStatus, jint status) {
    if (outStatus == nullptr || env->GetArrayLength(outStatus) < 1) {
        return false;
    }
    env->SetIntArrayRegion(outStatus, 0, 1, &status);
    return !env->ExceptionCheck();
}

jlong JNICALL nativeCreate(JNIEnv* env, jclass, jintArray outStatus) {
    // Cannot write a status code into a null or zero-length array; return 0 without writing.
    if (outStatus == nullptr || env->GetArrayLength(outStatus) < 1) {
        return 0;
    }

    // Defense in depth: verify LC_NUMERIC is C/POSIX without mutating global locale.
    const char* current = std::setlocale(LC_NUMERIC, nullptr);
    if (!isCompatibleLcNumeric(current)) {
        writeCreateStatus(env, outStatus, kCreateErrorLocale);
        return 0;
    }

    mpv_handle* ctx = mpv_create();
    if (ctx == nullptr) {
        writeCreateStatus(env, outStatus, kCreateErrorMpvNull);
        return 0;
    }

    if (!writeCreateStatus(env, outStatus, kCreateOk)) {
        mpv_terminate_destroy(ctx);
        return 0;
    }

    return static_cast<jlong>(reinterpret_cast<uintptr_t>(ctx));
}

jint JNICALL nativeSetOptionString(
    JNIEnv* env,
    jclass,
    jlong rawHandle,
    jstring jName,
    jstring jValue
) {
    mpv_handle* ctx = toMpvHandle(rawHandle);
    if (ctx == nullptr || jName == nullptr || jValue == nullptr) {
        return MPV_ERROR_INVALID_PARAMETER;
    }

    ScopedUtfChars name(env, jName);
    if (name.get() == nullptr) {
        // Pending JNI exception (e.g., OutOfMemoryError): return immediately.
        return MPV_ERROR_GENERIC;
    }
    if (!isValidNonNulAscii(env, jName, name.get(), /*allowEmpty=*/false)) {
        return MPV_ERROR_INVALID_PARAMETER;
    }

    ScopedUtfChars value(env, jValue);
    if (value.get() == nullptr) {
        // Pending JNI exception (e.g., OutOfMemoryError): return immediately.
        return MPV_ERROR_GENERIC;
    }
    if (!isValidNonNulAscii(env, jValue, value.get(), /*allowEmpty=*/true)) {
        return MPV_ERROR_INVALID_PARAMETER;
    }

    return static_cast<jint>(mpv_set_option_string(ctx, name.get(), value.get()));
}

jint JNICALL nativeInitialize(JNIEnv*, jclass, jlong rawHandle) {
    mpv_handle* ctx = toMpvHandle(rawHandle);
    if (ctx == nullptr) {
        return MPV_ERROR_INVALID_PARAMETER;
    }
    return static_cast<jint>(mpv_initialize(ctx));
}

void JNICALL nativeTerminateDestroy(JNIEnv*, jclass, jlong rawHandle) {
    mpv_handle* ctx = toMpvHandle(rawHandle);
    if (ctx == nullptr) {
        return;
    }
    mpv_terminate_destroy(ctx);
}

jstring JNICALL nativeErrorString(JNIEnv* env, jclass, jint code) {
    const char* text = mpv_error_string(static_cast<int>(code));
    return env->NewStringUTF(text != nullptr ? text : "unknown error");
}

template <typename Fn>
void* toFnPtr(Fn fn) {
    static_assert(std::is_pointer_v<Fn>, "Expected function pointer");
    static_assert(
        sizeof(Fn) == sizeof(void*),
        "Function pointer size must match object pointer size for JNI RegisterNatives"
    );
    void* ptr = nullptr;
    std::memcpy(&ptr, &fn, sizeof(ptr));
    return ptr;
}

} // namespace

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK || env == nullptr) {
        return JNI_ERR;
    }

    jclass bridgeClass = env->FindClass(kBridgeClassName);
    if (bridgeClass == nullptr) {
        return JNI_ERR;
    }

    // Verified against `javap -s -p` output for MpvNativeBridge.class.
    const JNINativeMethod methods[] = {
        {
            const_cast<char*>("nativeClientApiVersion$natsuyume_engine"),
            const_cast<char*>("()J"),
            toFnPtr(&nativeClientApiVersion),
        },
        {
            const_cast<char*>("nativeGetLcNumeric$natsuyume_engine"),
            const_cast<char*>("()Ljava/lang/String;"),
            toFnPtr(&nativeGetLcNumeric),
        },
        {
            const_cast<char*>("nativeCreate$natsuyume_engine"),
            const_cast<char*>("([I)J"),
            toFnPtr(&nativeCreate),
        },
        {
            const_cast<char*>("nativeSetOptionString$natsuyume_engine"),
            const_cast<char*>("(JLjava/lang/String;Ljava/lang/String;)I"),
            toFnPtr(&nativeSetOptionString),
        },
        {
            const_cast<char*>("nativeInitialize$natsuyume_engine"),
            const_cast<char*>("(J)I"),
            toFnPtr(&nativeInitialize),
        },
        {
            const_cast<char*>("nativeTerminateDestroy$natsuyume_engine"),
            const_cast<char*>("(J)V"),
            toFnPtr(&nativeTerminateDestroy),
        },
        {
            const_cast<char*>("nativeErrorString$natsuyume_engine"),
            const_cast<char*>("(I)Ljava/lang/String;"),
            toFnPtr(&nativeErrorString),
        },
    };

    const jint methodCount = static_cast<jint>(sizeof(methods) / sizeof(methods[0]));
    if (env->RegisterNatives(bridgeClass, methods, methodCount) != JNI_OK) {
        env->DeleteLocalRef(bridgeClass);
        return JNI_ERR;
    }

    env->DeleteLocalRef(bridgeClass);
    return JNI_VERSION_1_6;
}
