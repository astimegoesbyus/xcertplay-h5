package com.shilapi.xcertplay.network

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline tests for the hand-rolled mDNS wire codec in [MdnsWire] — the code
 * under the raw discovery + responder path that now has to work on the H5's
 * vendor-managed eth4 hotspot, where there is no adb/logcat and field
 * iteration is slow. The packets are synthetic but follow RFC 1035/6762
 * (including compression pointers), the same shapes iOS emits.
 */
class RawMdnsDiscoveryTest {

    private class PacketBuilder {
        private val out = ByteArrayOutputStream()
        fun u8(v: Int) = out.write(v and 0xFF)
        fun u16(v: Int) { u8(v shr 8); u8(v) }
        fun u32(v: Int) { u16(v shr 16); u16(v) }
        fun bytes(b: ByteArray) = out.write(b)
        fun name(name: String) {
            for (label in name.trimEnd('.').split('.')) {
                if (label.isEmpty()) continue
                val b = label.toByteArray(Charsets.UTF_8)
                u8(b.size); bytes(b)
            }
            u8(0)
        }
        fun pointer(offset: Int) = u16(0xC000 or offset)
        fun position() = out.size()
        fun build() = out.toByteArray()
    }

    /** First offset of a full name we will compress against later. */
    private class Layout(val headerEnd: Int, val ptrNameOffset: Int, val ptrTargetOffset: Int, val srvNameOffset: Int)

    private fun iphoneResponsePacket(): Pair<ByteArray, Layout> {
        val b = PacketBuilder()
        // header: id=0, flags QR|AA, qd=0, an=4, ns=0, ar=1
        b.u16(0); b.u16(0x8400); b.u16(0); b.u16(4); b.u16(0); b.u16(1)
        val headerEnd = b.position() // 12
        // 1) PTR _carplay-ctrl._tcp.local -> "iPhone._carplay-ctrl._tcp.local"
        val ptrNameOffset = b.position()
        b.name("_carplay-ctrl._tcp.local")
        b.u16(12); b.u16(0x8001); b.u32(120)
        // rdata: label "iPhone" + pointer back to ptr name
        b.u16(1 + 6 + 2)
        val ptrTargetOffset = b.position()
        b.u8(6); b.bytes("iPhone".toByteArray(Charsets.UTF_8)); b.pointer(ptrNameOffset)
        // 2) SRV <instance> -> myiphone.local:49765 ; name = pointer to PTR target
        val srvNameOffset = b.position()
        b.pointer(ptrTargetOffset)
        b.u16(33); b.u16(0x8001); b.u32(120)
        b.u16(6 + 16)
        b.u16(0); b.u16(0); b.u16(49765); b.name("myiphone.local")
        // 3) TXT <instance> id=... ; name = pointer to SRV name target chain
        b.pointer(ptrTargetOffset)
        b.u16(16); b.u16(0x8001); b.u32(120)
        val txt = listOf("id=52:44:8E:11:22:33", "model=iPhone17,1")
        val txtBytes = ByteArrayOutputStream().apply {
            txt.forEach { e -> val eb = e.toByteArray(Charsets.UTF_8); write(eb.size); write(eb) }
        }.toByteArray()
        b.u16(txtBytes.size); b.bytes(txtBytes)
        // 4) A myiphone.local -> 172.20.4.2
        b.name("myiphone.local")
        b.u16(1); b.u16(0x8001); b.u32(120); b.u16(4); b.bytes(byteArrayOf(172.toByte(), 20, 4, 2))
        // 5) additional: AAAA myiphone.local (parser must decode, discovery layer ignores non-v4)
        b.name("myiphone.local")
        b.u16(28); b.u16(0x8001); b.u32(120); b.u16(16)
        // fe80::1
        val v6 = ByteArray(16); v6[0] = 0xFE.toByte(); v6[1] = 0x80.toByte(); v6[15] = 1
        b.bytes(v6)
        return b.build() to Layout(headerEnd, ptrNameOffset, ptrTargetOffset, srvNameOffset)
    }

