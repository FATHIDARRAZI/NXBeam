package com.darrazi.nxbeam.usb

import com.darrazi.nxbeam.GameFile
import com.darrazi.nxbeam.ReaderCache
import com.darrazi.nxbeam.TransferHub
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Tinfoil (and Awoo) USB install protocol, the same one Fluffy / NS-USBloader use. */
class TinfoilUsb(
    private val link: UsbLink,
    private val files: Map<String, GameFile>,
    private val readers: ReaderCache,
) {
    private companion object {
        val TUL0 = "TUL0".toByteArray(Charsets.US_ASCII)
        val TUC0 = "TUC0".toByteArray(Charsets.US_ASCII)
        const val CMD_EXIT = 0
        const val CMD_FILE_RANGE = 1
        const val CMD_FILE_RANGE_PADDING = 2
        const val PADDING = 0x1000
        const val PADDED_CHUNK = 0x800000 - PADDING
        const val CHUNK = 0x100000
    }

    fun run() {
        sendList()
        TransferHub.log("List sent (${files.size} file(s)). Pick what to install in Tinfoil.")
        while (true) {
            val cmd = ByteBuffer.wrap(link.read(0x20)).order(ByteOrder.LITTLE_ENDIAN)
            if (!startsWith(cmd, TUC0)) continue
            when (cmd.getInt(8)) {
                CMD_EXIT -> {
                    TransferHub.log("Tinfoil closed the USB session.")
                    return
                }
                CMD_FILE_RANGE -> fileRange(padding = false)
                CMD_FILE_RANGE_PADDING -> fileRange(padding = true)
            }
        }
    }

    private fun sendList() {
        val list = files.keys.joinToString("") { it + "\n" }.toByteArray(Charsets.UTF_8)
        val header = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        header.put(TUL0)
        header.putInt(4, list.size)
        link.write(header.array())
        link.write(list)
    }

    private fun fileRange(padding: Boolean) {
        val h = ByteBuffer.wrap(link.read(0x20)).order(ByteOrder.LITTLE_ENDIAN)
        val rangeSize = h.getLong(0)
        val offset = h.getLong(8)
        val nameLen = h.getLong(16).toInt()
        val name = String(link.read(nameLen), Charsets.UTF_8)
        val file = files[name] ?: throw IOException("Tinfoil asked for an unknown file: $name")

        val resp = ByteBuffer.allocate(0x20).order(ByteOrder.LITTLE_ENDIAN)
        resp.put(TUC0)
        resp.put(4, 1.toByte()) // response
        resp.putInt(8, CMD_FILE_RANGE)
        resp.putLong(12, rangeSize)
        link.write(resp.array())

        val reader = readers.get(file)
        val pad = if (padding) PADDING else 0
        val chunk = if (padding) PADDED_CHUNK else CHUNK
        val buf = ByteArray(pad + chunk) // first [pad] bytes stay zero
        var done = 0L
        while (done < rangeSize) {
            val want = minOf(chunk.toLong(), rangeSize - done).toInt()
            val n = reader.read(offset + done, buf, pad, want)
            if (n != want) throw IOException("Could not read ${file.name}")
            link.write(buf, 0, pad + want)
            done += want
            TransferHub.progress(file.name, offset + done, file.size, want.toLong())
        }
    }

    private fun startsWith(bb: ByteBuffer, magic: ByteArray): Boolean =
        magic.indices.all { bb.get(it) == magic[it] }
}
