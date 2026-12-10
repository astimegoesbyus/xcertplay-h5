package com.shilapi.xcertplay.network

import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import java.io.IOException
import java.net.InetAddress

/**
 * Branch-B "hotspot" that is not a hotspot at all: the Redmi front-end hosts
 * the AP, this manager only waits for the front-end to report the AP's live
 * credentials over the mux control channel and presents them as a
 * [WirelessHotspotInfo], so the rest of the wireless bring-up (identification,
 * StartSession parameters, statuses) works unchanged.
 *
 * The reported host address is the Redmi's AP address — it is what the iPhone
 * is told to reach. The head unit's own AirPlay listeners bind loopback in
 * this mode and the Redmi relays the streams over the USB tunnel.
 */
class RelayHotspotManager(
    private val channel: RelayControlChannel,
) : WirelessHotspotManager {

    /** The front-end's real Bluetooth address, when it reported a usable one. */
    @Volatile
    var reportedBtMac: String? = null
        private set

    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
        val ap = channel.awaitApInfo(timeoutMillis)
            ?: throw IOException(
                "Redmi front-end did not report AP info " +
                    "(bridge app started? hotspot up?)",
            )
        if (ap.ssid.isBlank() || ap.ipAddress.isBlank()) {
            throw IOException("Redmi front-end reported incomplete AP info: $ap")
        }
        reportedBtMac = ap.btMac?.takeUnless { mac ->
            mac.isBlank() || mac.equals(READ_ONLY_PLACEHOLDER, ignoreCase = true)
        }
        return WirelessHotspotInfo(
            ssid = ap.ssid,
            passphrase = ap.passphrase,
            security = Iap2WirelessSecurity.WPA_WPA2,
            channel = ap.channel,
            frequencyMHz = null,
            bssid = ap.bssid,
            interfaceName = null,
            hostAddress = InetAddress.getByName(ap.ipAddress),
            bandLabel = ap.bandLabel ?: "unknown",
            backend = WirelessHotspotBackend.RELAY_AP,
        )
    }

    override fun close() {
        // Nothing to release here: the AP lives on the Redmi, and the USB
        // transport is torn down by the controller's bootstrap close path.
    }

    private companion object {
        /** What Android returns for the adapter address without privileges. */
        private const val READ_ONLY_PLACEHOLDER = "02:00:00:00:00:00"
    }
}
