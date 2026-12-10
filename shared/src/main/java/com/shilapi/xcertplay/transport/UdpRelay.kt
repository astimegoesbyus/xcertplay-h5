package com.shilapi.xcertplay.transport

import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Datagram framing shared by the UDP relay paths: mux streams are byte streams,
 * so every datagram is wrapped as [length u16 BE][payload] to preserve its
 * boundaries end to end. The Redmi bridge implements the identical framing.
 */
internal object DatagramFraming {
    fun frame(payload: ByteArray): ByteArray {
        val out = ByteArray(2 + payload.size)
        out[0] = ((payload.size ushr 8) and 0xff).toByte()
        out[1] = (payload.size and 0xff).toByte()
        payload.copyInto(out, 2)
        return out
    }

    class Deframer {
        private var pending = ByteArray(0)

        fun feed(chunk: ByteArray, emit: (ByteArray) -> Unit) {
            if (chunk.isEmpty()) return
            pending += chunk
            while (pending.size >= 2) {
                val length = ((pending[0].toInt() and 0xff) shl 8) or
                    (pending[1].toInt() and 0xff)
                if (pending.size < 2 + length) return
                emit(pending.copyOfRange(2, 2 + length))
                pending = pending.copyOfRange(2 + length, pending.size)
            }
        }
    }
}

/**
 * UDP half of the branch-B data-plane relay: splices one mux stream onto the
 * local UDP listener at 127.0.0.1:[port] (an AirPlay timing or audio socket).
 * Mirrors [TcpRelay]'s behaviour for datagrams.
 */
object UdpRelay {
    fun splice(
        stream: BlockingDuplexByteStream,
        port: Int,
        debugLog: (String) -> Unit,
    ) {
        val socket = try {
            DatagramSocket(null).apply {
                connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
            }
        } catch (error: Exception) {
            debugLog("udp mux relay: local udp dial 127.0.0.1:$port failed: ${error.message}")
            runCatching { stream.close() }
            return
        }
        val closed = AtomicBoolean(false)
        val logged = AtomicBoolean(false)
        fun closeOnce(reason: String) {
            if (!closed.compareAndSet(false, true)) return
            runCatching { socket.close() }
            runCatching { stream.close() }
            if (logged.compareAndSet(false, true)) debugLog("udp mux relay: $reason")
        }
        debugLog("udp mux relay: stream connected to 127.0.0.1:$port (udp)")

        Thread {
            val deframer = DatagramFraming.Deframer()
            try {
                while (!closed.get()) {
                    val chunk = stream.recv(RECV_CHUNK_BYTES, RECV_TIMEOUT_MILLIS)
                    when {
                        chunk == null -> continue
                        chunk.isEmpty() -> {
                            closeOnce("stream->socket ended: peer closed stream")
                            return@Thread
                        }
                        else -> deframer.feed(chunk) { datagram ->
                            socket.send(DatagramPacket(datagram, datagram.size))
                        }
                    }
                }
            } catch (error: Exception) {
                if (!closed.get()) {
                    closeOnce("stream->socket ended: ${error.javaClass.simpleName}: ${error.message}")
                }
            }
        }.apply { isDaemon = true; name = "xcertplay-udp-relay-down"; start() }

        Thread {
            val buffer = ByteArray(MAX_DATAGRAM_BYTES)
            try {
                while (!closed.get()) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val payload = buffer.copyOf(packet.length)
                    stream.send(DatagramFraming.frame(payload))
                }
            } catch (error: Exception) {
                if (!closed.get()) {
                    closeOnce("socket->stream ended: ${error.javaClass.simpleName}: ${error.message}")
                }
            }
        }.apply { isDaemon = true; name = "xcertplay-udp-relay-up"; start() }
    }

    private const val RECV_CHUNK_BYTES = 65_536
    private const val RECV_TIMEOUT_MILLIS = 1_000L
    private const val MAX_DATAGRAM_BYTES = 65_507
}

/**
 * Loopback stand-in for the phone's UDP service (the NTP timing server the
 * AirPlay session dials at "127.0.0.1:<phone timing port>"). Datagrams landing
 * here are framed onto a freshly opened mux stream; the Redmi front-end sends
 * them on to the phone and frames any replies back, which are returned to the
 * most recent local sender.
 */
class UdpLoopbackForwarder(
    private val stream: BlockingDuplexByteStream,
    val port: Int,
    private val debugLog: (String) -> Unit,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val socket: DatagramSocket = DatagramSocket(null).apply {
        reuseAddress = true
        bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
    }

    @Volatile private var lastPeer: SocketAddress? = null

    fun start() {
        debugLog("relay timing forwarder listening on 127.0.0.1:$port")
        Thread {
            val buffer = ByteArray(MAX_DATAGRAM_BYTES)
            try {
                while (!closed.get()) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    lastPeer = packet.socketAddress
                    val payload = buffer.copyOf(packet.length)
                    stream.send(DatagramFraming.frame(payload))
                }
            } catch (error: Exception) {
                if (!closed.get()) {
                    debugLog("relay timing forwarder ended: ${error.message}")
                }
            }
        }.apply { isDaemon = true; name = "xcertplay-timing-fwd-out"; start() }

        Thread {
            val deframer = DatagramFraming.Deframer()
            try {
                while (!closed.get()) {
                    val chunk = stream.recv(RECV_CHUNK_BYTES, RECV_TIMEOUT_MILLIS)
                    when {
                        chunk == null -> continue
                        chunk.isEmpty() -> return@Thread
                        else -> deframer.feed(chunk) { datagram ->
                            val peer = lastPeer
                            if (peer != null) {
                                runCatching {
                                    socket.send(DatagramPacket(datagram, datagram.size, peer))
                                }
                            }
                        }
                    }
                }
            } catch (error: Exception) {
                if (!closed.get()) {
                    debugLog("relay timing return path ended: ${error.message}")
                }
            }
        }.apply { isDaemon = true; name = "xcertplay-timing-fwd-in"; start() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket.close() }
        runCatching { stream.close() }
    }

    private companion object {
        private const val RECV_CHUNK_BYTES = 65_536
        private const val RECV_TIMEOUT_MILLIS = 1_000L
        private const val MAX_DATAGRAM_BYTES = 65_507
    }
}
