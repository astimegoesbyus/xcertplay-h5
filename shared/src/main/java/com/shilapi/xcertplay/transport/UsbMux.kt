package com.shilapi.xcertplay.transport

import java.io.Closeable
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

/**
 * Stream multiplexer over the single USB AOA bulk pipe shared with the Redmi
 * front-end (branch B). The pipe itself stays [UsbBtBridgeStream]; this layer
 * frames it so several logical streams can share it:
 *
 *   stream 0 — iAP2 control (byte-transparent, pre-established)
 *   stream 1 — mux control channel (AP info, discovery commands, port relay)
 *   stream 2+ — dynamically opened TCP/UDP relay streams (AirPlay data plane)
 *
 * Frame layout (integers big-endian): [streamId u16][type u8][length u32][payload]
 * Types: DATA(0), OPEN(1: payload [protocol u8][port u16]), CLOSE(2), UDP(3).
 * Streams 0 and 1 need no OPEN handshake. DATA frames are chunked to
 * [MAX_FRAME_PAYLOAD] so control frames are never stuck behind a huge write;
 * the writer also drains stream 0/1 frames before bulk-data streams.
 *
 * The Redmi bridge app implements the identical framing (UsbMuxLink there);
 * the two must be changed together.
 */
class UsbMux(
    private val raw: BlockingDuplexByteStream,
    private val onOpenRequest: (streamId: Int, protocol: Int, port: Int) -> Unit =
        { _, _, _ -> },
    private val onLog: (String) -> Unit = {},
) : Closeable {

    private val stateLock = Object()
    private var closed = false
    private var failure: IOException? = null

    private val streams = ConcurrentHashMap<Int, MuxStream>()

    private val writeLock = Object()
    private val highFrames = ArrayDeque<ByteArray>()
    private val lowFrames = ArrayDeque<ByteArray>()

    private val reader = Thread(::readLoop, "xcertplay-usb-mux-reader").apply {
        isDaemon = true
    }
    private val writer = Thread(::writeLoop, "xcertplay-usb-mux-writer").apply {
        isDaemon = true
    }

    init {
        reader.start()
        writer.start()
    }

    /** Returns the facade for [id], creating it on first use. */
    fun stream(id: Int): BlockingDuplexByteStream = streamFor(id)

    /**
     * Opens a dynamic relay stream toward [port] on the peer and returns its
     * facade. [protocol] is [PROTOCOL_TCP] or [PROTOCOL_UDP].
     */
    fun openStream(id: Int, protocol: Int, port: Int): BlockingDuplexByteStream {
        require(id >= FIRST_DYNAMIC_STREAM) { "dynamic streams start at $FIRST_DYNAMIC_STREAM" }
        val facade = streamFor(id)
        val payload = byteArrayOf(
            protocol.toByte(),
            ((port ushr 8) and 0xff).toByte(),
            (port and 0xff).toByte(),
        )
        enqueueFrame(frame(id, TYPE_OPEN, payload), highPriority = true)
        return facade
    }

    /** Sends one control-channel message (stream 1) verbatim. */
    fun sendControl(message: ByteArray) {
        streamFor(STREAM_CONTROL).send(message)
    }

    override fun close() {
        val firstClose = synchronized(stateLock) {
            if (closed) {
                false
            } else {
                closed = true
                stateLock.notifyAll()
                true
            }
        }
        if (!firstClose) return
        streams.values.forEach { it.onMuxClosed() }
        synchronized(writeLock) { writeLock.notifyAll() }
        runCatching { raw.close() }
    }

    internal fun streamFor(id: Int): MuxStream =
        streams.computeIfAbsent(id) { MuxStream(it) }

    internal fun enqueueDataFrame(streamId: Int, data: ByteArray, offset: Int, length: Int) {
        var remaining = length
        var position = offset
        while (remaining > 0) {
            val chunk = min(remaining, MAX_FRAME_PAYLOAD)
            val payload = data.copyOfRange(position, position + chunk)
            enqueueFrame(
                frame(streamId, TYPE_DATA, payload),
                highPriority = streamId <= STREAM_CONTROL,
            )
            position += chunk
            remaining -= chunk
        }
    }

    internal fun enqueueControlFrame(frameBytes: ByteArray, highPriority: Boolean) {
        enqueueFrame(frameBytes, highPriority)
    }

    private fun enqueueFrame(frameBytes: ByteArray, highPriority: Boolean) {
        synchronized(stateLock) {
            failure?.let { throw it }
            if (closed) throw IOException("USB mux is closed")
        }
        synchronized(writeLock) {
            if (highPriority) highFrames.addLast(frameBytes) else lowFrames.addLast(frameBytes)
            writeLock.notifyAll()
        }
    }

    private fun writeLoop() {
        while (true) {
            val next = synchronized(writeLock) {
                while (!isClosed() && highFrames.isEmpty() && lowFrames.isEmpty()) {
                    try {
                        writeLock.wait()
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
                if (isClosed() && highFrames.isEmpty() && lowFrames.isEmpty()) return
                when {
                    highFrames.isNotEmpty() -> highFrames.pollFirst()
                    lowFrames.isNotEmpty() -> lowFrames.pollFirst()
                    else -> return
                }
            } ?: return
            try {
                raw.send(next)
            } catch (io: IOException) {
                fail(io)
                return
            }
        }
    }

    private fun readLoop() {
        val pending = FrameBuffer()
        try {
            while (!isClosed()) {
                val chunk = raw.recv(READ_CHUNK_BYTES, READ_TIMEOUT_MILLIS)
                when {
                    chunk == null -> continue // timeout, re-check closed
                    chunk.isEmpty() -> {
                        // Clean EOF from the pipe.
                        onRemoteEof()
                        return
                    }
                    else -> {
                        pending.append(chunk)
                        val consumed = dispatchFrames(pending.data, pending.size)
                        pending.consume(consumed)
                    }
                }
            }
        } catch (io: IOException) {
            if (!isClosed()) fail(io)
        } catch (failure: Throwable) {
            if (!isClosed()) fail(IOException("USB mux reader failed", failure))
            if (failure is Error) throw failure
        }
    }

    /** Consumes every complete frame in [buffer] (first [available] bytes); returns bytes consumed. */
    private fun dispatchFrames(buffer: ByteArray, available: Int): Int {
        var offset = 0
        while (available - offset >= HEADER_BYTES) {
            val streamId = readU16Be(buffer, offset)
            val type = buffer[offset + 2].toInt() and 0xff
            val length = readU32Be(buffer, offset + 3)
            if (length < 0 || length > MAX_FRAME_PAYLOAD * 64) {
                fail(IOException("USB mux frame length out of range: $length"))
                return offset
            }
            if (available - offset < HEADER_BYTES + length) break
            val payloadStart = offset + HEADER_BYTES
            when (type) {
                TYPE_DATA -> streamFor(streamId).offer(
                    buffer.copyOfRange(payloadStart, payloadStart + length),
                )
                TYPE_OPEN -> {
                    if (length >= 3) {
                        val protocol = buffer[payloadStart].toInt() and 0xff
                        val port = readU16Be(buffer, payloadStart + 1)
                        streamFor(streamId)
                        onLog("usb mux OPEN stream=$streamId protocol=$protocol port=$port")
                        runCatching { onOpenRequest(streamId, protocol, port) }
                    }
                }
                TYPE_CLOSE -> streamFor(streamId).onPeerClosed()
                TYPE_UDP -> streamFor(streamId).offer(
                    buffer.copyOfRange(payloadStart, payloadStart + length),
                )
                else -> onLog("usb mux ignoring unknown frame type=$type stream=$streamId")
            }
            offset += HEADER_BYTES + length
        }
        return offset
    }

    private fun onRemoteEof() {
        streams.values.forEach { it.onPeerClosed() }
    }

    private fun fail(io: IOException) {
        val firstFailure = synchronized(stateLock) {
            if (failure == null) {
                failure = io
                stateLock.notifyAll()
                true
            } else {
                false
            }
        }
        if (firstFailure) {
            onLog("usb mux failed: ${io.message}")
            streams.values.forEach { it.onMuxFailed(io) }
            synchronized(writeLock) { writeLock.notifyAll() }
        }
    }

    private fun isClosed(): Boolean = synchronized(stateLock) { closed }

    internal fun muxFailure(): IOException? = synchronized(stateLock) { failure }

    internal fun isMuxClosed(): Boolean = isClosed()

    inner class MuxStream internal constructor(
        private val id: Int,
    ) : BlockingDuplexByteStream {
        private val lock = Object()
        private val pending = ArrayDeque<ByteArray>()
        private var pendingBytes = 0
        private var streamClosed = false
        private var peerEnded = false
        private var streamFailure: IOException? = null

        override fun send(data: ByteArray) {
            if (data.isEmpty()) return
            synchronized(lock) {
                streamFailure?.let { throw it }
                if (streamClosed) throw IOException("USB mux stream $id is closed")
            }
            enqueueDataFrame(id, data, 0, data.size)
        }

        override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
            require(maxBytes > 0) { "maxBytes must be positive" }
            require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }
            val deadlineNanos = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
            synchronized(lock) {
                while (true) {
                    takePendingLocked(maxBytes)?.let { return it }
                    streamFailure?.let { throw it }
                    if (peerEnded || streamClosed) return EMPTY
                    val remainingNanos = deadlineNanos - System.nanoTime()
                    if (remainingNanos <= 0) return null
                    try {
                        lock.wait(
                            remainingNanos / NANOS_PER_MILLISECOND,
                            (remainingNanos % NANOS_PER_MILLISECOND).toInt(),
                        )
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                }
            }
        }

        override fun close() {
            val firstClose = synchronized(lock) {
                if (streamClosed) {
                    false
                } else {
                    streamClosed = true
                    lock.notifyAll()
                    true
                }
            }
            if (!firstClose) return
            if (!isMuxClosed() && muxFailure() == null) {
                runCatching {
                    enqueueControlFrame(frame(id, TYPE_CLOSE, ByteArray(0)), highPriority = true)
                }
            }
        }

        internal fun offer(bytes: ByteArray) {
            if (bytes.isEmpty()) return
            synchronized(lock) {
                if (streamClosed || streamFailure != null) return
                if (pendingBytes + bytes.size > MAX_STREAM_PENDING_BYTES) {
                    streamFailure =
                        IOException("USB mux stream $id pending-data limit exceeded")
                    lock.notifyAll()
                    return
                }
                pending.addLast(bytes)
                pendingBytes += bytes.size
                lock.notifyAll()
            }
        }

        internal fun onPeerClosed() {
            synchronized(lock) {
                peerEnded = true
                lock.notifyAll()
            }
        }

        internal fun onMuxClosed() {
            synchronized(lock) {
                peerEnded = true
                lock.notifyAll()
            }
        }

        internal fun onMuxFailed(io: IOException) {
            synchronized(lock) {
                if (streamFailure == null) streamFailure = io
                lock.notifyAll()
            }
        }

        private fun takePendingLocked(maxBytes: Int): ByteArray? {
            val chunk = pending.pollFirst() ?: return null
            pendingBytes -= chunk.size
            if (chunk.size <= maxBytes) return chunk
            val head = chunk.copyOf(maxBytes)
            val tail = chunk.copyOfRange(maxBytes, chunk.size)
            pending.addFirst(tail)
            pendingBytes += tail.size
            return head
        }
    }

    /**
     * Growable byte queue for the reader: appends and header consumption do
     * not re-copy the whole backlog per chunk (the old `pending += chunk`
     * pattern was quadratic under video load).
     */
    private class FrameBuffer {
        var data: ByteArray = ByteArray(READ_CHUNK_BYTES * 2)
            private set
        var size: Int = 0
            private set

        fun append(chunk: ByteArray) {
            if (size + chunk.size > data.size) {
                var capacity = data.size * 2
                while (capacity < size + chunk.size) capacity *= 2
                data = data.copyOf(capacity)
            }
            chunk.copyInto(data, size)
            size += chunk.size
        }

        fun consume(count: Int) {
            if (count <= 0) return
            data.copyInto(data, 0, count, size)
            size -= count
        }
    }

    companion object {
        const val STREAM_IAP2 = 0
        const val STREAM_CONTROL = 1
        const val FIRST_DYNAMIC_STREAM = 2

        const val TYPE_DATA = 0
        const val TYPE_OPEN = 1
        const val TYPE_CLOSE = 2
        const val TYPE_UDP = 3

        const val PROTOCOL_TCP = 0
        const val PROTOCOL_UDP = 1
        /** Head-unit log pull: bridge opens a stream, HU pushes xcertplay.log, CLOSE = EOF. */
        const val PROTOCOL_LOG = 2

        private const val HEADER_BYTES = 7
        private const val MAX_FRAME_PAYLOAD = 16_384
        private const val MAX_STREAM_PENDING_BYTES = 1_048_576
        private const val READ_CHUNK_BYTES = 65_536
        private const val READ_TIMEOUT_MILLIS = 200L
        private const val NANOS_PER_MILLISECOND = 1_000_000L
        private val EMPTY = ByteArray(0)

        internal fun frame(streamId: Int, type: Int, payload: ByteArray): ByteArray {
            val out = ByteArray(HEADER_BYTES + payload.size)
            out[0] = ((streamId ushr 8) and 0xff).toByte()
            out[1] = (streamId and 0xff).toByte()
            out[2] = type.toByte()
            out[3] = ((payload.size ushr 24) and 0xff).toByte()
            out[4] = ((payload.size ushr 16) and 0xff).toByte()
            out[5] = ((payload.size ushr 8) and 0xff).toByte()
            out[6] = (payload.size and 0xff).toByte()
            payload.copyInto(out, HEADER_BYTES)
            return out
        }

        private fun readU16Be(source: ByteArray, offset: Int): Int =
            ((source[offset].toInt() and 0xff) shl 8) or
                (source[offset + 1].toInt() and 0xff)

        private fun readU32Be(source: ByteArray, offset: Int): Int =
            ((source[offset].toInt() and 0xff) shl 24) or
                ((source[offset + 1].toInt() and 0xff) shl 16) or
                ((source[offset + 2].toInt() and 0xff) shl 8) or
                (source[offset + 3].toInt() and 0xff)
    }
}
