package com.shilapi.xcertplay.transport

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Splices one mux relay stream to a TCP listener on this device's loopback.
 *
 * In relay mode the head unit's AirPlay listeners bind 127.0.0.1 while the
 * iPhone connects to the Redmi's AP address. The Redmi accepts the connection
 * and opens a mux stream; this relay dials the matching local port and pumps
 * bytes both ways. Closing either side closes the other.
 */
object TcpRelay {

    fun splice(stream: BlockingDuplexByteStream, port: Int, onLog: (String) -> Unit) {
        Thread({
            var socket: Socket? = null
            try {
                val connected = Socket()
                socket = connected
                connected.tcpNoDelay = true
                connected.connect(
                    InetSocketAddress(InetAddress.getByName("127.0.0.1"), port),
                    CONNECT_TIMEOUT_MILLIS,
                )
                onLog("usb mux relay: stream connected to 127.0.0.1:$port")
                val toSocket = Thread(
                    { pumpStreamToSocket(stream, connected, onLog) },
                    "xcertplay-tcp-relay-down",
                ).apply { isDaemon = true }
                toSocket.start()
                pumpSocketToStream(connected, stream, onLog)
                runCatching { stream.close() }
                runCatching { connected.close() }
                toSocket.join(JOIN_MILLIS)
            } catch (error: Exception) {
                onLog("usb mux relay: connect to 127.0.0.1:$port failed: ${error.message}")
                runCatching { stream.close() }
                runCatching { socket?.close() }
            }
        }, "xcertplay-tcp-relay").apply { isDaemon = true }.start()
    }

    private fun pumpStreamToSocket(
        stream: BlockingDuplexByteStream,
        socket: Socket,
        onLog: (String) -> Unit,
    ) {
        try {
            val out = socket.getOutputStream()
            while (true) {
                val chunk = stream.recv(READ_CHUNK_BYTES, RECV_TIMEOUT_MILLIS)
                when {
                    chunk == null -> continue
                    chunk.isEmpty() -> break // stream EOF
                    else -> {
                        out.write(chunk)
                        out.flush()
                    }
                }
            }
        } catch (error: Exception) {
            onLog("usb mux relay: stream->socket ended: ${error.message}")
        } finally {
            runCatching { socket.shutdownOutput() }
        }
    }

    private fun pumpSocketToStream(
        socket: Socket,
        stream: BlockingDuplexByteStream,
        onLog: (String) -> Unit,
    ) {
        try {
            val input = socket.getInputStream()
            val buffer = ByteArray(READ_CHUNK_BYTES)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                stream.send(if (count == buffer.size) buffer else buffer.copyOf(count))
            }
        } catch (error: Exception) {
            onLog("usb mux relay: socket->stream ended: ${error.message}")
        }
    }

    private const val CONNECT_TIMEOUT_MILLIS = 5_000
    private const val RECV_TIMEOUT_MILLIS = 500L
    private const val JOIN_MILLIS = 1_000L
    private const val READ_CHUNK_BYTES = 16_384
}