    @Test
    fun parsesIosStyleResponseWithCompression() {
        val (packet, _) = iphoneResponsePacket()
        val parsed = MdnsWire.parsePacket(packet, packet.size)
        assertTrue(parsed.isResponse)
        assertEquals(5, parsed.records.size)
        val byType = parsed.records.groupBy { it.type }
        val ptr = byType[12]?.single()
        assertNotNull(ptr)
        assertEquals("_carplay-ctrl._tcp.local", ptr!!.name)
        assertEquals("iPhone._carplay-ctrl._tcp.local", ptr.textValue)
        val srv = byType[33]?.single()
        assertNotNull(srv)
        assertEquals("iPhone._carplay-ctrl._tcp.local", srv!!.name)
        assertEquals(49765, srv.srvPort)
        assertEquals("myiphone.local", srv.srvTarget)
        val txt = byType[16]?.single()
        assertNotNull(txt)
        assertEquals("iPhone._carplay-ctrl._tcp.local", txt!!.name)
        assertEquals("52:44:8E:11:22:33", txt.txt["id"])
        assertEquals("iPhone17,1", txt.txt["model"])
        val a = byType[1]?.single()
        assertNotNull(a)
        assertEquals("172.20.4.2", a!!.address?.hostAddress)
        val aaaa = byType[28]?.single()
        assertNotNull(aaaa)
        assertTrue(aaaa!!.address is InetAddress)
    }

    @Test
    fun responsePacketRoundTripsThroughParser() {
        val instance = "CarPlay Ultra._airplay._tcp.local"
        val records = listOf(
            MdnsWire.ptrRecord("_airplay._tcp.local", instance, 120),
            MdnsWire.srvRecord(instance, 7000, "carplay-ultra.local", 120),
            MdnsWire.txtRecord(
                instance,
                linkedMapOf("deviceid" to "02:00:00:00:00:02", "features" to "0x44540380,0x61"),
                120,
            ),
            MdnsWire.aRecord(
                "carplay-ultra.local",
                InetAddress.getByName("172.20.4.3") as java.net.Inet4Address,
                120,
            ),
        )
        val bytes = MdnsWire.responsePacket(records, emptyList())
        val parsed = MdnsWire.parsePacket(bytes, bytes.size)
        assertTrue(parsed.isResponse)
        assertEquals(4, parsed.records.size)
        assertEquals(
            instance,
            parsed.records.single { it.type == 12 }.textValue,
        )
        assertEquals(7000, parsed.records.single { it.type == 33 }.srvPort)
        assertEquals(
            "carplay-ultra.local",
            parsed.records.single { it.type == 33 }.srvTarget,
        )
        assertEquals(
            "0x44540380,0x61",
            parsed.records.single { it.type == 16 }.txt["features"],
        )
        assertEquals(
            "172.20.4.3",
            parsed.records.single { it.type == 1 }.address?.hostAddress,
        )
    }

    @Test
    fun queryPacketCarriesAllQuestions() {
        val bytes = MdnsWire.queryPacket(
            listOf(
                "_carplay-ctrl._tcp.local" to 12,
                "iPhone._carplay-ctrl._tcp.local" to 33,
            ),
        )
        val parsed = MdnsWire.parsePacket(bytes, bytes.size)
        assertEquals(false, parsed.isResponse)
        assertEquals(2, parsed.questions.size)
        assertEquals("_carplay-ctrl._tcp.local", parsed.questions[0].name)
        assertEquals(12, parsed.questions[0].type)
        assertEquals(33, parsed.questions[1].type)
    }

    @Test
    fun truncatedAndGarbagePacketsNeverThrow() {
        val garbage = byteArrayOf(1, 2, 3)
        assertTrue(MdnsWire.parsePacket(garbage, garbage.size).records.isEmpty())
        val (packet, _) = iphoneResponsePacket()
        // Every prefix except the full packet must parse without exception.
        for (end in 12 until packet.size) {
            MdnsWire.parsePacket(packet.copyOf(end), end)
        }
        // And a pointer loop must terminate (returns partial instead of hanging).
        val loop = PacketBuilder().apply {
            u16(0); u16(0x8400); u16(0); u16(1); u16(0); u16(0)
            pointer(position()) // name points at itself
            u16(12); u16(1); u32(120); u16(0)
        }.build()
        MdnsWire.parsePacket(loop, loop.size)
    }

    @Test
    fun announcedTxtWinsorizedKeysLowercasedForIdLookup() {
        // parseTxt lower-cases keys; discovery looks up attributes["id"].
        val bytes = MdnsWire.responsePacket(
            listOf(
                MdnsWire.txtRecord(
                    "iPhone._carplay-ctrl._tcp.local",
                    linkedMapOf("ID" to "AA:BB", "Path" to "/x"),
                    120,
                ),
            ),
            emptyList(),
        )
        val txt = MdnsWire.parsePacket(bytes, bytes.size).records.single { it.type == 16 }.txt
        assertEquals("AA:BB", txt["id"])
        assertEquals("/x", txt["path"])
    }
}
