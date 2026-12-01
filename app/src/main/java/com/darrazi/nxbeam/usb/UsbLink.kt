package com.darrazi.nxbeam.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import java.io.Closeable
import java.io.IOException

class StoppedException : IOException("Stopped")

/**
 * Bulk USB link to the Switch. The phone is the USB host (OTG); the Switch is the device
 * while Tinfoil / DBI / Goldleaf has its USB screen open.
 */
class UsbLink private constructor(
    private val conn: UsbDeviceConnection,
    private val intf: UsbInterface,
    private val inEp: UsbEndpoint,
    private val outEp: UsbEndpoint,
    private val stopped: () -> Boolean,
) : Closeable {

    companion object {
        const val VENDOR_ID = 0x057E
        const val PRODUCT_ID = 0x3000

        fun findSwitch(manager: UsbManager): UsbDevice? =
            manager.deviceList.values.firstOrNull { it.vendorId == VENDOR_ID && it.productId == PRODUCT_ID }

        fun open(manager: UsbManager, device: UsbDevice, stopped: () -> Boolean): UsbLink {
            val conn = manager.openDevice(device) ?: throw IOException("Could not open the Switch (USB permission?)")
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                var inEp: UsbEndpoint? = null
                var outEp: UsbEndpoint? = null
                for (e in 0 until intf.endpointCount) {
                    val ep = intf.getEndpoint(e)
                    if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                    if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
                }
                if (inEp != null && outEp != null) {
                    if (!conn.claimInterface(intf, true)) {
                        conn.close()
                        throw IOException("Could not claim the Switch USB interface")
                    }
                    return UsbLink(conn, intf, inEp, outEp, stopped)
                }
            }
            conn.close()
            throw IOException("Switch USB endpoints not found")
        }
    }

    // Android before 9 limits one bulk transfer to 16 KB.
    private val maxChunk = if (Build.VERSION.SDK_INT >= 28) 1 shl 20 else 16 * 1024
    private val packet = maxOf(inEp.maxPacketSize, 64)
    private var pending = ByteArray(0)
    @Volatile private var closed = false

    /** Reads exactly [len] bytes. Waits (and can be stopped) until the Switch sends them. */
    fun read(len: Int): ByteArray {
        val out = ByteArray(len)
        var have = 0
        if (pending.isNotEmpty() && len > 0) {
            val n = minOf(len, pending.size)
            System.arraycopy(pending, 0, out, 0, n)
            pending = pending.copyOfRange(n, pending.size)
            have = n
        }
        while (have < len) {
            if (stopped() || closed) throw StoppedException()
            val want = len - have
            val size = (((want + packet - 1) / packet) * packet).coerceAtMost(maxChunk)
            val buf = ByteArray(size)
            // Short timeout so Stop works; nothing is lost if no data arrived yet.
            val n = conn.bulkTransfer(inEp, buf, size, 500)
            if (n <= 0) continue
            val take = minOf(n, want)
            System.arraycopy(buf, 0, out, have, take)
            have += take
            if (n > take) pending = buf.copyOfRange(take, n)
        }
        return out
    }

    fun write(data: ByteArray, off: Int = 0, len: Int = data.size) {
        var pos = 0
        while (pos < len) {
            if (stopped() || closed) throw StoppedException()
            val n = minOf(maxChunk, len - pos)
            // No timeout: the Switch may pause while it writes to the SD card.
            val sent = conn.bulkTransfer(outEp, data, off + pos, n, 0)
            if (sent <= 0) {
                if (stopped() || closed) throw StoppedException()
                throw IOException("USB write failed (cable unplugged?)")
            }
            pos += sent
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        try { conn.releaseInterface(intf) } catch (_: Exception) {}
        try { conn.close() } catch (_: Exception) {}
    }
}
