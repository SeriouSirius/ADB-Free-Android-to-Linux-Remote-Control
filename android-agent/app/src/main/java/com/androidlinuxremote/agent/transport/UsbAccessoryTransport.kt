package com.androidlinuxremote.agent.transport

import android.content.Context
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import android.util.Log
import com.androidlinuxremote.agent.protocol.Frame
import com.androidlinuxremote.agent.protocol.ProtocolCodec
import com.androidlinuxremote.agent.protocol.ProtocolConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Android Open Accessory (USB AOA) transport using standard public `UsbManager.openAccessory()`.
 *
 * Uses raw unbuffered `FileInputStream` / `FileOutputStream` strictly sized to AOA's 16,384-byte
 * packet buffer limit (avoiding `BufferedInputStream` whose `available()` triggers `EINVAL` on
 * `/dev/usb_accessory` and stalls inbound control frames).
 */
class UsbAccessoryTransport(
    private val pfd: ParcelFileDescriptor,
) : Transport {

    private val rawInput = FileInputStream(pfd.fileDescriptor)
    private val rawOutput = FileOutputStream(pfd.fileDescriptor)
    private val readMutex = Mutex()
    private val writeMutex = Mutex()

    // Dedicated 16 KiB AOA read buffer (never calls available() and never requests > 16384 bytes).
    private val rxBuf = ByteArray(AOA_BUFFER_SIZE)
    private var rxPos: Int = 0
    private var rxLen: Int = 0

    override val capabilities: TransportCapabilities = TransportCapabilities.USB_AOA

    override suspend fun readFrame(): Frame = readMutex.withLock {
        withContext(Dispatchers.IO) {
            val headerBytes = ByteArray(ProtocolConstants.HEADER_LEN)
            readExact(headerBytes)
            val header = ProtocolCodec.decodeHeader(headerBytes)
            val payload = ByteArray(header.payloadLen)
            if (header.payloadLen > 0) {
                readExact(payload)
            }
            Frame(channel = header.channel, flags = header.flags, payload = payload)
        }
    }

    override suspend fun writeFrame(frame: Frame) = writeMutex.withLock {
        withContext(Dispatchers.IO) {
            val encoded = frame.encodeToBytes()
            var offset = 0
            while (offset < encoded.size) {
                val chunkLen = minOf(AOA_BUFFER_SIZE, encoded.size - offset)
                rawOutput.write(encoded, offset, chunkLen)
                offset += chunkLen
            }
        }
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        runCatching { rawInput.close() }
        runCatching { rawOutput.close() }
        runCatching { pfd.close() }
        Unit
    }

    private fun readExact(dst: ByteArray) {
        var filled = 0
        while (filled < dst.size) {
            if (rxPos >= rxLen) {
                val n = rawInput.read(rxBuf, 0, AOA_BUFFER_SIZE)
                if (n < 0) {
                    throw EOFException("USB AOA stream closed")
                }
                if (n == 0) {
                    continue
                }
                rxPos = 0
                rxLen = n
            }
            val take = minOf(dst.size - filled, rxLen - rxPos)
            System.arraycopy(rxBuf, rxPos, dst, filled, take)
            rxPos += take
            filled += take
        }
    }

    companion object {
        private const val TAG = "UsbAccessoryTransport"
        private const val AOA_BUFFER_SIZE = 16 * 1024
        const val MANUFACTURER = "AndroidLinuxRemote"
        const val MODEL = "LinuxClient"

        fun tryOpenAttached(context: Context): UsbAccessoryTransport? {
            val usbManager = context.applicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager
                ?: return null
            val accessory: UsbAccessory = usbManager.accessoryList?.firstOrNull { acc ->
                acc.manufacturer == MANUFACTURER && acc.model == MODEL
            } ?: return null

            if (!usbManager.hasPermission(accessory)) {
                Log.i(TAG, "USB AOA accessory attached but permission not yet granted")
                return null
            }

            val pfd = usbManager.openAccessory(accessory) ?: return null
            Log.i(TAG, "Opened Android Open Accessory (USB AOA) transport")
            return UsbAccessoryTransport(pfd)
        }
    }
}
