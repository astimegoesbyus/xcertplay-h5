package com.shilapi.xcertplay.network

import android.content.Context
import android.net.wifi.WifiManager
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

/**
 * What the raw responder advertises on the AP interface: the same AirPlay
 * service NSD registers (same name, port and TXT), so the iPhone can find
 * the receiver even when NSD never propagates on this interface.
 */
class RawMdnsAdvertisement(
    val serviceType: String,
    val instanceName: String,
    val port: Int,
    val hostName: String,
    val txtRecords: Map<String, String>,
) {
    val serviceDomain: String = "$serviceType.local"
    val instanceFqdn: String = "$instanceName.$serviceDomain"
}

/**
 * Minimal mDNS querier for the iPhone's `_carplay-ctrl._tcp` service, bound to
 * one specific local interface (the hotspot AP address).
 *
 * Android NSD (NsdManager) only watches networks the framework manages; on a
 * vendor-managed hotspot interface (this ROM runs its AP on eth4, invisible to
 * WifiManager/NSD) it never hears the phone. This class talks raw DNS-SD on
 * the interface itself: periodic PTR queries to 224.0.0.251:5353, parses
 * PTR/SRV/TXT/A records (including the additional section), and reports each
 * completed service instance exactly once.
 *
 * All callbacks run on the discovery thread; [onService] only fires once an
 * instance has both an SRV port and an IPv4 address.
 */
