#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <clocale>
#include <string>
#include <type_traits>
#include <vector>

#include <jni.h>
#include <mpv/client.h>

namespace {

constexpr const char* kBridgeClassName = "com/natsuyume/engine/internal/MpvNativeBridge";

constexpr jint kCreateOk = 0;
constexpr jint kCreateErrorLocale = -1;
constexpr jint kCreateErrorMpvNull = -2;

constexpr size_t kMaxDiagnosticSummaryBytes = 256;
constexpr int kMaxDiagnosticMapEntries = 16;
constexpr double kMaxWaitTimeoutSeconds = 5.0;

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

bool copyNonNulUtf8Bytes(JNIEnv* env, jbyteArray array, std::vector<char>& out) {
    if (array == nullptr) {
        return false;
    }
    const jsize len = env->GetArrayLength(array);
    if (len <= 0) {
        return false;
    }
    out.resize(static_cast<size_t>(len) + 1);
    env->GetByteArrayRegion(array, 0, len, reinterpret_cast<jbyte*>(out.data()));
    if (env->ExceptionCheck()) {
        return false;
    }
    for (jsize i = 0; i < len; ++i) {
        if (out[static_cast<size_t>(i)] == '\0') {
            return false;
        }
    }
    out[static_cast<size_t>(len)] = '\0';
    return true;
}

bool isSupportedObserveFormat(jint format) {
    switch (format) {
        case MPV_FORMAT_NONE:
        case MPV_FORMAT_FLAG:
        case MPV_FORMAT_INT64:
        case MPV_FORMAT_DOUBLE:
            return true;
        default:
            return false;
    }
}

bool isSupportedGetPropertyFormat(jint format) {
    switch (format) {
        case MPV_FORMAT_FLAG:
        case MPV_FORMAT_INT64:
        case MPV_FORMAT_DOUBLE:
            return true;
        default:
            return false;
    }
}

class BoundedDiagnosticBuilder {
public:
    void appendRaw(const char* text) {
        if (text == nullptr) {
            return;
        }
        for (const char* p = text; *p != '\0'; ++p) {
            appendChar(*p);
            if (truncated_) {
                return;
            }
        }
    }

    void appendSanitized(const char* text) {
        if (text == nullptr) {
            appendRaw("<null>");
            return;
        }
        for (const unsigned char* p = reinterpret_cast<const unsigned char*>(text); *p != '\0'; ++p) {
            const unsigned char ch = *p;
            if (ch >= 0x20 && ch <= 0x7E) {
                appendChar(static_cast<char>(ch));
            } else {
                char hex[5];
                std::snprintf(hex, sizeof(hex), "\\x%02X", static_cast<unsigned int>(ch));
                appendRaw(hex);
            }
            if (truncated_) {
                return;
            }
        }
    }

    void markTruncated() {
        truncated_ = true;
    }

    bool empty() const { return buffer_.empty(); }
    bool truncated() const { return truncated_; }
    const char* c_str() const { return buffer_.c_str(); }

private:
    void appendChar(char ch) {
        if (buffer_.size() >= kMaxDiagnosticSummaryBytes) {
            truncated_ = true;
            return;
        }
        buffer_.push_back(ch);
    }

