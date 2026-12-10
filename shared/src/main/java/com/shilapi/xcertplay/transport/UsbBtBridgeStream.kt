package com.shilapi.xcertplay.transport

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import java.io.IOException
import java.util.ArrayDeque
import kotlin.math.min

/**
 * A [BlockingDuplexByteStream] over USB bulk endpoints (Android Open Accessory mode).
 *
 * This bridges iAP2 bytes between the head unit and an external Bluetooth helper
 * (old Android phone) that forwards them to/from the iPhone's RFCOMM socket.
 *
 * Architecture:
 *   iPhone <--BT RFCOMM--> [Old Phone: byte forwarder] <--USB AOA--> [Head Unit: this stream]
 *
 * The iAP2 protocol runs unchanged on top; this stream is a drop-in replacement
 * for [BluetoothRfcommDuplexStream] when the head unit's BT stack cannot create
 * RFCOMM server sockets (Error -1 on H5 ROM).
 */
class UsbBtBridgeStream(
    private val connection: UsbDeviceConnection,
    private val bulkIn: UsbEndpoint,
    private val bulkOut: UsbEndpoint,
) : BlockingDuplexByteStream {
    private val lock = Object()
    private val sendLock = Object()
    private val pending = ArrayDeque<ByteArray>()
    private var pendingBytes = 0
    private var peerEnded = false
    private var closed = false
    private var failure: IOException? = null

    private val reader = Thread(::readLoop, "xcertplay-usb-bt-bridge-reader").apply {
        isDaemon = true
    }

    init {
        reader.start()
    }

    override fun send(data: ByteArray) {
        synchronized(sendLock) {
            synchronized(lock) {
                failure?.let { throw it }
                if (closed) throw IOException("USB BT bridge stream is closed")
            }
            var offset = 0
            try {
                while (offset < data.size) {
                    val chunkSize = min(data.size - offset, USB_BULK_CHUNK)
                    val sent = connection.bulkTransfer(
                        bulkOut,
                        data,
                        offset,
                        chunkSize,
                        USB_TRANSFER_TIMEOUT_MILLIS,
                    )
                    if (sent < 0) {
                        throw IOException("USB bulkOut transfer failed")
                    }
                    offset += sent
                }
            } catch (io: IOException) {
                fail(io)
                throw io
            }
        }
    }

    override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
        require(maxBytes > 0) { "maxBytes must be positive" }
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }

        val deadlineNanos = deadlineAfter(timeoutMillis)
        synchronized(lock) {
            while (true) {
                takePendingLocked(maxBytes)?.let { return it }
                failure?.let { throw it }
                if (peerEnded || closed) return EMPTY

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
            if (closed) {
                false
            } else {
                closed = true
                lock.notifyAll()
                true
            }
        }
        if (!firstClose) return

        try {
            reader.join(CLOSE_JOIN_MILLIS)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        runCatching { connection.close() }
    }

    private fun readLoop() {
        var readFailure: IOException? = null
        try {
            while (true) {
                val readSize = synchronized(lock) {
                    while (!closed && failure == null && pendingBytes >= MAX_PENDING_BYTES) {
                        lock.wait()
                    }
                    if (closed || failure != null) return
                    min(READ_CHUNK_BYTES, MAX_PENDING_BYTES - pendingBytes)
                }

                val buffer = ByteArray(readSize)
                val count = connection.bulkTransfer(
                    bulkIn,
                    buffer,
                    buffer.size,
                    USB_TRANSFER_TIMEOUT_MILLIS,
                )
                when {
                    count < 0 -> {
                        // Transfer failed or timed out; check if we're still open
                        synchronized(lock) {
                            if (closed) return
                        }
                        // Brief pause before retry to avoid hot loop
                        Thread.sleep(10)
                    }
                    count == 0 -> Unit // No data, continue
                    else -> synchronized(lock) {
                        if (closed) return
                        pending.addLast(if (count == buffer.size) buffer else buffer.copyOf(count))
                        pendingBytes += count
                        lock.notifyAll()
                    }
                }
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            if (!isClosed()) {
                readFailure = IOException("USB BT bridge reader was interrupted", interrupted)
            }
        } catch (io: IOException) {
            if (!isClosed()) readFailure = io
        } catch (failure: Throwable) {
            readFailure = IOException("USB BT bridge reader failed", failure)
            if (failure is Error) throw failure
        } finally {
            readFailure?.let(::fail)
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

    private fun fail(io: IOException) {
        synchronized(lock) {
            if (failure == null) failure = io
            lock.notifyAll()
        }
    }

    private fun isClosed(): Boolean = synchronized(lock) { closed }

    private fun deadlineAfter(timeoutMillis: Long): Long {
        val now = System.nanoTime()
        val delta = timeoutMillis * NANOS_PER_MILLISECOND
        return if (Long.MAX_VALUE - now < delta) Long.MAX_VALUE else now + delta
    }

    private companion object {
        private const val READ_CHUNK_BYTES = 8_192
        private const val MAX_PENDING_BYTES = 65_536
        private const val USB_BULK_CHUNK = 16_384
        private const val USB_TRANSFER_TIMEOUT_MILLIS = 1_000
        private const val CLOSE_JOIN_MILLIS = 1_000L
        private const val NANOS_PER_MILLISECOND = 1_000_000L
        private val EMPTY = ByteArray(0)
    }
}