class RawMdnsDiscovery(
    context: Context,
    private val bindAddress: InetAddress,
    private val serviceType: String = DEFAULT_SERVICE_TYPE,
    private val advertisement: RawMdnsAdvertisement? = null,
    private val onLog: (String) -> Unit = {},
    private val onService: (
        serviceName: String,
        host: InetAddress,
        port: Int,
        attributes: Map<String, String>,
    ) -> Unit,
) : Closeable {

    private val appContext = context.applicationContext ?: context
    private val serviceDomain = "$serviceType.local"

    @Volatile
    private var closed = false
    private var socket: MulticastSocket? = null
    private var thread: Thread? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private val instances = ConcurrentHashMap.newKeySet<String>()
    private val srvByInstance = ConcurrentHashMap<String, SrvEntry>()
    private val txtByInstance = ConcurrentHashMap<String, Map<String, String>>()
    private val ipv4ByHost = ConcurrentHashMap<String, InetAddress>()
    private val cnameByHost = ConcurrentHashMap<String, String>()
    private val reported = ConcurrentHashMap.newKeySet<String>()
    private var answeredQueries = 0
    private var responsesSeen = 0
    private var sweepPrefixes: List<ByteArray> = emptyList()
    private var sweepPrefixIndex = 0
    private var sweepHostIndex = 1
    private var lastLoggedClients: Set<String> = emptySet()
    private var apInterfaceName: String? = null

    private data class SrvEntry(val port: Int, val target: String)

    fun start() {
        check(thread == null) { "RawMdnsDiscovery already started" }
        val networkInterface = try {
            NetworkInterface.getByInetAddress(bindAddress)
        } catch (error: Exception) {
            null
        }
        if (networkInterface == null) {
            onLog(
                "wireless bonjour raw: no network interface for " +
                    "${bindAddress.hostAddress}; raw mDNS unavailable",
            )
            return
        }
        socket = openSocket(networkInterface)
        apInterfaceName = networkInterface.name
        sweepPrefixes = sweepPrefixes()
        acquireMulticastLock()
        onLog(
            "wireless bonjour raw: querying $serviceDomain on " +
                "${bindAddress.hostAddress} (iface=${networkInterface.displayName}); " +
                "NSD stays enabled in parallel",
        )
        advertisement?.let { ad ->
            onLog(
                "wireless bonjour raw: advertising ${ad.serviceType} " +
                    "'${ad.instanceName}' at ${bindAddress.hostAddress}:${ad.port} " +
                    "host=${ad.hostName} (raw path; NSD registration runs in parallel)",
            )
        }
        thread = Thread(::runLoop, THREAD_NAME).apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        // Goodbye: withdraw the raw advertisement (TTL 0) before leaving.
        val sock = socket
        if (advertisement != null && sock != null) {
            runCatching { sendAnnouncement(sock, ttl = 0) }
        }
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        try {
            multicastLock?.let { lock -> if (lock.isHeld) lock.release() }
        } catch (_: Exception) {
        }
        multicastLock = null
        thread?.let { worker ->
            try {
                worker.join(JOIN_TIMEOUT_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        thread = null
    }

    private fun openSocket(networkInterface: NetworkInterface): MulticastSocket {
        val group = InetAddress.getByName(MDNS_GROUP)
        val bound = try {
            MulticastSocket(null as SocketAddress?).apply {
                reuseAddress = true
                bind(InetSocketAddress(bindAddress, MDNS_PORT))
                this.networkInterface = networkInterface
                joinGroup(InetSocketAddress(group, MDNS_PORT), networkInterface)
                soTimeout = RECEIVE_TIMEOUT_MILLIS
            }
        } catch (error: Exception) {
            onLog(
                "wireless bonjour raw: cannot bind " +
                    "${bindAddress.hostAddress}:$MDNS_PORT (${error.message}); " +
                    "falling back to an ephemeral port (unicast answers only)",
            )
            null
        }
        if (bound != null) return bound
        return MulticastSocket().apply {
            this.networkInterface = networkInterface
            soTimeout = RECEIVE_TIMEOUT_MILLIS
        }
    }

    private fun acquireMulticastLock() {
        try {
            val wifiManager =
                appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lock = wifiManager?.createMulticastLock(MULTICAST_LOCK_NAME)
            lock?.setReferenceCounted(false)
            lock?.acquire()
            multicastLock = lock
            onLog(
                "wireless bonjour raw: multicast lock " +
                    if (lock?.isHeld == true) "held" else "unavailable",
            )
        } catch (error: Exception) {
            onLog("wireless bonjour raw: multicast lock failed (${error.message})")
        }
    }

    private fun runLoop() {
        val sock = socket ?: return
        val buffer = ByteArray(RECEIVE_BUFFER_BYTES)
        var queriesSent = 0
        var answersSeen = 0
        var announcementsSent = 0
        while (!closed) {
            if (advertisement != null && announcementsSent < ANNOUNCEMENT_COUNT) {
                try {
                    sendAnnouncement(sock, ttl = MDNS_TTL_SECONDS)
                    announcementsSent++
                } catch (error: Exception) {
                    if (!closed) {
                        onLog("wireless bonjour raw: announce failed (${error.message})")
                    }
                }
            }
            try {
                sendRound(sock)
                queriesSent++
            } catch (error: Exception) {
                if (!closed) {
                    onLog("wireless bonjour raw: query send failed (${error.message})")
                }
            }
            val deadline = System.currentTimeMillis() + QUERY_INTERVAL_MILLIS
            while (!closed && System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    sock.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (error: Exception) {
                    if (closed) return
                    break
                }
                // Ignore our own multicast loopback (queries, announcements,
                // answers): it must never feed the discovery state machine.
                if (packet.address != null && packet.address == bindAddress) continue
                val parsed = MdnsWire.parsePacket(packet.data, packet.length)
                if (parsed.isResponse) {
                    if (parsed.records.isNotEmpty()) {
                        answersSeen++
                        responsesSeen++
                        if (responsesSeen <= RESPONSE_LOG_FIRST ||
                            responsesSeen % RESPONSE_LOG_EVERY == 0
                        ) {
                            onLog(
                                "wireless bonjour raw: rx mDNS response from " +
                                    "${packet.address?.hostAddress ?: "?"} " +
                                    "(${parsed.records.size} records)",
                            )
                        }
                        handleRecords(parsed.records)
                    }
                } else if (parsed.questions.isNotEmpty()) {
                    handleQuery(sock, parsed.questions, packet.address)
                }
            }
            if (answersSeen == 0 && queriesSent % HEARTBEAT_EVERY_QUERIES == 0) {
                onLog(
                    "wireless bonjour raw: still searching " +
                        "($queriesSent queries sent, no answers on " +
                        "${bindAddress.hostAddress} yet)",
                )
            }
        }
    }

    /** One send round: multicast query plus unicast queries to AP clients. */
    private fun sendRound(sock: MulticastSocket) {
        val questions = mutableListOf<Pair<String, Int>>()
        questions += serviceDomain to TYPE_PTR
        for (instance in instances) {
            if (instance.lowercase() in reported) continue
            if (!srvByInstance.containsKey(instance)) questions += instance to TYPE_SRV
            if (!txtByInstance.containsKey(instance)) questions += instance to TYPE_TXT
        }
        for (entry in srvByInstance.values) {
            if (!ipv4ByHost.containsKey(entry.target.lowercase())) {
                questions += entry.target to TYPE_A
            }
        }
        if (questions.isEmpty()) return
        val bytes = MdnsWire.queryPacket(questions.take(MAX_QUESTIONS_PER_PACKET))
        val packet = DatagramPacket(bytes, bytes.size)
        packet.address = InetAddress.getByName(MDNS_GROUP)
        packet.port = MDNS_PORT
        sock.send(packet)
        sendUnicastQueries(sock, bytes)
    }

    /**
     * Unicast fallback: on this vendor AP, client multicast never reaches the
     * head unit, so also ask each AP client directly at <ip>:5353. Client IPs
     * come from the ARP table; if that is empty, sweep the AP subnet in
     * slices. mDNS responders answer unicast queries, and the reply arrives
     * over plain unicast IP, which the AP does deliver.
     */
    private fun sendUnicastQueries(sock: MulticastSocket, bytes: ByteArray) {
        var targets = discoverApClients()
        if (targets.isEmpty() && reported.isEmpty() && sweepPrefixes.isNotEmpty()) {
            // Nothing learned yet: sweep the candidate subnets slice by slice.
            val prefix = sweepPrefixes[sweepPrefixIndex % sweepPrefixes.size]
            val self = bindAddress.address
            val slice = mutableListOf<InetAddress>()
            var scanned = 0
            while (scanned < SWEEP_SLICE_SIZE && sweepHostIndex <= 254) {
                val hostBytes = byteArrayOf(prefix[0], prefix[1], prefix[2], sweepHostIndex.toByte())
                sweepHostIndex++
                if (self.size == 4 && hostBytes.contentEquals(self)) continue
                try {
                    slice += InetAddress.getByAddress(hostBytes)
                } catch (_: Exception) {
                }
                scanned++
            }
            if (sweepHostIndex > 254) {
                sweepHostIndex = 1
                sweepPrefixIndex++
            }
            if (slice.isNotEmpty()) {
                onLog(
                    "wireless bonjour raw: ARP empty — sweeping " +
                        "${prefix[0].toInt() and 0xFF}.${prefix[1].toInt() and 0xFF}." +
                        "${prefix[2].toInt() and 0xFF}.0/24 unicast " +
                        "(${slice.size} hosts this round)",
                )
            }
            targets = slice
        }
        val targetNames = targets.mapNotNull { it.hostAddress }.toSet()
        if (targetNames != lastLoggedClients && targets.isNotEmpty()) {
            lastLoggedClients = targetNames
            onLog(
                "wireless bonjour raw: querying AP client(s) unicast: " +
                    targetNames.joinToString(", "),
            )
        }
        for (target in targets) {
            try {
                val packet = DatagramPacket(bytes, bytes.size, target, MDNS_PORT)
                sock.send(packet)
            } catch (_: Exception) {
                // A dead client address must not break the round.
            }
        }
    }

    /**
     * Subnets to sweep unicast when ARP teaches us nothing: the bind
     * address's own /24, plus this car's manual-hotspot client subnet
     * (192.168.225.0/24, verified from the iPhone's lease 2026-10-09 — the
     * AP gateway 192.168.225.1 is not owned by the head unit, so hotspot
     * clients never show up in its ARP table or interface addresses).
     */
    private fun sweepPrefixes(): List<ByteArray> {
        val prefixes = mutableListOf<ByteArray>()
        val bindBytes = bindAddress.address
        if (bindBytes.size == 4) {
            prefixes += byteArrayOf(bindBytes[0], bindBytes[1], bindBytes[2])
        }
        val fallback = byteArrayOf(192.toByte(), 168.toByte(), 225.toByte())
        if (prefixes.none { it.contentEquals(fallback) }) {
            prefixes += fallback
        }
        return prefixes
    }

    /** IPv4 clients of this AP, from /proc/net/arp (same interface + subnet). */
    private fun discoverApClients(): List<InetAddress> {
        val lines = try {
            java.io.File("/proc/net/arp").readLines()
        } catch (error: Exception) {
            return emptyList()
        }
        val bindBytes = bindAddress.address
        if (bindBytes.size != 4) return emptyList()
        val result = mutableListOf<InetAddress>()
        for (line in lines.drop(1)) {
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 6) continue
            val flags = parts[2].toIntOrNull(16) ?: continue
            if (flags and ARP_FLAG_COMPLETE == 0) continue
            val device = parts[5]
            if (apInterfaceName != null && device != apInterfaceName) continue
            val address = try {
                InetAddress.getByName(parts[0])
            } catch (error: Exception) {
                null
            } ?: continue
            if (address !is Inet4Address) continue
            if (address == bindAddress) continue
            // No same-subnet filter: hotspot clients can live on a different
            // subnet than the interface address we bound to (e.g. clients on
            // 192.168.225.0/24 while the interface also carries 172.20.4.3).
            // An ARP entry on this interface is an L2 neighbor either way.
            result += address
        }
        return result
    }

    private fun handleRecords(records: List<MdnsRecord>) {
        var relevant = false
        for (record in records) {
            when (record.type) {
                TYPE_PTR -> {
                    val target = record.textValue ?: continue
                    if (record.name.equals(serviceDomain, ignoreCase = true)) {
                        instances += target
                        relevant = true
                    }
                }
                TYPE_SRV -> {
                    val target = record.srvTarget ?: continue
                    // Only track control-service instances: our own _airplay
                    // SRV can loop back despite the sender check.
                    if (record.srvPort in 1..65535 &&
                        record.name.endsWith(".$serviceDomain", ignoreCase = true)
                    ) {
                        srvByInstance[record.name] = SrvEntry(record.srvPort, target)
                        instances += record.name
                        relevant = true
                    }
                }
                TYPE_TXT -> {
                    if (record.name.endsWith(".$serviceDomain", ignoreCase = true)) {
                        txtByInstance[record.name] = record.txt
                        relevant = true
                    }
                }
                TYPE_A -> {
                    val address = record.address
                    if (address is Inet4Address) {
                        ipv4ByHost[record.name.lowercase()] = address
                        relevant = true
                    }
                }
                TYPE_CNAME -> {
                    val target = record.textValue ?: continue
                    cnameByHost[record.name.lowercase()] = target.lowercase()
                    relevant = true
                }
                else -> Unit
            }
        }
        if (relevant) checkCompletions()
    }

    /**
     * Raw advertisement responder: answer _airplay._tcp questions arriving on
     * the AP interface. Every answered query is logged (throttled) — together
     * with the NSD registration line this shows which advertising path the
     * iPhone actually used.
     */
    private fun handleQuery(
        sock: MulticastSocket,
        questions: List<MdnsQuestion>,
        from: InetAddress?,
    ) {
        val ad = advertisement ?: return
        val answers = mutableListOf<OutgoingRecord>()
        val additionals = mutableListOf<OutgoingRecord>()
        var matchedType = -1
        for (question in questions) {
            val wantsAny = question.type == TYPE_ANY
            when {
                question.name.equals(ad.serviceDomain, ignoreCase = true) &&
                    (wantsAny || question.type == TYPE_PTR) -> {
                    answers += MdnsWire.ptrRecord(
                        ad.serviceDomain, ad.instanceFqdn, MDNS_TTL_SECONDS,
                    )
                    matchedType = question.type
                }
                question.name.equals(ad.instanceFqdn, ignoreCase = true) &&
                    (wantsAny || question.type == TYPE_SRV) -> {
                    answers += MdnsWire.srvRecord(
                        ad.instanceFqdn, ad.port, ad.hostName, MDNS_TTL_SECONDS,
                    )
                    matchedType = question.type
                }
                question.name.equals(ad.instanceFqdn, ignoreCase = true) &&
                    (wantsAny || question.type == TYPE_TXT) -> {
                    answers += MdnsWire.txtRecord(
                        ad.instanceFqdn, ad.txtRecords, MDNS_TTL_SECONDS,
                    )
                    matchedType = question.type
                }
                question.name.equals(ad.hostName, ignoreCase = true) &&
                    (wantsAny || question.type == TYPE_A) -> {
                    val ipv4 = bindAddress as? Inet4Address ?: return
                    answers += MdnsWire.aRecord(ad.hostName, ipv4, MDNS_TTL_SECONDS)
                    matchedType = question.type
                }
            }
        }
        if (answers.isEmpty()) return
        // Additional section: the rest of our record set, so one answer
        // usually completes the phone's resolution chain.
        val answerKeys = answers.map { it.name.lowercase() to it.type }.toSet()
        for (record in advertisementRecords(MDNS_TTL_SECONDS)) {
            if ((record.name.lowercase() to record.type) !in answerKeys) {
                additionals += record
            }
        }
        try {
            val bytes = MdnsWire.responsePacket(answers, additionals)
            val packet = DatagramPacket(bytes, bytes.size)
            packet.address = InetAddress.getByName(MDNS_GROUP)
            packet.port = MDNS_PORT
            sock.send(packet)
            answeredQueries++
            if (answeredQueries <= ANSWER_LOG_FIRST ||
                answeredQueries % ANSWER_LOG_EVERY == 0
            ) {
                onLog(
                    "wireless bonjour raw: answered _airplay query " +
                        "(type=$matchedType) from ${from?.hostAddress ?: "?"} " +
                        "— raw advertising path is being used by the phone",
                )
            }
        } catch (error: Exception) {
            if (!closed) {
                onLog("wireless bonjour raw: answer send failed (${error.message})")
            }
        }
    }

    private fun advertisementRecords(ttl: Int): List<OutgoingRecord> {
        val ad = advertisement ?: return emptyList()
        val ipv4 = bindAddress as? Inet4Address ?: return emptyList()
        return listOf(
            MdnsWire.ptrRecord(ad.serviceDomain, ad.instanceFqdn, ttl),
            MdnsWire.srvRecord(ad.instanceFqdn, ad.port, ad.hostName, ttl),
            MdnsWire.txtRecord(ad.instanceFqdn, ad.txtRecords, ttl),
            MdnsWire.aRecord(ad.hostName, ipv4, ttl),
        )
    }

    private fun sendAnnouncement(sock: MulticastSocket, ttl: Int) {
        val records = advertisementRecords(ttl)
        if (records.isEmpty()) return
        val bytes = MdnsWire.responsePacket(records, emptyList())
        val packet = DatagramPacket(bytes, bytes.size)
        packet.address = InetAddress.getByName(MDNS_GROUP)
        packet.port = MDNS_PORT
        sock.send(packet)
    }

    private fun checkCompletions() {
        for (instance in instances) {
            val key = instance.lowercase()
            if (key in reported) continue
            val srv = srvByInstance[instance] ?: srvByInstance.entries
                .firstOrNull { it.key.equals(instance, ignoreCase = true) }?.value
                ?: continue
            val host = resolveIpv4(srv.target) ?: continue
            reported += key
            val attributes = txtByInstance[instance]
                ?: txtByInstance.entries
                    .firstOrNull { it.key.equals(instance, ignoreCase = true) }?.value
                ?: emptyMap()
            val displayName = instance.removeSuffix(".$serviceDomain")
                .ifBlank { instance }
            onLog(
                "wireless bonjour raw: found $displayName at " +
                    "${host.hostAddress}:${srv.port} id=${attributes["id"] ?: "?"}",
            )
            try {
                onService(displayName, host, srv.port, attributes)
            } catch (error: Exception) {
                onLog("wireless bonjour raw: service callback failed (${error.message})")
            }
        }
    }

    private fun resolveIpv4(hostName: String): InetAddress? {
        val direct = ipv4ByHost[hostName.lowercase()]
        if (direct != null) return direct
        val cname = cnameByHost[hostName.lowercase()] ?: return null
        return ipv4ByHost[cname]
    }

    private companion object {
        const val THREAD_NAME = "carplay-bonjour-raw"
        const val MULTICAST_LOCK_NAME = "xcertplay-raw-mdns"
        const val DEFAULT_SERVICE_TYPE = "_carplay-ctrl._tcp"
        const val MDNS_GROUP = "224.0.0.251"
        const val MDNS_PORT = 5353
        const val QUERY_INTERVAL_MILLIS = 2_000L
        const val RECEIVE_TIMEOUT_MILLIS = 500
        const val JOIN_TIMEOUT_MILLIS = 1_500L
        const val RECEIVE_BUFFER_BYTES = 8192
        const val HEARTBEAT_EVERY_QUERIES = 15
        const val MAX_QUESTIONS_PER_PACKET = 10
        const val MDNS_TTL_SECONDS = 120
        const val ANNOUNCEMENT_COUNT = 3
        const val ANSWER_LOG_FIRST = 5
        const val ANSWER_LOG_EVERY = 20
        const val RESPONSE_LOG_FIRST = 10
        const val RESPONSE_LOG_EVERY = 20
        const val SWEEP_SLICE_SIZE = 32
        const val ARP_FLAG_COMPLETE = 0x2
        const val TYPE_A = 1
        const val TYPE_CNAME = 5
        const val TYPE_PTR = 12
        const val TYPE_TXT = 16
        const val TYPE_SRV = 33
        const val TYPE_ANY = 255
    }
}

/** One parsed DNS record; only the fields relevant to DNS-SD discovery are decoded. */
internal class MdnsRecord(
    val name: String,
    val type: Int,
    /** PTR/CNAME target name. */
    val textValue: String?,
    val srvPort: Int,
    val srvTarget: String?,
    val address: InetAddress?,
    val txt: Map<String, String>,
)

/** One DNS question (name + type) from a query packet. */
internal class MdnsQuestion(
    val name: String,
    val type: Int,
)

/** A parsed DNS packet: header kind, questions and all resource records. */
internal class MdnsPacket(
    val isResponse: Boolean,
    val questions: List<MdnsQuestion>,
    val records: List<MdnsRecord>,
)

/** One resource record to put on the wire (names are written uncompressed). */
internal class OutgoingRecord(
    val name: String,
    val type: Int,
    val cacheFlush: Boolean,
    val ttlSeconds: Int,
    val rdata: ByteArray,
)

/** Minimal DNS wire codec for mDNS queries and responses (RFC 6762/1035). */
internal object MdnsWire {
    private const val TYPE_A = 1
    private const val TYPE_CNAME = 5
    private const val TYPE_PTR = 12
    private const val TYPE_TXT = 16
    private const val TYPE_SRV = 33
    private const val TYPE_AAAA = 28
    private const val CLASS_IN = 0x0001
    private const val CLASS_QU_UNICAST = 0x8000
    private const val CACHE_FLUSH = 0x8000
    private const val MAX_NAME_JUMPS = 32

    fun queryPacket(questions: List<Pair<String, Int>>): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(value: Int) {
            out.write((value shr 8) and 0xFF)
            out.write(value and 0xFF)
        }
        u16(0) // transaction id (mDNS uses 0)
        u16(0) // flags: standard query
        u16(questions.size)
        u16(0)
        u16(0)
        u16(0)
        for ((name, type) in questions) {
            writeName(out, name)
            u16(type)
            // QU bit: ask the responder to answer unicast to our source port.
            u16(CLASS_QU_UNICAST or CLASS_IN)
        }
        return out.toByteArray()
    }

    private fun writeName(out: ByteArrayOutputStream, name: String) {
        for (label in name.trimEnd('.').split('.')) {
            if (label.isEmpty()) continue
            val bytes = label.toByteArray(Charsets.UTF_8)
            out.write(bytes.size and 0xFF)
            out.write(bytes)
        }
        out.write(0)
    }

    fun parse(data: ByteArray, length: Int): List<MdnsRecord> =
        parsePacket(data, length).records

    fun parsePacket(data: ByteArray, length: Int): MdnsPacket {
        if (length < 12) return MdnsPacket(false, emptyList(), emptyList())
        fun u16(offset: Int): Int =
            ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
        val isResponse = data[2].toInt() and 0x80 != 0
        val questionCount = u16(4)
        val recordCount = u16(6) + u16(8) + u16(10)
        var offset = 12
        val questions = mutableListOf<MdnsQuestion>()
        repeat(questionCount) {
            val (name, next) = readName(data, offset, length)
                ?: return MdnsPacket(isResponse, questions, emptyList())
            offset = next
            if (offset + 4 > length) return MdnsPacket(isResponse, questions, emptyList())
            questions += MdnsQuestion(name, u16(offset))
            offset += 4
        }
        val records = mutableListOf<MdnsRecord>()
        repeat(recordCount) {
            val (name, afterName) = readName(data, offset, length)
                ?: return MdnsPacket(isResponse, questions, records)
            offset = afterName
            if (offset + 10 > length) return MdnsPacket(isResponse, questions, records)
            val type = u16(offset)
            val rdataLength = u16(offset + 8)
            val rdataStart = offset + 10
            if (rdataStart + rdataLength > length) {
                return MdnsPacket(isResponse, questions, records)
            }
            records += decodeRecord(data, name, type, rdataStart, rdataLength, length)
            offset = rdataStart + rdataLength
        }
        return MdnsPacket(isResponse, questions, records)
    }

    private fun decodeRecord(
        data: ByteArray,
        name: String,
        type: Int,
        rdataStart: Int,
        rdataLength: Int,
        packetLength: Int,
    ): MdnsRecord {
        fun u16(offset: Int): Int =
            ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
        return when (type) {
            TYPE_PTR, TYPE_CNAME -> MdnsRecord(
                name = name,
                type = type,
                textValue = readName(data, rdataStart, packetLength)?.first,
                srvPort = 0,
                srvTarget = null,
                address = null,
                txt = emptyMap(),
            )
            TYPE_SRV -> {
                val target = if (rdataLength >= 7) {
                    readName(data, rdataStart + 6, packetLength)?.first
                } else {
                    null
                }
                MdnsRecord(
                    name = name,
                    type = type,
                    textValue = null,
                    srvPort = if (rdataLength >= 6) u16(rdataStart + 4) else 0,
                    srvTarget = target,
                    address = null,
                    txt = emptyMap(),
                )
            }
            TYPE_TXT -> MdnsRecord(
                name = name,
                type = type,
                textValue = null,
                srvPort = 0,
                srvTarget = null,
                address = null,
                txt = parseTxt(data, rdataStart, rdataStart + rdataLength),
            )
            TYPE_A -> MdnsRecord(
                name = name,
                type = type,
                textValue = null,
                srvPort = 0,
                srvTarget = null,
                address = if (rdataLength == 4) {
                    try {
                        InetAddress.getByAddress(data.copyOfRange(rdataStart, rdataStart + 4))
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                },
                txt = emptyMap(),
            )
            TYPE_AAAA -> MdnsRecord(
                name = name,
                type = type,
                textValue = null,
                srvPort = 0,
                srvTarget = null,
                address = if (rdataLength == 16) {
                    try {
                        InetAddress.getByAddress(data.copyOfRange(rdataStart, rdataStart + 16))
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                },
                txt = emptyMap(),
            )
            else -> MdnsRecord(
                name = name,
                type = type,
                textValue = null,
                srvPort = 0,
                srvTarget = null,
                address = null,
                txt = emptyMap(),
            )
        }
    }

    fun ptrRecord(name: String, target: String, ttlSeconds: Int): OutgoingRecord {
        val out = ByteArrayOutputStream()
        writeName(out, target)
        return OutgoingRecord(name, TYPE_PTR, false, ttlSeconds, out.toByteArray())
    }

    fun srvRecord(name: String, port: Int, target: String, ttlSeconds: Int): OutgoingRecord {
        val out = ByteArrayOutputStream()
        fun u16(value: Int) {
            out.write((value shr 8) and 0xFF)
            out.write(value and 0xFF)
        }
        u16(0) // priority
        u16(0) // weight
        u16(port)
        writeName(out, target)
        return OutgoingRecord(name, TYPE_SRV, true, ttlSeconds, out.toByteArray())
    }

    fun txtRecord(name: String, entries: Map<String, String>, ttlSeconds: Int): OutgoingRecord {
        val out = ByteArrayOutputStream()
        for ((key, value) in entries) {
            val bytes = "$key=$value".toByteArray(Charsets.UTF_8)
            out.write(bytes.size and 0xFF)
            out.write(bytes)
        }
        if (entries.isEmpty()) out.write(0)
        return OutgoingRecord(name, TYPE_TXT, true, ttlSeconds, out.toByteArray())
    }

    fun aRecord(name: String, address: Inet4Address, ttlSeconds: Int): OutgoingRecord =
        OutgoingRecord(name, TYPE_A, true, ttlSeconds, address.address)

    fun responsePacket(
        answers: List<OutgoingRecord>,
        additionals: List<OutgoingRecord>,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(value: Int) {
            out.write((value shr 8) and 0xFF)
            out.write(value and 0xFF)
        }
        fun u32(value: Int) {
            out.write((value shr 24) and 0xFF)
            out.write((value shr 16) and 0xFF)
            out.write((value shr 8) and 0xFF)
            out.write(value and 0xFF)
        }
        fun writeRecord(record: OutgoingRecord) {
            writeName(out, record.name)
            u16(record.type)
            u16(CLASS_IN or (if (record.cacheFlush) CACHE_FLUSH else 0))
            u32(record.ttlSeconds)
            u16(record.rdata.size)
            out.write(record.rdata)
        }
        u16(0) // id
        u16(0x8400) // QR=1, AA=1
        u16(0) // questions
        u16(answers.size)
        u16(0) // authorities
        u16(additionals.size)
        answers.forEach(::writeRecord)
        additionals.forEach(::writeRecord)
        return out.toByteArray()
    }

    private fun parseTxt(data: ByteArray, start: Int, end: Int): Map<String, String> {
        val result = linkedMapOf<String, String>()
        var offset = start
        while (offset < end) {
            val size = data[offset].toInt() and 0xFF
            offset++
            if (size == 0 || offset + size > end) break
            val entry = String(data, offset, size, Charsets.UTF_8)
            offset += size
            val separator = entry.indexOf('=')
            if (separator >= 0) {
                result[entry.substring(0, separator).lowercase()] =
                    entry.substring(separator + 1)
            } else if (entry.isNotBlank()) {
                result[entry.lowercase()] = ""
            }
        }
        return result
    }

    /**
     * Reads a (possibly compressed) DNS name. Returns the dotted name and the
     * offset just past it in the original stream position.
     */
    private fun readName(data: ByteArray, start: Int, limit: Int): Pair<String, Int>? {
        val labels = mutableListOf<String>()
        var offset = start
        var next = -1
        var jumps = 0
        while (true) {
            if (offset < 0 || offset >= limit) return null
            val length = data[offset].toInt() and 0xFF
            when {
                length == 0 -> {
                    if (next < 0) next = offset + 1
                    break
                }
                length and 0xC0 == 0xC0 -> {
                    if (offset + 1 >= limit) return null
                    val pointer = ((length and 0x3F) shl 8) or
                        (data[offset + 1].toInt() and 0xFF)
                    if (next < 0) next = offset + 2
                    offset = pointer
                    if (++jumps > MAX_NAME_JUMPS) return null
                }
                length and 0xC0 != 0 -> return null
                else -> {
                    val end = offset + 1 + length
                    if (end > limit) return null
                    labels += String(data, offset + 1, length, Charsets.UTF_8)
                    offset = end
                }
            }
        }
        return labels.joinToString(".") to next
    }
}
