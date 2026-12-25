package com.natsuyume.engine.model

import kotlin.jvm.JvmInline

/**
 * String-backed location of a playable media resource.
 *
 * Accepts both filesystem paths and URI-form locations (such as `content://` or `file://`)
 * without enforcing platform-specific filesystem or RFC 3986 URI checks in `commonMain`.
 */
@JvmInline
value class MediaLocation(val value: String) {
    init {
        require(value.isNotBlank()) { "MediaLocation must not be blank" }
    }
}
