package com.shilapi.xcertplay.network

import com.shilapi.xcertplay.transport.UsbMux
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * Control channel to the Redmi wireless front-end, over mux stream 1.
 *
 * Wire format: one UTF-8 JSON object per line. Head unit → Redmi:
 *   {"t":"GET_AP_INFO"}
 *   {"t":"ADVERTISE","name":...,"port":7000,"txt":{...}}
 *   {"t":"UNADVERTISE"}
 *   {"t":"PROBE","host":...,"port":...,"request":"GET /ctrl-int/1/connect ..."}
 *   {"t":"RELAY_TCP","port":...} / {"t":"RELAY_UDP","port":...}
 * Redmi → head unit:
 *   {"t":"AP_INFO","ssid":...,"pass":...,"ip":...,"channel":0,"btMac":...,"bssid":...}
 *   {"t":"FOUND","name":...,"host":...,"port":...}
 *   {"t":"PROBE_RESULT","statusLine":...} / {"t":"PROBE_RESULT","error":...}
 *   {"t":"LOG","msg":...}
 *
 * The Redmi bridge app implements the other end (RelayFrontEnd there); the two
 * must be changed together.
 */
class RelayControlChannel(
    mux: UsbMux,
    private val onLog: (String) -> Unit,
) {
    data class ApInfo(
        val ssid: String,
        val passphrase: String,
        val ipAddress: String,
        val channel: Int,
        val bssid: String?,
        val btMac: String?,
        val bandLabel: String?,
    )

    interface Listener {
        fun onFound(name: String, host: String, port: Int)
        fun onProbeResult(statusLine: String?, error: String?)
    }

    private val stream = mux.stream(UsbMux.STREAM_CONTROL)
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val apInfoLatch = CountDownLatch(1)

    @Volatile private var apInfo: ApInfo? = null

    @Volatile private var closed = false

    init {
        Thread(::readLoop, "xcertplay-relay-control").apply {
            isDaemon = true
            start()
        }
    }

    fun addListener(listener: Listener) {
        listeners += listener
    }

    fun removeListener(listener: Listener) {
        listeners -= listener
    }

    fun requestApInfo() {
        send(JSONObject().put("t", "GET_AP_INFO"))
    }

    /** Blocks until the front-end reports its AP, or [timeoutMillis] elapses. */
    fun awaitApInfo(timeoutMillis: Long): ApInfo? {
        apInfo?.let { return it }
        requestApInfo()
        return try {
            if (apInfoLatch.await(timeoutMillis, TimeUnit.MILLISECONDS)) {
                apInfo
            } else {
                null
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }

    fun advertise(name: String, port: Int, txt: Map<String, String>) {
        val txtJson = JSONObject()
        txt.forEach { (key, value) -> txtJson.put(key, value) }
        send(
            JSONObject()
                .put("t", "ADVERTISE")
                .put("name", name)
                .put("port", port)
                .put("txt", txtJson),
        )
    }

    fun unadvertise() {
        send(JSONObject().put("t", "UNADVERTISE"))
    }

    fun probe(host: String, port: Int, request: String) {
        send(
            JSONObject()
                .put("t", "PROBE")
                .put("host", host)
                .put("port", port)
                .put("request", request),
        )
    }

    /** Asks the front-end to mirror an ephemeral local listener on the AP address. */
    fun relayPort(udp: Boolean, port: Int) {
        send(JSONObject().put("t", if (udp) "RELAY_UDP" else "RELAY_TCP").put("port", port))
    }

    fun close() {
        closed = true
        runCatching { stream.close() }
    }

    private fun send(message: JSONObject) {
        if (closed) return
        stream.send((message.toString() + "\n").toByteArray(Charsets.UTF_8))
    }

    private fun readLoop() {
        val text = StringBuilder()
        try {
            while (!closed) {
                val chunk = stream.recv(READ_CHUNK_BYTES, READ_TIMEOUT_MILLIS)
                when {
                    chunk == null -> continue
                    chunk.isEmpty() -> return // mux ended
                    else -> {
                        text.append(String(chunk, Charsets.UTF_8))
                        var newline = text.indexOf("\n")
                        while (newline >= 0) {
                            val line = text.substring(0, newline).trim()
                            text.delete(0, newline + 1)
                            if (line.isNotEmpty()) handleLine(line)
                            newline = text.indexOf("\n")
                        }
                    }
                }
            }
        } catch (error: Exception) {
            if (!closed) onLog("relay control reader ended: ${error.message}")
        }
    }

    private fun handleLine(line: String) {
        val message = try {
            JSONObject(line)
        } catch (error: Exception) {
            onLog("relay control: ignoring malformed message (${error.message})")
            return
        }
        when (message.optString("t")) {
            "AP_INFO" -> {
                apInfo = ApInfo(
                    ssid = message.optString("ssid"),
                    passphrase = message.optString("pass"),
                    ipAddress = message.optString("ip"),
                    channel = message.optInt("channel", 0),
                    bssid = message.optString("bssid").takeIf { it.isNotBlank() },
                    btMac = message.optString("btMac").takeIf { it.isNotBlank() },
                    bandLabel = message.optString("band").takeIf { it.isNotBlank() },
                )
                onLog(
                    "relay AP info ssid=${apInfo?.ssid} ip=${apInfo?.ipAddress} " +
                        "channel=${apInfo?.channel} btMac=${apInfo?.btMac ?: "unreported"}",
                )
                apInfoLatch.countDown()
            }
            "FOUND" -> {
                val name = message.optString("name")
                val host = message.optString("host")
                val port = message.optInt("port", 0)
                listeners.forEach { it.onFound(name, host, port) }
            }
            "PROBE_RESULT" -> {
                val statusLine = message.optString("statusLine")
                    .takeIf { it.isNotBlank() }
                val error = message.optString("error").takeIf { it.isNotBlank() }
                listeners.forEach { it.onProbeResult(statusLine, error) }
            }
            "LOG" -> onLog("relay: ${message.optString("msg")}")
            else -> onLog("relay control: ignoring message type=${message.optString("t")}")
        }
    }

    private companion object {
        private const val READ_CHUNK_BYTES = 8_192
        private const val READ_TIMEOUT_MILLIS = 500L
    }
}
