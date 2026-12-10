package com.shilapi.xcertplay.transport

import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline tests for [UsbMux] framing over an in-memory pipe pair. The mux is
 * the branch-B tunnel skeleton: stream 0 must carry iAP2 byte-transparently
 * while control/data streams interleave on the same USB pipe.
 */
class UsbMuxTest {

    /** Minimal in-memory [BlockingDuplexByteStream] with production semantics. */
    private class PipeEnd : BlockingDuplexByteStream {
        @Volatile var peer: PipeEnd? = null
        private val lock = Object()
        private val queue = ArrayDeque<ByteArray>()
        private var queuedBytes = 0
        @Volatile private var peerEnded = false
        @Volatile private var closedLocal = false

        override fun send(data: ByteArray) {
            if (closedLocal) throw IOException("pipe end is closed")
            val target = peer ?: throw IOException("pipe end has no peer")
            target.deliver(data.copyOf())
        }

        private fun deliver(bytes: ByteArray) {
            synchronized(lock) {
                queue.addLast(bytes)
                queuedBytes += bytes.size
                lock.notifyAll()
            }
        }

        override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
            val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
            synchronized(lock) {
                while (true) {
                    if (queue.isNotEmpty()) {
                        val head = queue.pollFirst()
                        queuedBytes -= head.size
                        if (head.size <= maxBytes) return head
                        queue.addFirst(head.copyOfRange(maxBytes, head.size))
                        queuedBytes += head.size - maxBytes
                        return head.copyOf(maxBytes)
                    }
                    if (peerEnded || closedLocal) return ByteArray(0)
                    val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                    if (remainingMs <= 0) return null
                    lock.wait(remainingMs)
                }
            }
        }

        override fun close() {
            closedLocal = true
            peer?.let { other ->
                synchronized(other.lock) {
                    other.peerEnded = true
                    other.lock.notifyAll()
                }
            }
            synchronized(lock) { lock.notifyAll() }
        }
    }

    private fun muxPair(
        onOpenB: (Int, Int, Int) -> Unit = { _, _, _ -> },
    ): Pair<UsbMux, UsbMux> {
        val endA = PipeEnd()
        val endB = PipeEnd()
        endA.peer = endB
        endB.peer = endA
        val muxA = UsbMux(endA)
        val muxB = UsbMux(endB, onOpenRequest = onOpenB)
        return muxA to muxB
    }

    private fun recvExactly(stream: BlockingDuplexByteStream, bytes: Int): ByteArray {
        val out = ByteArray(bytes)
        var filled = 0
        val deadline = System.currentTimeMillis() + 5_000
        while (filled < bytes) {
            val chunk = stream.recv(bytes - filled, 1_000)
            assertNotNull("timed out waiting for $bytes bytes (got $filled)", chunk)
            chunk!!
            assertTrue("unexpected EOF at $filled/$bytes", chunk.isNotEmpty())
            chunk.copyInto(out, filled)
            filled += chunk.size
            assertTrue("test deadline exceeded", System.currentTimeMillis() < deadline)
        }
        return out
    }

    @Test
    fun streamZeroRoundTripsBothWays() {
        val (muxA, muxB) = muxPair()
        val a0 = muxA.stream(UsbMux.STREAM_IAP2)
        val b0 = muxB.stream(UsbMux.STREAM_IAP2)

        a0.send("hello iap2".toByteArray())
        assertArrayEquals("hello iap2".toByteArray(), recvExactly(b0, 10))

        b0.send(byteArrayOf(0xFF.toByte(), 0x55, 0x02, 0x00))
        assertArrayEquals(
            byteArrayOf(0xFF.toByte(), 0x55, 0x02, 0x00),
            recvExactly(a0, 4),
        )
        muxA.close()
        muxB.close()
    }

    @Test
    fun interleavedStreamsStaySeparate() {
        val opened = CountDownLatch(1)
        var openedArgs: Triple<Int, Int, Int>? = null
        val (muxA, muxB) = muxPair { id, protocol, port ->
            openedArgs = Triple(id, protocol, port)
            opened.countDown()
        }
        val a0 = muxA.stream(UsbMux.STREAM_IAP2)
        val a1 = muxA.stream(UsbMux.STREAM_CONTROL)
        val aTcp = muxA.openStream(7, UsbMux.PROTOCOL_TCP, 7000)

        a0.send("iap2-bytes".toByteArray())
        a1.send("{\"ctrl\":1}".toByteArray())
        aTcp.send("airplay-data".toByteArray())
        a1.send("{\"ctrl\":2}".toByteArray())

        assertTrue("OPEN frame not delivered", opened.await(2, TimeUnit.SECONDS))
        assertEquals(Triple(7, UsbMux.PROTOCOL_TCP, 7000), openedArgs)
        assertArrayEquals("iap2-bytes".toByteArray(), recvExactly(muxB.stream(0), 10))
        assertArrayEquals("airplay-data".toByteArray(), recvExactly(muxB.stream(7), 12))
        val ctrl = recvExactly(muxB.stream(1), 20)
        assertEquals("{\"ctrl\":1}{\"ctrl\":2}", String(ctrl))
        muxA.close()
        muxB.close()
    }

    @Test
    fun largePayloadSurvivesChunking() {
        val (muxA, muxB) = muxPair()
        val payload = ByteArray(100_000) { (it % 251).toByte() }
        Thread { muxA.stream(0).send(payload) }.start()
        assertArrayEquals(payload, recvExactly(muxB.stream(0), payload.size))
        muxA.close()
        muxB.close()
    }

    @Test
    fun streamClosePropagatesEof() {
        val (muxA, muxB) = muxPair()
        val a0 = muxA.stream(0)
        val b0 = muxB.stream(0)
        a0.send("tail".toByteArray())
        a0.close()
        assertArrayEquals("tail".toByteArray(), recvExactly(b0, 4))
        val eof = b0.recv(16, 1_000)
        assertNotNull(eof)
        assertEquals(0, eof!!.size)
        muxA.close()
        muxB.close()
    }
}