    std::string buffer_;
    bool truncated_ = false;
};

void appendScalarSummary(BoundedDiagnosticBuilder& builder, const mpv_node& node) {
    char numBuf[64];
    switch (node.format) {
        case MPV_FORMAT_NONE:
            builder.appendRaw("none");
            break;
        case MPV_FORMAT_FLAG:
            builder.appendRaw(node.u.flag != 0 ? "flag=true" : "flag=false");
            break;
        case MPV_FORMAT_INT64:
            std::snprintf(
                numBuf,
                sizeof(numBuf),
                "int64=%lld",
                static_cast<long long>(node.u.int64)
            );
            builder.appendRaw(numBuf);
            break;
        case MPV_FORMAT_DOUBLE:
            std::snprintf(numBuf, sizeof(numBuf), "double=%.6g", node.u.double_);
            builder.appendRaw(numBuf);
            break;
        case MPV_FORMAT_STRING:
            builder.appendRaw("string=");
            builder.appendSanitized(node.u.string);
            break;
        case MPV_FORMAT_NODE_ARRAY: {
            const int count = node.u.list != nullptr ? node.u.list->num : 0;
            std::snprintf(numBuf, sizeof(numBuf), "array(num=%d)", count);
            builder.appendRaw(numBuf);
            break;
        }
        case MPV_FORMAT_NODE_MAP: {
            const int count = node.u.list != nullptr ? node.u.list->num : 0;
            std::snprintf(numBuf, sizeof(numBuf), "map(num=%d)", count);
            builder.appendRaw(numBuf);
            break;
        }
        case MPV_FORMAT_BYTE_ARRAY: {
            const size_t size = node.u.ba != nullptr ? node.u.ba->size : 0;
            std::snprintf(numBuf, sizeof(numBuf), "bytes(size=%zu)", size);
            builder.appendRaw(numBuf);
            break;
        }
        default:
            std::snprintf(numBuf, sizeof(numBuf), "format=%d", static_cast<int>(node.format));
            builder.appendRaw(numBuf);
            break;
    }
}

bool setIntField(JNIEnv* env, jclass cls, jobject obj, const char* name, jint value) {
    jfieldID id = env->GetFieldID(cls, name, "I");
    if (id == nullptr) {
        return false;
    }
    env->SetIntField(obj, id, value);
    return !env->ExceptionCheck();
}

bool setLongField(JNIEnv* env, jclass cls, jobject obj, const char* name, jlong value) {
    jfieldID id = env->GetFieldID(cls, name, "J");
    if (id == nullptr) {
        return false;
    }
    env->SetLongField(obj, id, value);
    return !env->ExceptionCheck();
}

bool setBooleanField(JNIEnv* env, jclass cls, jobject obj, const char* name, jboolean value) {
    jfieldID id = env->GetFieldID(cls, name, "Z");
    if (id == nullptr) {
        return false;
    }
    env->SetBooleanField(obj, id, value);
    return !env->ExceptionCheck();
}

bool setDoubleField(JNIEnv* env, jclass cls, jobject obj, const char* name, jdouble value) {
    jfieldID id = env->GetFieldID(cls, name, "D");
    if (id == nullptr) {
        return false;
    }
    env->SetDoubleField(obj, id, value);
    return !env->ExceptionCheck();
}

bool setStringField(JNIEnv* env, jclass cls, jobject obj, const char* name, const char* value) {
    jfieldID id = env->GetFieldID(cls, name, "Ljava/lang/String;");
    if (id == nullptr) {
        return false;
    }
    jstring jVal = env->NewStringUTF(value);
    if (jVal == nullptr) {
        return false;
    }
    env->SetObjectField(obj, id, jVal);
    env->DeleteLocalRef(jVal);
    return !env->ExceptionCheck();
}

bool resetRawEvent(JNIEnv* env, jclass eventClass, jobject outEvent) {
    jmethodID resetMethod = env->GetMethodID(eventClass, "reset", "()V");
    if (resetMethod == nullptr) {
        return false;
    }
    env->CallVoidMethod(outEvent, resetMethod);
    return !env->ExceptionCheck();
}

jint JNICALL nativeLoadFileAsync(
    JNIEnv* env,
    jclass,
    jlong rawHandle,
    jlong requestId,
    jbyteArray jUtf8Path,
    jstring jFlag
) {
    mpv_handle* ctx = toMpvHandle(rawHandle);
    if (ctx == nullptr || requestId <= 0 || jUtf8Path == nullptr || jFlag == nullptr) {
        return MPV_ERROR_INVALID_PARAMETER;
    }

    std::vector<char> pathBytes;
    if (!copyNonNulUtf8Bytes(env, jUtf8Path, pathBytes)) {
        if (env->ExceptionCheck()) {
            return MPV_ERROR_GENERIC;
        }
        return MPV_ERROR_INVALID_PARAMETER;
    }

    ScopedUtfChars flag(env, jFlag);
    if (flag.get() == nullptr) {
        return MPV_ERROR_GENERIC;
    }
    if (!isValidNonNulAscii(env, jFlag, flag.get(), /*allowEmpty=*/false)) {
        return MPV_ERROR_INVALID_PARAMETER;
    }

    const char* args[] = { "loadfile", pathBytes.data(), flag.get(), nullptr };
    return static_cast<jint>(mpv_command_async(ctx, static_cast<uint64_t>(requestId), args));
}

jint JNICALL nativeCommandAsync(
    JNIEnv* env,
    jclass,
    jlong rawHandle,
    jlong requestId,
    jobjectArray jArgs
) {
    mpv_handle* ctx = toMpvHandle(rawHandle);
    if (ctx == nullptr || requestId <= 0 || jArgs == nullptr) {
        return MPV_ERROR_INVALID_PARAMETER;
    }

    const jsize argCount = env->GetArrayLength(jArgs);
    if (argCount <= 0) {
        return MPV_ERROR_INVALID_PARAMETER;
    }

    std::vector<std::string> ownedArgs;
    ownedArgs.reserve(static_cast<size_t>(argCount));

    for (jsize i = 0; i < argCount; ++i) {
        jobject elem = env->GetObjectArrayElement(jArgs, i);
        if (env->ExceptionCheck()) {
            return MPV_ERROR_GENERIC;
        }
        if (elem == nullptr) {
            return MPV_ERROR_INVALID_PARAMETER;
        }
        auto jStr = static_cast<jstring>(elem);
        {
            ScopedUtfChars utf(env, jStr);
            if (utf.get() == nullptr) {
                env->DeleteLocalRef(elem);
                return MPV_ERROR_GENERIC;
            }
            const bool allowEmpty = (i > 0);
            if (!isValidNonNulAscii(env, jStr, utf.get(), allowEmpty)) {
                env->DeleteLocalRef(elem);
                return MPV_ERROR_INVALID_PARAMETER;
            }
            ownedArgs.emplace_back(utf.get());
        }
        env->DeleteLocalRef(elem);
    }

    std::vector<const char*> cArgs;
    cArgs.reserve(ownedArgs.size() + 1);
    for (const auto& s : ownedArgs) {
        cArgs.push_back(s.c_str());
    }
    cArgs.push_back(nullptr);

    return static_cast<jint>(
        mpv_command_async(ctx, static_cast<uint64_t>(requestId), cArgs.data())
    );
}

jint JNICALL nativeSetPropertyFlagAsync(
    JNIEnv* env,
    jclass,
    jlong rawHandle,
    jlong requestId,
    jstring jName,
    jboolean jValue
) {
    mpv_handle* ctx = toMpvHandle(rawHandle);
    if (ctx == nullptr || requestId <= 0 || jName == nullptr) {
        return MPV_ERROR_INVALID_PARAMETER;
    }

    ScopedUtfChars name(env, jName);
    if (name.get() == nullptr) {
        return MPV_ERROR_GENERIC;
    }
    if (!isValidNonNulAscii(env, jName, name.get(), /*allowEmpty=*/false)) {
        return MPV_ERROR_INVALID_PARAMETER;
    }

    int flag = jValue == JNI_TRUE ? 1 : 0;
    return static_cast<jint>(
        mpv_set_property_async(
            ctx,
            static_cast<uint64_t>(requestId),
            name.get(),
            MPV_FORMAT_FLAG,
            &flag
        )
    );
}

void JNICALL nativeAbortAsyncCommand(
    JNIEnv*,
    jclass,
    jlong rawHandle,
    jlong requestId
) {
    mpv_handle* ctx = toMpvHandle(rawHandle);
    if (ctx == nullptr || requestId <= 0) {
        return;
    }
    mpv_abort_async_command(ctx, static_cast<uint64_t>(requestId));
}

jint JNICALL nativeGetPropertyAsync(
    JNIEnv* env,
    jclass,
    jlong rawHandle,
    jlong requestId,
    jstring jName,
    jint format
) {
    mpv_handle* ctx = toMpvHandle(rawHandle);
    if (ctx == nullptr || requestId <= 0 || jName == nullptr || !isSupportedGetPropertyFormat(format)) {
        return MPV_ERROR_INVALID_PARAMETER;
    }

    ScopedUtfChars name(env, jName);
    if (name.get() == nullptr) {
        return MPV_ERROR_GENERIC;
    }
    if (!isValidNonNulAscii(env, jName, name.get(), /*allowEmpty=*/false)) {
        return MPV_ERROR_INVALID_PARAMETER;
    }

    return static_cast<jint>(
        mpv_get_property_async(
            ctx,
            static_cast<uint64_t>(requestId),
            name.get(),
            static_cast<mpv_format>(format)
        )
    );
}

jint JNICALL nativeObserveProperty(
    JNIEnv* env,
    jclass,
    jlong rawHandle,
    jlong replyUserdata,
    jstring jName,
    jint format
) {
    mpv_handle* ctx = toMpvHandle(rawHandle);
    if (ctx == nullptr || replyUserdata <= 0 || jName == nullptr || !isSupportedObserveFormat(format)) {
        return MPV_ERROR_INVALID_PARAMETER;
    }

    ScopedUtfChars name(env, jName);
    if (name.get() == nullptr) {
        return MPV_ERROR_GENERIC;
    }
    if (!isValidNonNulAscii(env, jName, name.get(), /*allowEmpty=*/false)) {
        return MPV_ERROR_INVALID_PARAMETER;
    }

    return static_cast<jint>(
        mpv_observe_property(
            ctx,
            static_cast<uint64_t>(replyUserdata),
            name.get(),
            static_cast<mpv_format>(format)
        )
    );
}

jint JNICALL nativeWaitEvent(
    JNIEnv* env,
    jclass,
    jlong rawHandle,
    jdouble timeoutSeconds,
    jobject outEvent
) {
    if (outEvent == nullptr) {
        return MPV_ERROR_INVALID_PARAMETER;
    }

    jclass eventClass = env->GetObjectClass(outEvent);
    if (eventClass == nullptr) {
        return MPV_ERROR_GENERIC;
    }

    if (!resetRawEvent(env, eventClass, outEvent)) {
        env->DeleteLocalRef(eventClass);
        return MPV_ERROR_GENERIC;
    }

    mpv_handle* ctx = toMpvHandle(rawHandle);
    const double timeout = static_cast<double>(timeoutSeconds);
    if (ctx == nullptr || !std::isfinite(timeout) || timeout < 0.0 || timeout > kMaxWaitTimeoutSeconds) {
        env->DeleteLocalRef(eventClass);
        return MPV_ERROR_INVALID_PARAMETER;
    }

    mpv_event* ev = mpv_wait_event(ctx, timeout);
    if (ev == nullptr) {
        env->DeleteLocalRef(eventClass);
        return MPV_ERROR_GENERIC;
    }

    bool ok = setIntField(env, eventClass, outEvent, "eventId", static_cast<jint>(ev->event_id))
        && setIntField(env, eventClass, outEvent, "errorCode", static_cast<jint>(ev->error))
        && setLongField(env, eventClass, outEvent, "replyUserdata", static_cast<jlong>(ev->reply_userdata));

    if (ok && ev->data != nullptr) {
        switch (ev->event_id) {
            case MPV_EVENT_START_FILE: {
                const auto* start = static_cast<const mpv_event_start_file*>(ev->data);
                ok = setBooleanField(env, eventClass, outEvent, "hasEntryId", JNI_TRUE)
                    && setLongField(env, eventClass, outEvent, "entryId", static_cast<jlong>(start->playlist_entry_id));
                break;
            }

            case MPV_EVENT_END_FILE: {
                const auto* end = static_cast<const mpv_event_end_file*>(ev->data);
                ok = setBooleanField(env, eventClass, outEvent, "hasEntryId", JNI_TRUE)
                    && setLongField(env, eventClass, outEvent, "entryId", static_cast<jlong>(end->playlist_entry_id))
                    && setIntField(env, eventClass, outEvent, "endReason", static_cast<jint>(end->reason))
                    && setIntField(env, eventClass, outEvent, "endErrorCode", static_cast<jint>(end->error));
                break;
            }

            case MPV_EVENT_PROPERTY_CHANGE:
            case MPV_EVENT_GET_PROPERTY_REPLY: {
                const auto* prop = static_cast<const mpv_event_property*>(ev->data);
                ok = setIntField(env, eventClass, outEvent, "propertyFormat", static_cast<jint>(prop->format));
                if (ok && prop->name != nullptr) {
                    BoundedDiagnosticBuilder nameBuilder;
                    nameBuilder.appendSanitized(prop->name);
                    ok = setStringField(env, eventClass, outEvent, "propertyName", nameBuilder.c_str());
                }
                if (ok && prop->data != nullptr) {
                    if (prop->format == MPV_FORMAT_FLAG) {
                        const int flag = *static_cast<const int*>(prop->data);
                        ok = setBooleanField(env, eventClass, outEvent, "flagValue", flag != 0 ? JNI_TRUE : JNI_FALSE);
                    } else if (prop->format == MPV_FORMAT_INT64) {
                        const int64_t value = *static_cast<const int64_t*>(prop->data);
                        ok = setLongField(env, eventClass, outEvent, "int64Value", static_cast<jlong>(value));
                    } else if (prop->format == MPV_FORMAT_DOUBLE) {
                        const double value = *static_cast<const double*>(prop->data);
                        ok = setDoubleField(env, eventClass, outEvent, "doubleValue", static_cast<jdouble>(value));
                    }
                }
                break;
            }

            case MPV_EVENT_COMMAND_REPLY: {
                const auto* cmd = static_cast<const mpv_event_command*>(ev->data);
                const mpv_node& result = cmd->result;
                ok = setIntField(env, eventClass, outEvent, "commandResultFormat", static_cast<jint>(result.format));
                if (ok && result.format != MPV_FORMAT_NONE) {
                    BoundedDiagnosticBuilder summary;
                    if (result.format == MPV_FORMAT_NODE_MAP && result.u.list != nullptr) {
                        const mpv_node_list* list = result.u.list;
                        const int total = list->num;
                        const int limit = total < kMaxDiagnosticMapEntries ? total : kMaxDiagnosticMapEntries;
                        if (total > kMaxDiagnosticMapEntries) {
                            summary.markTruncated();
                        }
                        for (int i = 0; i < limit; ++i) {
                            const char* key = list->keys != nullptr ? list->keys[i] : nullptr;
                            const mpv_node& val = list->values[i];
                            if (ok && key != nullptr && std::strcmp(key, "playlist_entry_id") == 0
                                && val.format == MPV_FORMAT_INT64) {
                                ok = setBooleanField(env, eventClass, outEvent, "hasLoadfileEntryId", JNI_TRUE)
                                    && setLongField(env, eventClass, outEvent, "loadfileEntryId", static_cast<jlong>(val.u.int64));
                            }
                            if (i > 0) {
                                summary.appendRaw(", ");
                            }
                            summary.appendSanitized(key);
                            summary.appendRaw("=");
                            appendScalarSummary(summary, val);
                            if (summary.truncated()) {
                                break;
                            }
                        }
                    } else {
                        appendScalarSummary(summary, result);
                    }
                    if (ok && !summary.empty()) {
                        ok = setStringField(env, eventClass, outEvent, "commandResultSummary", summary.c_str());
                    }
                    if (ok && summary.truncated()) {
                        ok = setBooleanField(env, eventClass, outEvent, "commandResultTruncated", JNI_TRUE);
                    }
                }
                break;
            }

            default:
                break;
        }
    }

    env->DeleteLocalRef(eventClass);
    return ok ? MPV_ERROR_SUCCESS : MPV_ERROR_GENERIC;
}

void JNICALL nativeWakeup(JNIEnv*, jclass, jlong rawHandle) {
    mpv_handle* ctx = toMpvHandle(rawHandle);
    if (ctx == nullptr) {
        return;
    }
    mpv_wakeup(ctx);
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
        {
            const_cast<char*>("nativeLoadFileAsync$natsuyume_engine"),
            const_cast<char*>("(JJ[BLjava/lang/String;)I"),
            toFnPtr(&nativeLoadFileAsync),
        },
        {
            const_cast<char*>("nativeCommandAsync$natsuyume_engine"),
            const_cast<char*>("(JJ[Ljava/lang/String;)I"),
            toFnPtr(&nativeCommandAsync),
        },
        {
            const_cast<char*>("nativeSetPropertyFlagAsync$natsuyume_engine"),
            const_cast<char*>("(JJLjava/lang/String;Z)I"),
            toFnPtr(&nativeSetPropertyFlagAsync),
        },
        {
            const_cast<char*>("nativeAbortAsyncCommand$natsuyume_engine"),
            const_cast<char*>("(JJ)V"),
            toFnPtr(&nativeAbortAsyncCommand),
        },
        {
            const_cast<char*>("nativeGetPropertyAsync$natsuyume_engine"),
            const_cast<char*>("(JJLjava/lang/String;I)I"),
            toFnPtr(&nativeGetPropertyAsync),
        },
        {
            const_cast<char*>("nativeObserveProperty$natsuyume_engine"),
            const_cast<char*>("(JJLjava/lang/String;I)I"),
            toFnPtr(&nativeObserveProperty),
        },
        {
            const_cast<char*>("nativeWaitEvent$natsuyume_engine"),
            const_cast<char*>("(JDLcom/natsuyume/engine/internal/MpvRawEvent;)I"),
            toFnPtr(&nativeWaitEvent),
        },
        {
            const_cast<char*>("nativeWakeup$natsuyume_engine"),
            const_cast<char*>("(J)V"),
            toFnPtr(&nativeWakeup),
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
