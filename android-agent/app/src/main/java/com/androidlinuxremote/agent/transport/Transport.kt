package com.androidlinuxremote.agent.transport

import com.androidlinuxremote.agent.protocol.Frame

data class TransportCapabilities(
    val maxRecommendedBitrateBps: Int,
    val maxRecommendedFps: Int,
    val supportsVideo: Boolean,
) {
    companion object {
        val WIFI_LAN = TransportCapabilities(
            maxRecommendedBitrateBps = 30_000_000,
            maxRecommendedFps = 60,
            supportsVideo = true,
        )

        val USB_AOA = TransportCapabilities(
            maxRecommendedBitrateBps = 30_000_000,
            maxRecommendedFps = 60,
            supportsVideo = true,
        )
    }
}

/**
 * Transport-agnostic framing interface implemented by Wi-Fi TCP/TLS and USB transports.
 */
interface Transport {
    suspend fun readFrame(): Frame
    suspend fun writeFrame(frame: Frame)
    suspend fun close()
    val capabilities: TransportCapabilities
}
