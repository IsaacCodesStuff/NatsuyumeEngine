package com.natsuyume.engine

actual fun platformName(): String {
    val osName = System.getProperty("os.name") ?: "Unknown OS"
    val osArch = System.getProperty("os.arch") ?: "Unknown Arch"
    return "JVM ($osName / $osArch)"
}
