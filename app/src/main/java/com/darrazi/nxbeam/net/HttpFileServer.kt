package com.darrazi.nxbeam.net

import android.content.Context
import com.darrazi.nxbeam.Format
import com.darrazi.nxbeam.GameFile
import com.darrazi.nxbeam.ReaderCache
import com.darrazi.nxbeam.TransferHub
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.util.Collections
import kotlin.concurrent.thread

/**
 * Small HTTP server with Range support. Tinfoil, Awoo and DBI download the files from here.
 * "/" is an Apache-style "Index of /" page so DBI and Tinfoil can browse it.
 */
class HttpFileServer(private val ctx: Context, private val files: Map<String, GameFile>) {

    companion object {
        fun encodeName(name: String): String = URLEncoder.encode(name, "UTF-8").replace("+", "%20")

        fun decodePath(s: String): String {
            val out = ByteArrayOutputStream()
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '%' && i + 2 < s.length) {
                    val hex = s.substring(i + 1, i + 3).toIntOrNull(16)
                    if (hex != null) {
                        out.write(hex)
                        i += 3
                        continue
                    }
                }
                out.write(c.toString().toByteArray(Charsets.UTF_8))
                i++
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }
    }

    private var server: ServerSocket? = null
    private val clients = Collections.synchronizedSet(HashSet<Socket>())
    @Volatile private var running = false

    /** Starts on the first free port from 8080 and returns it. */
    fun start(): Int {
        var last: IOException? = null
        for (port in 8080..8090) {
            try {
                val s = ServerSocket()
                s.reuseAddress = true
                s.bind(InetSocketAddress(port))
                server = s
                running = true
                thread(isDaemon = true, name = "http-accept") { acceptLoop(s) }
                return port
            } catch (e: IOException) {
                last = e
            }
        }
        throw last ?: IOException("No free port")
    }

    fun stop() {
        running = false
        try { server?.close() } catch (_: Exception) {}
        server = null
        synchronized(clients) {
            clients.forEach { try { it.close() } catch (_: Exception) {} }
            clients.clear()
        }
    }

    private fun acceptLoop(s: ServerSocket) {
        while (running) {
            val c = try { s.accept() } catch (e: IOException) { break }
            clients.add(c)
            thread(isDaemon = true, name = "http-client") { handle(c) }
        }
    }

    private fun handle(c: Socket) {
        try {
            c.soTimeout = 10 * 60 * 1000
            c.tcpNoDelay = true
            val input = BufferedInputStream(c.getInputStream())
            val out = BufferedOutputStream(c.getOutputStream(), 64 * 1024)
            ReaderCache(ctx).use { readers ->
                while (running) {
                    val requestLine = readLine(input) ?: break
                    if (requestLine.isEmpty()) continue
                    val headers = HashMap<String, String>()
                    while (true) {
                        val line = readLine(input) ?: return
                        if (line.isEmpty()) break
                        val i = line.indexOf(':')
                        if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
                    }
                    val parts = requestLine.split(' ')
                    if (parts.size < 2) {
                        simple(out, 400, "Bad Request", false)
                        break
                    }
                    val method = parts[0].uppercase()
                    val path = parts[1].substringBefore('?')
                    val http10 = parts.getOrNull(2) == "HTTP/1.0"
                    val conn = headers["connection"]?.lowercase()
                    val keepAlive = if (http10) conn == "keep-alive" else conn != "close"

                    when {
                        method != "GET" && method != "HEAD" -> simple(out, 405, "Method Not Allowed", keepAlive)
                        path == "/" || path == "/index.html" -> listing(out, method == "HEAD", keepAlive)
                        else -> {
                            val f = files[decodePath(path.removePrefix("/"))]
                            if (f == null) simple(out, 404, "Not Found", keepAlive)
                            else sendFile(out, f, method == "HEAD", headers["range"], keepAlive, readers)
                        }
                    }
                    out.flush()
                    if (!keepAlive) break
                }
            }
        } catch (_: IOException) {
        } finally {
            clients.remove(c)
            try { c.close() } catch (_: Exception) {}
        }
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > 16 * 1024) throw IOException("Header too long")
        }
        return buf.toString("ISO-8859-1")
    }

    private fun writeHead(out: OutputStream, status: String, headers: List<Pair<String, String>>, keepAlive: Boolean) {
        val sb = StringBuilder("HTTP/1.1 ").append(status).append("\r\n")
        headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
    }

    private fun simple(out: OutputStream, code: Int, text: String, keepAlive: Boolean) {
        val body = "$code $text\n".toByteArray()
        writeHead(out, "$code $text", listOf("Content-Type" to "text/plain", "Content-Length" to body.size.toString()), keepAlive)
        out.write(body)
    }

    private fun listing(out: OutputStream, head: Boolean, keepAlive: Boolean) {
        val sb = StringBuilder()
        sb.append("<!DOCTYPE html>\n<html><head><meta charset=\"utf-8\"><title>Index of /</title></head><body>\n")
        sb.append("<h1>Index of /</h1>\n<pre>\n")
        for ((name, f) in files) {
            val safe = name.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            sb.append("<a href=\"").append(encodeName(name)).append("\">").append(safe).append("</a>    ")
                .append(Format.size(f.size)).append('\n')
        }
        sb.append("</pre>\n</body></html>\n")
        val body = sb.toString().toByteArray(Charsets.UTF_8)
        writeHead(out, "200 OK", listOf("Content-Type" to "text/html; charset=utf-8", "Content-Length" to body.size.toString()), keepAlive)
        if (!head) out.write(body)
    }

    private fun sendFile(out: OutputStream, f: GameFile, head: Boolean, range: String?, keepAlive: Boolean, readers: ReaderCache) {
        val size = f.size
        var start = 0L
        var end = size - 1
        var partial = false
        if (range != null && range.startsWith("bytes=")) {
            val spec = range.substring(6).substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val a = spec.substring(0, dash).trim()
                val b = spec.substring(dash + 1).trim()
                if (a.isEmpty()) {
                    start = maxOf(0L, size - (b.toLongOrNull() ?: 0L))
                } else {
                    start = a.toLongOrNull() ?: 0L
                    if (b.isNotEmpty()) end = minOf(b.toLongOrNull() ?: end, size - 1)
                }
                partial = true
                if (start >= size || start > end) {
                    writeHead(out, "416 Range Not Satisfiable", listOf("Content-Range" to "bytes */$size", "Content-Length" to "0"), keepAlive)
                    return
                }
            }
        }
        val length = end - start + 1
        val headers = mutableListOf(
            "Content-Type" to "application/octet-stream",
            "Content-Length" to maxOf(0L, length).toString(),
            "Accept-Ranges" to "bytes",
        )
        if (partial) headers.add("Content-Range" to "bytes $start-$end/$size")
        writeHead(out, if (partial) "206 Partial Content" else "200 OK", headers, keepAlive)
        if (head || length <= 0) return

        val reader = readers.get(f)
        val buf = ByteArray(256 * 1024)
        var pos = start
        var remaining = length
        while (remaining > 0) {
            val want = minOf(buf.size.toLong(), remaining).toInt()
            val n = reader.read(pos, buf, 0, want)
            if (n <= 0) throw IOException("Read error")
            out.write(buf, 0, n)
            pos += n
            remaining -= n
            TransferHub.progress(f.name, pos, size, n.toLong())
        }
    }
}
