package com.darrazi.nxbeam.usb

import com.darrazi.nxbeam.GameFile
import com.darrazi.nxbeam.ReaderCache
import com.darrazi.nxbeam.TransferHub
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** DBI "Install title from DBIbackend" USB protocol (same as dbibackend.py). */
class DbiUsb(
    private val link: UsbLink,
    private val files: Map<String, GameFile>,
    private val readers: ReaderCache,
) {
    private companion object {
        val DBI0 = "DBI0".toByteArray(Charsets.US_ASCII)
        const val TYPE_RESPONSE = 1
        const val TYPE_ACK = 2
        const val CMD_EXIT = 0
        const val CMD_FILE_RANGE = 2
        const val CMD_LIST = 3
        const val CHUNK = 0x100000
    }

    fun run() {
        TransferHub.log("Waiting for DBI… (DBI → Install title from DBIbackend)")
        while (true) {
            val hdr = ByteBuffer.wrap(link.read(16)).order(ByteOrder.LITTLE_ENDIAN)
            if (!DBI0.indices.all { hdr.get(it) == DBI0[it] }) continue
            val cmd = hdr.getInt(8)
            val dataSize = hdr.getInt(12)
            when (cmd) {
                CMD_EXIT -> {
                    link.write(header(TYPE_RESPONSE, CMD_EXIT, 0))
                    TransferHub.log("DBI closed the USB session.")
                    return
                }
                CMD_LIST -> sendList()
                CMD_FILE_RANGE -> fileRange(dataSize)
            }
        }
    }

    private fun header(type: Int, cmd: Int, size: Int): ByteArray {
        val bb = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(DBI0)
        bb.putInt(4, type)
        bb.putInt(8, cmd)
        bb.putInt(12, size)
        return bb.array()
    }

    private fun sendList() {
        val list = files.keys.joinToString("") { it + "\n" }.toByteArray(Charsets.UTF_8)
        link.write(header(TYPE_RESPONSE, CMD_LIST, list.size))
        link.read(16) // ack
        if (list.isNotEmpty()) link.write(list)
        TransferHub.log("DBI received the list (${files.size} file(s)).")
    }

    private fun fileRange(dataSize: Int) {
        link.write(header(TYPE_ACK, CMD_FILE_RANGE, dataSize))
        val h = ByteBuffer.wrap(link.read(dataSize)).order(ByteOrder.LITTLE_ENDIAN)
        val rangeSize = h.getInt(0).toLong() and 0xFFFFFFFFL
        val offset = h.getLong(4)
        val nameLen = h.getInt(12)
        val name = String(h.array(), 16, minOf(nameLen, dataSize - 16), Charsets.UTF_8)
        val file = files[name] ?: throw IOException("DBI asked for an unknown file: $name")

        link.write(header(TYPE_RESPONSE, CMD_FILE_RANGE, rangeSize.toInt()))
        link.read(16) // ack

        val reader = readers.get(file)
        val buf = ByteArray(CHUNK)
        var done = 0L
        while (done < rangeSize) {
            val want = minOf(CHUNK.toLong(), rangeSize - done).toInt()
            val n = reader.read(offset + done, buf, 0, want)
            if (n != want) throw IOException("Could not read ${file.name}")
            link.write(buf, 0, want)
            done += want
            TransferHub.progress(file.name, offset + done, file.size, want.toLong())
        }
    }
}
