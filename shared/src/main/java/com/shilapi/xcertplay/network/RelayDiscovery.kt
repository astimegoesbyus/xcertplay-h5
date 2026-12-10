package com.shilapi.xcertplay.network

import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import java.io.Closeable
import java.io.IOException

/**
 * Relay-mode counterpart of [CarPlayBonjour]. The head unit has no usable
 * Wi-Fi interface in this mode, so the Redmi front-end performs the actual
 * Bonjour work on the AP network: it advertises `_airplay._tcp` with the TXT
 * records composed here, browses `_carplay-ctrl._tcp`, and executes the
 * `/ctrl-int/1/connect` probe with the exact request bytes composed here.
 * This class only drives it over the mux control channel and mirrors the
 * usual Resolved/Probed log lines.
 */
class RelayDiscovery(
    private val control: RelayControlChannel,
    private val config: AirPlayConfig,
    private val identity: AirPlayIdentity,
    private val onLog: (String) -> Unit,
) : Closeable {

    private val listener = object : RelayControlChannel.Listener {
        override fun onFound(name: String, host: String, port: Int) {
            onLog("relay bonjour: Resolved($name @ $host:$port)")
            val request = try {
                CarPlayBonjourProtocol.connectProbeRequest(
                    host = host,
                    port = port,
                    sourceVersion = config.sourceVersion,
                    deviceId = config.deviceId,
                )
            } catch (error: Exception) {
                onLog("relay bonjour: cannot build probe for $host:$port: ${error.message}")
                return
            }
            onLog("relay bonjour: probing $host:$port via Redmi")
            control.probe(host, port, request)
        }

        override fun onProbeResult(statusLine: String?, error: String?) {
            if (statusLine != null) {
                onLog("relay bonjour: Probed(statusLine=$statusLine)")
            } else {
                onLog(
                    "relay bonjour: Probed(failed error=" +
                        "${error ?: IOException("unknown").message})",
                )
            }
        }
    }

    fun start() {
        control.addListener(listener)
        control.advertise(
            name = config.deviceName,
            port = config.port,
            txt = CarPlayBonjourProtocol.airPlayTxtRecords(config, identity),
        )
        onLog(
            "relay bonjour: advertising _airplay._tcp name=${config.deviceName} " +
                "port=${config.port} via Redmi",
        )
    }

    override fun close() {
        control.removeListener(listener)
        runCatching { control.unadvertise() }
    }
}
