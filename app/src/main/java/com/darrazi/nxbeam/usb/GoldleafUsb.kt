package com.darrazi.nxbeam.usb

import com.darrazi.nxbeam.GameFile
import com.darrazi.nxbeam.ReaderCache
import com.darrazi.nxbeam.TransferHub
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Goldleaf "Remote PC (via USB)" protocol (Goldleaf 0.10 / 1.x, the one Quark speaks).
 * The phone shows up in Goldleaf as a read-only drive called "Phone" with your files in it.
 * Experimental: Goldleaf changes this protocol between versions.
 */
class GoldleafUsb(
    private val link: UsbLink,
    private val files: Map<String, GameFile>,
    private val readers: ReaderCache,
) {
    private companion object {
        const val BLOCK = 0x1000
        val GLCI = "GLCI".toByteArray(Charsets.US_ASCII)
        val GLCO = "GLCO".toByteArray(Charsets.US_ASCII)
        const val DRIVE = "Phone"
        const val RESULT_OK = 0
        const val RESULT_FAIL = 0xBAD
        const val MAX_READ = 64 * 1024 * 1024

        const val GET_DRIVE_COUNT = 1
        const val GET_DRIVE_INFO = 2
        const val STAT_PATH = 3
        const val GET_FILE_COUNT = 4
        const val GET_FILE = 5
        const val GET_DIRECTORY_COUNT = 6
        const val GET_DIRECTORY = 7
        const val START_FILE = 8
        const val READ_FILE = 9
        const val END_FILE = 11
        const val GET_SPECIAL_PATH_COUNT = 15
    }

    private val names = files.keys.toList()
    private var buffer = ByteArray(0)

    fun run() {
        TransferHub.log("Waiting for Goldleaf… (Goldleaf → Remote PC (via USB), then open the \"$DRIVE\" drive)")
        while (true) {
            val block = ByteBuffer.wrap(link.read(BLOCK)).order(ByteOrder.LITTLE_ENDIAN)
            if (!GLCI.indices.all { block.get(it) == GLCI[it] }) continue
            block.position(4)
            when (block.int) {
                GET_DRIVE_COUNT -> ok { it.putInt(1) }
                GET_DRIVE_INFO -> {
                    if (block.int == 0) ok {
                        putString(it, DRIVE)
                        putString(it, DRIVE)
                        it.putLong(0L) // free space
                        it.putLong(files.values.sumOf { f -> f.size }) // total size
                    } else fail()
                }
                STAT_PATH -> {
                    val path = relative(readString(block))
                    val f = files[path]
                    when {
                        path.isEmpty() -> ok { it.putInt(2); it.putLong(0L) }
                        f != null -> ok { it.putInt(1); it.putLong(f.size) }
                        else -> fail()
                    }
                }
                GET_FILE_COUNT -> {
                    if (relative(readString(block)).isEmpty()) ok { it.putInt(names.size) } else ok { it.putInt(0) }
                }
                GET_FILE -> {
                    val path = relative(readString(block))
                    val name = names.getOrNull(block.int)
                    if (path.isEmpty() && name != null) ok { putString(it, name) } else fail()
                }
                GET_DIRECTORY_COUNT -> {
                    readString(block)
                    ok { it.putInt(0) }
                }
                GET_DIRECTORY -> fail()
                START_FILE, END_FILE -> ok {}
                GET_SPECIAL_PATH_COUNT -> ok { it.putInt(0) }
                READ_FILE -> readFile(block)
                else -> fail()
            }
        }
    }

    private fun readFile(block: ByteBuffer) {
        val path = relative(readString(block))
        val offset = block.long
        val size = block.long
        val f = files[path]
        if (f == null || size < 0 || size > MAX_READ || offset < 0) {
            fail()
            return
        }
        val want = minOf(size, maxOf(0L, f.size - offset)).toInt()
        if (buffer.size < want) buffer = ByteArray(want)
        val n = if (want > 0) readers.get(f).read(offset, buffer, 0, want) else 0
        ok { it.putLong(n.toLong()) }
        if (n > 0) link.write(buffer, 0, n)
        TransferHub.progress(f.name, offset + n, f.size, n.toLong())
    }

    private fun respond(result: Int, fill: (ByteBuffer) -> Unit) {
        val bb = ByteBuffer.allocate(BLOCK).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(GLCO)
        bb.putInt(result)
        fill(bb)
        link.write(bb.array())
    }

    private fun ok(fill: (ByteBuffer) -> Unit) = respond(RESULT_OK, fill)

    private fun fail() = respond(RESULT_FAIL) {}

    private fun readString(bb: ByteBuffer): String {
        val len = bb.int
        if (len <= 0 || len > bb.remaining()) return ""
        val bytes = ByteArray(len)
        bb.get(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun putString(bb: ByteBuffer, s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        bb.putInt(bytes.size)
        bb.put(bytes)
    }

    /** "Phone:/game.nsp" -> "game.nsp", "Phone:/" -> "" */
    private fun relative(path: String): String {
        var p = path.replace('\\', '/')
        val colon = p.indexOf(':')
        if (colon >= 0) p = p.substring(colon + 1)
        return p.trim('/')
    }
}
