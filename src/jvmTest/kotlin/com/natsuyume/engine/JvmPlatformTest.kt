package com.natsuyume.engine

import kotlin.test.Test
import kotlin.test.assertTrue

class JvmPlatformTest {
    @Test
    fun jvmPlatformNameStartsWithJvm() {
        assertTrue(platformName().startsWith("JVM ("))
    }
}
