package com.darrazi.nxbeam

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import java.io.Closeable
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer

data class GameFile(val uri: Uri, val name: String, val size: Long)

/** The list of files the user picked. Saved so it survives closing the app. */
object GameLibrary {
    private const val PREFS = "files"
    private const val KEY = "uris"

    private val files = mutableListOf<GameFile>()
    private var loaded = false

    @Synchronized
    fun all(): List<GameFile> = files.toList()

    @Synchronized
    fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        val saved = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "") ?: ""
        for (line in saved.split('\n')) {
            if (line.isBlank()) continue
            describe(ctx, Uri.parse(line))?.let { files.add(it) }
        }
    }

    @Synchronized
    fun add(ctx: Context, uri: Uri): GameFile? {
        if (files.any { it.uri == uri }) return null
        val f = describe(ctx, uri) ?: return null
        files.add(f)
        save(ctx)
        return f
    }

    @Synchronized
    fun remove(ctx: Context, f: GameFile) {
        files.removeAll { it.uri == f.uri }
        release(ctx, f.uri)
        save(ctx)
    }

    @Synchronized
    fun clear(ctx: Context) {
        files.forEach { release(ctx, it.uri) }
        files.clear()
        save(ctx)
    }

    /**
     * Checks each file can still be opened and read to the end (files can be moved or deleted).
     * Returns only the good ones and logs the others.
     */
    fun checkReadable(ctx: Context, list: List<GameFile>): List<GameFile> {
        val good = ArrayList<GameFile>()
        val probe = ByteArray(16)
        for (f in list) {
            try {
                GameReader(ctx, f).use { r ->
                    if (f.size > 0) {
                        val tailPos = maxOf(0L, f.size - probe.size)
                        val want = minOf(probe.size.toLong(), f.size).toInt()
                        if (r.read(0, probe, 0, minOf(want, probe.size)) <= 0 || r.read(tailPos, probe, 0, want) != want) {
                            throw IOException("could not read the end of the file")
                        }
                    }
                }
                good.add(f)
            } catch (e: Exception) {
                TransferHub.log("Skipped ${f.name}: ${e.message ?: "cannot open it"}. Remove it and add it again.")
            }
        }
        return good
    }

    /** Gives every file a unique name (the Switch apps ask for files by name). */
    fun withUniqueNames(list: List<GameFile>): LinkedHashMap<String, GameFile> {
        val map = LinkedHashMap<String, GameFile>()
        for (f in list) {
            var name = f.name
            var n = 2
            while (map.containsKey(name)) name = "($n) ${f.name}".also { n++ }
            map[name] = f
        }
        return map
    }

    private fun save(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, files.joinToString("\n") { it.uri.toString() })
            .apply()
    }

    private fun release(ctx: Context, uri: Uri) {
        try {
            ctx.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
    }

    private fun describe(ctx: Context, uri: Uri): GameFile? {
        var name: String? = null
        var size = -1L
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
            if (size < 0) {
                ctx.contentResolver.openFileDescriptor(uri, "r")?.use { size = it.statSize }
            }
        } catch (_: Exception) {
            return null
        }
        if (size < 0) return null
        val clean = (name ?: uri.lastPathSegment ?: "file")
            .replace('\n', ' ').replace('\r', ' ').replace('/', '_').replace('\\', '_')
        return GameFile(uri, clean, size)
    }
}

/** Random-access reader for a picked file. */
class GameReader(ctx: Context, val file: GameFile) : Closeable {
    private val pfd = ctx.contentResolver.openFileDescriptor(file.uri, "r")
        ?: throw IOException("Cannot open ${file.name}")
    private val stream = FileInputStream(pfd.fileDescriptor)
    private val channel = stream.channel

    /** Reads up to [len] bytes at [position]; returns how many were read. */
    fun read(position: Long, buf: ByteArray, off: Int, len: Int): Int {
        val bb = ByteBuffer.wrap(buf, off, len)
        var pos = position
        while (bb.hasRemaining()) {
            val n = channel.read(bb, pos)
            if (n <= 0) break
            pos += n
        }
        return bb.position() - off
    }

    override fun close() {
        try { channel.close() } catch (_: Exception) {}
        try { stream.close() } catch (_: Exception) {}
        try { pfd.close() } catch (_: Exception) {}
    }
}

/** Keeps files open between requests (the Switch asks for many small pieces). */
class ReaderCache(private val ctx: Context) : Closeable {
    private val map = HashMap<Uri, GameReader>()
    private val announced = HashSet<Uri>()

    @Synchronized
    fun get(f: GameFile): GameReader {
        if (announced.add(f.uri)) TransferHub.log("Sending ${f.name} (${Format.size(f.size)})")
        return map.getOrPut(f.uri) { GameReader(ctx, f) }
    }

    @Synchronized
    override fun close() {
        map.values.forEach { it.close() }
        map.clear()
    }
}
