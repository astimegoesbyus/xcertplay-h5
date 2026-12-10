package com.shilapi.xcertplay.network

import android.os.ParcelFileDescriptor
import android.util.Log

/**
 * Creates the wired-CarPlay TUN device with raw Linux ioctls instead of
 * VpnService.Builder.
 *
 * The HU's ROM never brings the VpnService consent/establish path up, but this
 * permissive ROM lets an app process open /dev/net/tun and configure the
 * interface directly (the same trick the CAR_clone wired build uses, there via
 * `ip` shell commands; here via ioctl so there is no shell/binary dependency).
 *
 * The returned fd is a layer-3 (IFF_TUN | IFF_NO_PI) device with the link-local
 * address assigned and DAD waited out. [com.shilapi.xcertplay.transport.Ipv6NcmBridge]
 * pumps packets between this fd and the iPhone NCM link — it never cared where
 * the tun fd came from.
 */
object NativeTun {
    private const val TAG = "xcertplay-usb"

    init {
        System.loadLibrary("xcertplay_tun")
    }

    /**
     * Creates the TUN, assigns [linkLocal]/64, sets [mtu], brings it up.
     * Returns a ParcelFileDescriptor owning the tun fd; closing it tears the
     * interface down. Throws [NativeTunException] (message carries errno detail)
     * on any failure — callers log it and fail the wired bring-up visibly.
     */
    @Throws(NativeTunException::class)
    fun create(linkLocal: String, mtu: Int): ParcelFileDescriptor {
        val fd = nativeCreateTun(linkLocal, mtu)
        Log.i(TAG, "native TUN ready for $linkLocal (fd=$fd)")
        return ParcelFileDescriptor.adoptFd(fd)
    }

    private external fun nativeCreateTun(linkLocal: String, mtu: Int): Int
}

/** Thrown when native TUN setup fails; the message carries the errno detail. */
class NativeTunException(message: String) : Exception(message)
