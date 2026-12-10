package com.shilapi.xcertplay.transport

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import android.util.Log
import java.io.IOException

/**
 * Android Open Accessory (AOA) host-side handshake.
 *
 * Puts an Android phone into accessory mode so the head unit (USB host)
 * can talk to it via bulk endpoints. The phone then acts as a Bluetooth
 * to USB bridge for iAP2 bytes.
 *
 * Protocol (https://source.android.com/docs/core/connect/aoa):
 * 1. ACCESSORY_GET_PROTOCOL (51) -> version (1 or 2)
 * 2. ACCESSORY_SEND_STRING (52) x6 -> manufacturer, model, description, version, uri, serial
 * 3. ACCESSORY_START (53) -> phone re-enumerates as accessory (VID 0x18D1, PID 0x2D00/0x2D01)
 * 4. Find accessory device, claim interface, get bulk endpoints
 */
object AoaHelper {
    private const val TAG = "AoaHelper"

    // AOA accessory VID/PID (Google)
    const val AOA_VID = 0x18D1
    const val AOA_PID_ACCESSORY = 0x2D00
    const val AOA_PID_ACCESSORY_ADB = 0x2D01

    // AOA control requests
    private const val ACCESSORY_GET_PROTOCOL = 51
    private const val ACCESSORY_SEND_STRING = 52
    private const val ACCESSORY_START = 53

    // String indices
    private const val STRING_MANUFACTURER = 0
    private const val STRING_MODEL = 1
    private const val STRING_DESCRIPTION = 2
    private const val STRING_VERSION = 3
    private const val STRING_URI = 4
    private const val STRING_SERIAL = 5

    data class AoaEndpoints(
        val connection: UsbDeviceConnection,
        val bulkIn: UsbEndpoint,
        val bulkOut: UsbEndpoint,
    ) : java.io.Closeable {
        override fun close() {
            runCatching { connection.close() }
        }
    }

    /**
     * Attempts AOA handshake on a connected phone. Returns null if the device
     * does not support AOA or the handshake fails.
     *
     * @param manager UsbManager from context
     * @param device The phone's UsbDevice (before accessory mode)
     * @return AoaEndpoints on success, null on failure
     */
    fun startAccessoryMode(
        manager: UsbManager,
        device: UsbDevice,
    ): AoaEndpoints? {
        val connection = manager.openDevice(device) ?: run {
            Log.w(TAG, "Failed to open USB device")
            return null
        }

        try {
            // Step 1: Get AOA protocol version
            val version = getProtocolVersion(connection)
            if (version < 1) {
                Log.w(TAG, "Device does not support AOA (version=$version)")
                connection.close()
                return null
            }
            Log.i(TAG, "AOA protocol version=$version")

            // Step 2: Send identifying strings
            sendString(connection, STRING_MANUFACTURER, "xcertplay")
            sendString(connection, STRING_MODEL, "BtBridge")
            sendString(connection, STRING_DESCRIPTION, "CarPlay BT-USB Bridge")
            sendString(connection, STRING_VERSION, "1.0")
            sendString(connection, STRING_URI, "https://github.com/svgao/xcertplay")
            sendString(connection, STRING_SERIAL, "000000001")

            // Step 3: Start accessory mode (phone will re-enumerate)
            val started = connection.controlTransfer(
                UsbConstants.USB_DIR_OUT or UsbConstants.USB_TYPE_VENDOR,
                ACCESSORY_START,
                0, 0,
                null, 0, 1000,
            )
            Log.i(TAG, "ACCESSORY_START sent result=$started")
            connection.close()

            // Step 4: Wait for re-enumeration and find accessory device
            // Caller should poll manager.deviceList for AOA_VID/AOA_PID
            return null // Handshake initiated; caller polls for accessory device
        } catch (e: Exception) {
            Log.w(TAG, "AOA handshake failed", e)
            runCatching { connection.close() }
            return null
        }
    }

    /**
     * Opens bulk endpoints on an already-enumerated AOA accessory device.
     */
    fun openAccessoryEndpoints(
        manager: UsbManager,
        device: UsbDevice,
    ): AoaEndpoints? {
        if (device.vendorId != AOA_VID ||
            (device.productId != AOA_PID_ACCESSORY && device.productId != AOA_PID_ACCESSORY_ADB)
        ) {
            return null
        }

        val connection = manager.openDevice(device) ?: return null
        try {
            val iface = device.getInterface(0)
            var bulkIn: UsbEndpoint? = null
            var bulkOut: UsbEndpoint? = null

            for (i in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(i)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) {
                        bulkIn = ep
                    } else {
                        bulkOut = ep
                    }
                }
            }

            if (bulkIn == null || bulkOut == null) {
                Log.w(TAG, "AOA device missing bulk endpoints")
                connection.close()
                return null
            }

            if (!connection.claimInterface(iface, true)) {
                Log.w(TAG, "Failed to claim AOA interface")
                connection.close()
                return null
            }

            Log.i(TAG, "AOA accessory endpoints opened")
            return AoaEndpoints(connection, bulkIn, bulkOut)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open AOA endpoints", e)
            runCatching { connection.close() }
            return null
        }
    }

    private fun getProtocolVersion(connection: UsbDeviceConnection): Int {
        val buffer = ByteArray(2)
        val result = connection.controlTransfer(
            UsbConstants.USB_DIR_IN or UsbConstants.USB_TYPE_VENDOR,
            ACCESSORY_GET_PROTOCOL,
            0, 0,
            buffer, 2, 1000,
        )
        if (result != 2) return -1
        return (buffer[1].toInt() shl 8) or (buffer[0].toInt() and 0xFF)
    }

    private fun sendString(connection: UsbDeviceConnection, index: Int, value: String) {
        val bytes = (value + "\u0000").toByteArray(Charsets.UTF_8)
        connection.controlTransfer(
            UsbConstants.USB_DIR_OUT or UsbConstants.USB_TYPE_VENDOR,
            ACCESSORY_SEND_STRING,
            0, index,
            bytes, bytes.size, 1000,
        )
    }

    /** Finds AOA accessory devices in the current USB device list. */
    fun findAccessoryDevices(manager: UsbManager): List<UsbDevice> =
        manager.deviceList.values.filter {
            it.vendorId == AOA_VID &&
                (it.productId == AOA_PID_ACCESSORY || it.productId == AOA_PID_ACCESSORY_ADB)
        }
}
