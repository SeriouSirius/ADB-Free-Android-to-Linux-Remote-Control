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
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * Primary Wi-Fi / USB-Tethering TCP (or TLS-over-TCP) transport with `TCP_NODELAY` enabled.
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
 * TCP listener that accepts incoming Linux client sessions (wrapped in TLS via `SSLServerSocket`
 * when [sslContext] is supplied).
 */
class TcpTransportServer(
    val port: Int,
    sslContext: SSLContext? = null,
) {
    val tlsEnabled: Boolean = sslContext != null

    private val serverSocket: ServerSocket = if (sslContext != null) {
        (sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
            reuseAddress = true
            val preferred = supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
            if (preferred.isNotEmpty()) {
                enabledProtocols = preferred.toTypedArray()
            }
            bind(InetSocketAddress(port))
        }
    } else {
        ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(port))
        }
    }

    suspend fun accept(): TcpSocketTransport = withContext(Dispatchers.IO) {
        val client = serverSocket.accept()
        try {
            client.tcpNoDelay = true
            client.keepAlive = true
            if (client is SSLSocket) {
                client.soTimeout = HANDSHAKE_TIMEOUT_MS
                client.useClientMode = false
                client.startHandshake()
                client.soTimeout = 0
            }
            TcpSocketTransport(client)
        } catch (e: Exception) {
            runCatching { client.close() }
            throw e
        }
    }

    fun close() {
        runCatching { serverSocket.close() }
    }

    companion object {
        private const val HANDSHAKE_TIMEOUT_MS = 10_000
    }
}
