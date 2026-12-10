package com.shilapi.xcertplay.network

import android.os.ParcelFileDescriptor
import android.util.Log
import com.shilapi.xcertplay.transport.EthernetIpv6Codec
import com.shilapi.xcertplay.transport.NcmUsbBridge
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

/**
 * Moves IPv6 packets between an Android VpnService tun and the iPhone NCM Ethernet link.
 *
 * NCM carries Ethernet frames while the tun is a layer-3 device, so this bridge strips and
 * restores the Ethernet II header. Link-local neighbor discovery stays in the Android kernel,
 * mirroring LIVI's reliance on the host kernel for NDP on its TAP interface.
 */
class Ipv6NcmBridge(
    private val ncm: NcmUsbBridge,
    private val tun: ParcelFileDescriptor,
    private val hostMac: ByteArray,
    private val onError: (Throwable) -> Unit,
) : Closeable {
    init {
        require(hostMac.size == EthernetIpv6Codec.MAC_BYTES) { "hostMac must be 6 bytes" }
    }

    @Volatile
    private var peerMac: ByteArray? = null
    private var loggedInbound = false
    private var loggedOutbound = false
    private var loggedWaitingForPeer = false
    private var inboundLogBudget = 16
    private var outboundLogBudget = 24
    private val running = AtomicBoolean(false)
    private lateinit var ncmToTunThread: Thread
    private lateinit var tunToNcmThread: Thread

    // Cumulative counters for the periodic stats line. Written by both pump
    // threads, read by the inbound thread when it logs; plain longs are fine
    // for diagnostics (a torn read only skews one stats line).
    private var statInFrames = 0L
    private var statInBytes = 0L
    private var statInDropped = 0L
    private var statOutPackets = 0L
    private var statOutBytes = 0L
    private var statOutDeferred = 0L
    private var statOutTruncatedSuspect = 0L
    private var statIcmp6Rs = 0L
    private var statIcmp6Ra = 0L
    private var statIcmp6Ns = 0L
    private var statIcmp6Na = 0L
    private var statIcmp6Other = 0L
    private var statMacChanges = 0L
    private var lastStatsLogMs = 0L

    fun start() {
        check(running.compareAndSet(false, true)) { "bridge is already started" }
        ncmToTunThread = Thread(::runNcmToTun, "ncm-ipv6-in").apply {
            isDaemon = true
            start()
        }
        tunToNcmThread = Thread(::runTunToNcm, "ncm-ipv6-out").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        ncm.close()
        tun.close()
        if (::ncmToTunThread.isInitialized) join(ncmToTunThread)
        if (::tunToNcmThread.isInitialized) join(tunToNcmThread)
        logStats("final")
    }

    private fun learnPeerMac(sourceMac: ByteArray) {
        if (!EthernetIpv6Codec.isUnicastMac(sourceMac)) return
        val current = peerMac
        if (current == null) {
            peerMac = sourceMac.copyOf()
            Log.i(TAG, "[bridge] peer MAC learned ${sourceMac.macString()}")
        } else if (!current.contentEquals(sourceMac)) {
            peerMac = sourceMac.copyOf()
            statMacChanges++
            Log.w(
                TAG,
                "[bridge] peer MAC changed ${current.macString()} -> ${sourceMac.macString()}",
            )
        }
    }

    private fun countIcmp6(ipv6: ByteArray, offset: Int, length: Int) {
        val (upperOffset, protocol) = EthernetIpv6Codec.upperLayer(ipv6, offset, length) ?: return
        if (protocol != 58 || upperOffset >= offset + length) return
        when (ipv6[upperOffset].toInt() and 0xff) {
            133 -> statIcmp6Rs++
            134 -> statIcmp6Ra++
            135 -> statIcmp6Ns++
            136 -> statIcmp6Na++
            else -> statIcmp6Other++
        }
    }

    private fun logStats(reason: String) {
        Log.i(
            TAG,
            "[bridge] stats $reason in=$statInFrames/${statInBytes}B drop=$statInDropped " +
                "out=$statOutPackets/${statOutBytes}B defer=$statOutDeferred " +
                "truncSuspect=$statOutTruncatedSuspect " +
                "icmp6[rs=$statIcmp6Rs ra=$statIcmp6Ra ns=$statIcmp6Ns na=$statIcmp6Na other=$statIcmp6Other] " +
                "peer=${peerMac?.macString() ?: "none"} macChanges=$statMacChanges",
        )
    }

    private fun maybeLogStats() {
        val now = System.currentTimeMillis()
        if (lastStatsLogMs == 0L) {
            lastStatsLogMs = now
            return
        }
        if (now - lastStatsLogMs >= STATS_INTERVAL_MILLIS) {
            lastStatsLogMs = now
            logStats("periodic")
        }
    }

    private fun runNcmToTun() {
        val output = FileOutputStream(tun.fileDescriptor)
        try {
            while (running.get()) {
                maybeLogStats()
                val frame = ncm.recv(READ_TIMEOUT_MILLIS) ?: continue
                val ipv6 = EthernetIpv6Codec.parseIpv6View(frame)
                if (ipv6 == null) {
                    statInDropped++
                    continue
                }
                statInFrames++
                statInBytes += ipv6.payloadLength
                countIcmp6(frame, ipv6.payloadOffset, ipv6.payloadLength)
                learnPeerMac(ipv6.sourceMac)
                if (!loggedInbound) {
                    loggedInbound = true
                    Log.i(
                        TAG,
                        "[bridge] ncm first inbound ipv6 bytes=${ipv6.payloadLength} " +
                            "peer=${ipv6.sourceMac.macString()}",
                    )
                }
                if (inboundLogBudget > 0) {
                    inboundLogBudget--
                    Log.i(TAG, "[bridge] ncm inbound ${frame.summary(ipv6.payloadOffset)}")
                }
                output.write(frame, ipv6.payloadOffset, ipv6.payloadLength)
            }
        } catch (error: IOException) {
            if (running.get()) onError(error)
        } catch (error: RuntimeException) {
            if (running.get()) onError(error)
        }
    }

    private fun runTunToNcm() {
        val input = FileInputStream(tun.fileDescriptor)
        val buffer = ByteArray(TUN_READ_BYTES)
        try {
            while (running.get()) {
                val length = input.read(buffer)
                if (length == -1) {
                    if (running.get()) onError(IOException("NCM IPv6 tunnel closed"))
                    return
                }
                // Android's TUN fd may transiently report a zero-byte read while its network is
                // being registered. It is neither EOF (-1) nor an IPv6 packet.
                if (length == 0) {
                    LockSupport.parkNanos(ZERO_READ_BACKOFF_NANOS)
                    continue
                }
                if (length == TUN_READ_BYTES) statOutTruncatedSuspect++
                val tunPacket = buffer.copyOf(length)
                val ipv6 = EthernetIpv6Codec.addNeighborAdvertisementTargetMac(tunPacket, hostMac)
                if (ipv6.size != tunPacket.size) {
                    Log.i(TAG, "[bridge] ncm added target-link-layer option to neighbor advertisement")
                }
                countIcmp6(ipv6, 0, ipv6.size)
                if (outboundLogBudget > 0) {
                    outboundLogBudget--
                    Log.i(TAG, "[bridge] ncm outbound ${ipv6.summary(0)}")
                }
                val multicastMac = EthernetIpv6Codec.multicastDestinationMac(ipv6)
                val mac = multicastMac ?: peerMac
                if (mac == null) {
                    statOutDeferred++
                    if (!loggedWaitingForPeer) {
                        loggedWaitingForPeer = true
                        Log.i(TAG, "[bridge] ncm deferred outbound unicast bytes=$length until peer MAC is learned")
                    }
                    continue
                }
                if (!loggedOutbound) {
                    loggedOutbound = true
                    Log.i(
                        TAG,
                        "[bridge] ncm first outbound ipv6 bytes=$length destination=${mac.macString()} multicast=${multicastMac != null}",
                    )
                }
                val frame = EthernetIpv6Codec.build(hostMac, mac, ipv6)
                ncm.send(frame, WRITE_TIMEOUT_MILLIS)
                statOutPackets++
                statOutBytes += ipv6.size
            }
        } catch (error: IOException) {
            if (running.get()) onError(error)
        } catch (error: RuntimeException) {
            if (running.get()) onError(error)
        }
    }

    private fun join(thread: Thread) {
        if (thread === Thread.currentThread()) return
        try {
            thread.join(JOIN_TIMEOUT_MILLIS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (thread.isAlive) thread.interrupt()
    }

    private fun ByteArray.macString(): String =
        joinToString(":") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun ByteArray.summary(offset: Int): String {
        val payloadBytes = size - offset
        if (payloadBytes < 40) return "truncated bytes=$payloadBytes"
        val source = InetAddress.getByAddress(copyOfRange(offset + 8, offset + 24)).hostAddress
        val destination = InetAddress.getByAddress(copyOfRange(offset + 24, offset + 40)).hostAddress
        val nextHeader = this[offset + 6].toInt() and 0xff
        val upper = EthernetIpv6Codec.upperLayer(this, offset, payloadBytes)
        val detail = if (upper == null) {
            " upper=malformed-chain"
        } else {
            val (upperOffset, protocol) = upper
            when {
                protocol == 6 && upperOffset + 4 <= size ->
                    " tcp=${u16(upperOffset)}->${u16(upperOffset + 2)}"
                protocol == 17 && upperOffset + 4 <= size ->
                    " udp=${u16(upperOffset)}->${u16(upperOffset + 2)}"
                protocol == 58 && upperOffset < size ->
                    " icmp6=${this[upperOffset].toInt() and 0xff}"
                else -> " proto=$protocol"
            }
        }
        return "bytes=$payloadBytes src=$source dst=$destination next=$nextHeader$detail"
    }

    private fun ByteArray.u16(offset: Int): Int =
        ((this[offset].toInt() and 0xff) shl 8) or (this[offset + 1].toInt() and 0xff)

    private companion object {
        const val TAG = "xcertplay-usb"
        const val READ_TIMEOUT_MILLIS = 1_000L
        const val WRITE_TIMEOUT_MILLIS = 2_000
        const val TUN_READ_BYTES = 4_096
        const val ZERO_READ_BACKOFF_NANOS = 1_000_000L
        const val JOIN_TIMEOUT_MILLIS = 2_000L
        const val STATS_INTERVAL_MILLIS = 10_000L
    }
}
