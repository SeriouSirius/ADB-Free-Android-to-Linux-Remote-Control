package com.androidlinuxremote.agent.transport

import com.androidlinuxremote.agent.protocol.Frame
import com.androidlinuxremote.agent.protocol.ProtocolCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Primary Wi-Fi / USB-Tethering TCP transport over an accepted [Socket] with `TCP_NODELAY` enabled.
 */
class TcpSocketTransport(
    private val socket: Socket,
) : Transport {

    private val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 64 * 1024))
    private val output = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
    private val writeMutex = Mutex()

    init {
        socket.tcpNoDelay = true
    }

    override val capabilities: TransportCapabilities = TransportCapabilities.WIFI_LAN

    override suspend fun readFrame(): Frame = withContext(Dispatchers.IO) {
        ProtocolCodec.readFrame(input)
    }

    override suspend fun writeFrame(frame: Frame) = writeMutex.withLock {
        withContext(Dispatchers.IO) {
            ProtocolCodec.writeFrame(output, frame)
        }
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        runCatching { output.flush() }
        runCatching { socket.close() }
        Unit
    }
}

/**
 * TCP listener that accepts incoming Linux client sessions on the configured port.
 */
class TcpTransportServer(
    val port: Int,
) {
    private val serverSocket = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress(port))
    }

    suspend fun accept(): TcpSocketTransport = withContext(Dispatchers.IO) {
        val client = serverSocket.accept()
        TcpSocketTransport(client)
    }

    fun close() {
        runCatching { serverSocket.close() }
    }
}
