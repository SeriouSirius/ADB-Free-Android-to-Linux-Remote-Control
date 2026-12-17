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

        val BLUETOOTH_RFCOMM = TransportCapabilities(
            maxRecommendedBitrateBps = 800_000,
            maxRecommendedFps = 10,
            supportsVideo = true,
        )
    }
}

/**
 * Transport-agnostic framing interface implemented by Wi-Fi TCP, Bluetooth RFCOMM, and USB.
 */
interface Transport {
    suspend fun readFrame(): Frame
    suspend fun writeFrame(frame: Frame)
    suspend fun close()
    val capabilities: TransportCapabilities
}
