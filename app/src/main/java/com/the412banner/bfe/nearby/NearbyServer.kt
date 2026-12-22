package com.the412banner.bfe.nearby

import com.the412banner.bfe.server.VirtualFs
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket

/**
 * The sharing side of "Nearby devices": a small WebDAV server over TLS where the client must show its
 * certificate. A paired device gets the files [Host.access] gives it; anyone else can only ask to pair.
 * Access is looked up for every request, so a change or "Forget" applies at once. Pure JVM.
 */
class NearbyServer(private val identity: NearbyIdentity, private val host: Host) {

    /** What one paired device may see. Whether it may write is decided by [fs]'s mounts. */
    class Access(val token: String, val fs: VirtualFs)

    interface Host {
        /** False for a connection that arrived on an address that isn't a local network (mobile data). */
        fun allowed(local: InetAddress): Boolean = true
        /** Null when [id] isn't paired. */
        fun access(id: String): Access?
        fun deviceName(): String
        /** A device asks to pair: blocks until the user answers. False = no. */
        fun confirmPair(id: String, name: String, code: String): Boolean
        /** Both users said yes: remember the device. */
        fun paired(id: String, name: String, token: String)
        /** The asking side gave up, or the connection dropped, before it was finished. */
        fun pairEnded(id: String)
        /** A paired device made a request. */
        fun seen(id: String)
        fun transferStarted(id: String)
        fun transferEnded(id: String)
    }

    private var listener: ServerSocket? = null
    private val open = ConcurrentHashMap.newKeySet<Socket>()
    private val strangers = AtomicInteger()
    private val pairing = AtomicInteger()

    val port: Int @Synchronized get() = listener?.localPort ?: 0

    @Synchronized
    @Throws(IOException::class)
    fun start(bind: InetSocketAddress = InetSocketAddress(0)) {
        if (listener != null) return
        val ls = ServerSocket().apply { reuseAddress = true; bind(bind, 64) }
        listener = ls
        thread("bfe-nearby-accept") {
            while (!ls.isClosed) {
                val s = try { ls.accept() } catch (e: IOException) { if (ls.isClosed) break else continue }
                if (open.size >= MAX_CONNECTIONS || !host.allowed(s.localAddress)) { runCatching { s.close() }; continue }
                open += s
                thread("bfe-nearby-conn") { try { connection(s) } catch (_: Exception) {} finally { open -= s; runCatching { s.close() } } }
            }
        }
    }

    @Synchronized
    fun stop() {
        listener?.let { runCatching { it.close() } }
        listener = null
        open.forEach { runCatching { it.close() } }
    }

    private fun thread(name: String, block: () -> Unit) = Thread(block, name).apply { isDaemon = true; start() }

    // ── One connection ──

    private class Request(val method: String, val target: String, val headers: Map<String, String>, val body: Body) {
        fun header(n: String) = headers[n]
        val path: String get() = target.substringBefore('?')
    }

    /** A request body of [length] bytes (or chunked when [length] is -1). */
    private class Body(private val input: InputStream, length: Long, private val onFirstRead: () -> Unit) : InputStream() {
        private val chunked = length < 0
        private var left = if (chunked) 0L else length
        private var finished = !chunked && length == 0L
        private var started = false
        val done: Boolean get() = finished

        private fun advance() {
            if (!started) { started = true; if (!finished) onFirstRead() }
            if (finished || !chunked || left > 0) return
            var line = readLine(input) ?: throw IOException("cut off")
            if (line.isEmpty()) line = readLine(input) ?: throw IOException("cut off")   // CRLF after the previous chunk
            left = line.substringBefore(';').trim().toLongOrNull(16)?.takeIf { it >= 0 } ?: throw IOException("bad chunk")
            if (left == 0L) { while (!readLine(input).isNullOrEmpty()) Unit; finished = true }
        }

        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            advance()
            if (finished) return -1
            val n = input.read(b, off, minOf(len.toLong(), left).toInt())
            if (n < 0) throw IOException("The connection was cut off")
            left -= n
            if (!chunked && left == 0L) finished = true
            return n
        }
    }

    private fun connection(raw: Socket) {
        raw.tcpNoDelay = true
        raw.soTimeout = HANDSHAKE_MS
        val s: SSLSocket = identity.wrap(raw, server = true)
        s.startHandshake()
        val id = NearbyIdentity.peerId(s)
        val input = BufferedInputStream(s.inputStream, IO_BYTES)
        val out = BufferedOutputStream(s.outputStream, IO_BYTES)
        if (host.access(id) == null || peekIsPair(input)) {
            if (strangers.incrementAndGet() > MAX_STRANGERS) { strangers.decrementAndGet(); return }
            try { stranger(id, s, input, out) } finally { strangers.decrementAndGet() }
            return
        }
        s.soTimeout = IDLE_MS
        while (true) {
            val req = readRequest(input, out) ?: return
            val keep = handle(id, req, out)
            out.flush()
            if (!keep || req.header("connection").equals("close", true) || !drain(req.body)) return
        }
    }

    /** A paired device may pair again (it was reinstalled or forgot this one), so look at the first path. */
    private fun peekIsPair(input: BufferedInputStream): Boolean {
        val want = "POST $PAIR_PATH".toByteArray()
        input.mark(want.size)
        val got = ByteArray(want.size)
        var n = 0
        while (n < got.size) { val r = input.read(got, n, got.size - n); if (r < 0) break; n += r; if (got[n - 1] != want[n - 1]) break }
        input.reset()
        return n == want.size && got.contentEquals(want)
    }

    private fun readRequest(input: InputStream, out: OutputStream): Request? {
        val first = readLine(input) ?: return null
        val parts = first.split(' ')
        if (parts.size != 3 || !parts[1].startsWith("/")) return null
        val headers = HashMap<String, String>()
        var bytes = 0
        while (true) {
            val l = readLine(input) ?: return null
            if (l.isEmpty()) break
            bytes += l.length
            if (bytes > MAX_HEADER_BYTES) return null
            val c = l.indexOf(':')
            if (c > 0) headers[l.substring(0, c).trim().lowercase()] = l.substring(c + 1).trim()
        }
        val length = if (headers["transfer-encoding"]?.contains("chunked", true) == true) -1L
        else (headers["content-length"] ?: "0").toLongOrNull()?.takeIf { it >= 0 } ?: return null
        val expect = headers["expect"]?.contains("100-continue", true) == true
        return Request(parts[0], parts[1], headers, Body(input, length) {
            if (expect) { out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); out.flush() }
        })
    }

    /** Reads what's left of a small body so the connection can be reused; false = close it instead. */
    private fun drain(b: Body): Boolean {
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (!b.done) {
            val n = b.read(buf, 0, buf.size)
            if (n < 0) break
            total += n
            if (total > 1 shl 20) return false
        }
        return true
    }

    // ── Pairing (the only thing an unknown device can do) ──

    private fun stranger(id: String, s: SSLSocket, input: InputStream, out: OutputStream) {
        val hello = readRequest(input, out) ?: return
        if (hello.method != "POST" || hello.path != PAIR_PATH) {
            text(out, 403, "nearby-unpaired", close = true); out.flush(); return
        }
        // One question on the screen at a time.
        if (!pairing.compareAndSet(0, 1)) { text(out, 429, "nearby-busy", close = true); out.flush(); return }
        try {
            val h = json(hello)
            val name = NearbyPairing.cleanName(h.optString("name"))
            val commit = h.optString("commit")
            val mine = NearbyPairing.nonce()
            reply(out, JSONObject().put("name", host.deviceName()).put("nonce", NearbyIdentity.hex(mine)))
            val reveal = json(readRequest(input, out) ?: return)
            val theirs = NearbyPairing.unhex(reveal.optString("nonce"))
            if (theirs == null || theirs.size != NearbyPairing.NONCE_BYTES || !NearbyPairing.commitMatches(commit, id, theirs)) {
                text(out, 400, "nearby-mismatch", close = true); out.flush(); return
            }
            val yes = host.confirmPair(id, name, NearbyPairing.code(id, identity.id, theirs, mine))
            reply(out, JSONObject().put("ok", yes))
            if (!yes) return
            s.soTimeout = CONFIRM_MS
            if (json(readRequest(input, out) ?: return).optBoolean("ok")) {
                host.paired(id, name, NearbyPairing.token(theirs, mine))
                reply(out, JSONObject().put("ok", true))
            }
        } finally {
            pairing.set(0)
            host.pairEnded(id)
        }
    }

    private fun json(r: Request): JSONObject {
        val b = ByteArray(8 * 1024)
        var n = 0
        while (n < b.size) { val got = r.body.read(b, n, b.size - n); if (got < 0) break; n += got }
        return JSONObject(String(b, 0, n, Charsets.UTF_8))
    }

    private fun reply(out: OutputStream, o: JSONObject) {
        send(out, 200, "application/json", o.toString().toByteArray()); out.flush()
    }

    // ── WebDAV ──

    /** Answers one request; false = close the connection afterwards. */
    private fun handle(id: String, req: Request, out: OutputStream): Boolean {
        val access = host.access(id) ?: run { text(out, 403, "nearby-unpaired", close = true); return false }
        val sent = req.header("authorization").orEmpty()
        if (!MessageDigest.isEqual(sent.toByteArray(), "Bearer ${access.token}".toByteArray())) {
            text(out, 403, "nearby-unpaired", close = true); return false
        }
        host.seen(id)
        if (req.path == NAME_PATH) { reply(out, JSONObject().put("name", host.deviceName())); return true }
        val fs = access.fs
        val path = decodePath(req.path) ?: run { text(out, 400, "Bad path"); return true }
        try {
            when (req.method) {
                "OPTIONS" -> send(out, 204, null, NOTHING, "DAV: 1", "Allow: OPTIONS, GET, HEAD, PROPFIND, PUT, DELETE, MKCOL, MOVE, COPY")
                "PROPFIND" -> propfind(fs, path, req.header("depth"), out)
                "GET", "HEAD" -> return get(id, fs, path, req, out)
                "PUT" -> put(id, fs, path, req, out)
                "MKCOL" -> writable(fs, path, out)?.let { mkcol(it, out) }
                "DELETE" -> writable(fs, path, out)?.let { delete(it, out) }
                "MOVE", "COPY" -> moveOrCopy(id, fs, path, req, out)
                else -> text(out, 405, "Not supported")
            }
        } catch (e: WriteFailed) {
            text(out, e.status, e.message ?: "Failed")
        }
        return true
    }

    private class WriteFailed(val status: Int, message: String) : Exception(message)

    private fun propfind(fs: VirtualFs, path: String, depth: String?, out: OutputStream) {
        val node = fs.resolve(path)
        val f = (node as? VirtualFs.Real)?.file
        if (node == null || (f != null && !f.exists())) { text(out, 404, "Not found"); return }
        val dir = fs.isDir(node)
        val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<D:multistatus xmlns:D=\"DAV:\">")
        val quota = if (f != null && dir && depth == "0") "<D:quota-available-bytes>${f.usableSpace}</D:quota-available-bytes>" +
            "<D:quota-used-bytes>${(f.totalSpace - f.usableSpace).coerceAtLeast(0)}</D:quota-used-bytes>" else ""
        entry(sb, node.path, dir, f?.length() ?: 0L, f?.lastModified() ?: 0L, quota)
        if (dir && depth != "0") {
            val children = fs.list(node) ?: run { text(out, 403, "That folder can't be read"); return }
            for (c in children) if (!c.name.startsWith(PART_PREFIX)) entry(sb, c.node.path, c.isDir, c.size, c.mtime, "")
        }
        sb.append("</D:multistatus>")
        send(out, 207, "application/xml; charset=utf-8", sb.toString().toByteArray(Charsets.UTF_8))
    }

    private fun entry(sb: StringBuilder, path: String, dir: Boolean, size: Long, mtime: Long, extra: String) {
        sb.append("<D:response><D:href>").append(encodePath(path)).append(if (dir && path != "/") "/" else "")
            .append("</D:href><D:propstat><D:prop>")
        if (dir) sb.append("<D:resourcetype><D:collection/></D:resourcetype>")
        else sb.append("<D:resourcetype/><D:getcontentlength>").append(size).append("</D:getcontentlength>")
        sb.append("<D:getlastmodified>").append(httpDate(mtime)).append("</D:getlastmodified>").append(extra)
            .append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>")
    }

    private fun get(id: String, fs: VirtualFs, path: String, req: Request, out: OutputStream): Boolean {
        val f = (fs.resolve(path) as? VirtualFs.Real)?.file
        if (f == null || !f.isFile) { text(out, 404, "Not found"); return true }
        val input = try { FileInputStream(f) } catch (e: IOException) { text(out, 403, "That file can't be read"); return true }
        input.use {
            val len = f.length()
            val range = parseRange(req.header("range"), len)
            if (range === UNSATISFIABLE) { send(out, 416, null, NOTHING, "Content-Range: bytes */$len"); return true }
            val from = range?.first ?: 0L
            var left = if (range != null) range.last - range.first + 1 else len
            head(
                out, if (range != null) 206 else 200, "application/octet-stream", left,
                "Accept-Ranges: bytes", "Last-Modified: " + httpDate(f.lastModified()),
                *(if (range != null) arrayOf("Content-Range: bytes ${range.first}-${range.last}/$len") else emptyArray()),
            )
            if (req.method == "HEAD" || left == 0L) return true
            input.channel.position(from)
            host.transferStarted(id)
            try {
                val buf = ByteArray(IO_BYTES)
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) return false   // the file got shorter: cut the reply so the other side retries
                    out.write(buf, 0, n)
                    left -= n
                }
            } finally {
                host.transferEnded(id)
            }
        }
        return true
    }

    /** The place [path] names when the device may write there; otherwise the refusal is sent and null returned. */
    private fun writable(fs: VirtualFs, path: String, out: OutputStream): VirtualFs.Real? {
        val n = fs.resolve(path)
        return when {
            n == null -> { text(out, 404, "Not found"); null }
            n !is VirtualFs.Real || n.isMountRoot -> { text(out, 403, "nearby-readonly"); null }
            n.readOnly -> { text(out, 403, "nearby-readonly"); null }
            else -> n
        }
    }

    private fun put(id: String, fs: VirtualFs, path: String, req: Request, out: OutputStream) {
        val target = writable(fs, path, out)?.file ?: return
        val parent = target.parentFile
        if (parent == null || !parent.isDirectory) throw WriteFailed(409, "The folder doesn't exist")
        if (target.isDirectory) throw WriteFailed(409, "A folder with that name already exists")
        val size = req.header("content-length")?.toLongOrNull()
        val free = parent.usableSpace
        if (size != null && free in 1 until size) throw WriteFailed(507, "Not enough free space on that device")
        val tmp = File(parent, PART_PREFIX + java.lang.Long.toHexString(System.nanoTime()) + ".part")
        host.transferStarted(id)
        try {
            tmp.outputStream().use { o ->
                val buf = ByteArray(IO_BYTES)
                while (true) { val n = req.body.read(buf, 0, buf.size); if (n < 0) break; o.write(buf, 0, n) }
            }
            replace(tmp, target)
            req.header("x-oc-mtime")?.substringBefore('.')?.toLongOrNull()?.takeIf { it > 0 }?.let { target.setLastModified(it * 1000) }
        } catch (e: IOException) {
            if (!req.body.done) throw e   // the connection went away; nobody to tell
            throw WriteFailed(500, "Couldn't save the file: ${e.message}")
        } finally {
            tmp.delete()
            host.transferEnded(id)
        }
        send(out, 201, null, NOTHING, "X-OC-Mtime: accepted")
    }

    private fun mkcol(n: VirtualFs.Real, out: OutputStream) {
        when {
            n.file.exists() -> text(out, 405, "Already there")
            n.file.parentFile?.isDirectory != true -> text(out, 409, "The parent folder doesn't exist")
            n.file.mkdir() -> send(out, 201, null, NOTHING)
            else -> text(out, 500, "Couldn't create the folder")
        }
    }

    private fun delete(n: VirtualFs.Real, out: OutputStream) {
        when {
            VirtualFs.lstat(n.file) == null -> text(out, 404, "Not found")
            VirtualFs.deleteTree(n.file) -> send(out, 204, null, NOTHING)
            else -> text(out, 500, "Some items couldn't be deleted")
        }
    }

    private fun moveOrCopy(id: String, fs: VirtualFs, path: String, req: Request, out: OutputStream) {
        val dest = req.header("destination")?.let { d ->
            val i = d.indexOf("://")
            decodePath(if (i < 0) d else "/" + d.substring(i + 3).substringAfter('/', ""))
        } ?: throw WriteFailed(400, "No destination")
        val src = (if (req.method == "MOVE") writable(fs, path, out) ?: return else fs.resolve(path) as? VirtualFs.Real)
            ?: throw WriteFailed(404, "Not found")
        val dst = writable(fs, dest, out) ?: return
        val from = src.file.canonicalFile
        val to = dst.file.canonicalFile
        if (!from.exists()) throw WriteFailed(404, "Not found")
        if (from == to || to.path.startsWith(from.path + "/") || from.path.startsWith(to.path + "/")) throw WriteFailed(403, "Can't put it inside itself")
        if (to.parentFile?.isDirectory != true) throw WriteFailed(409, "The parent folder doesn't exist")
        val existed = to.exists()
        if (existed && (req.header("overwrite").equals("F", true) || to.isDirectory)) throw WriteFailed(412, "Already there")
        host.transferStarted(id)
        try {
            if (req.method == "MOVE" && from.renameTo(to)) {
                // done
            } else if (from.isDirectory) {
                if (!from.copyRecursively(to) { _, e -> throw e }) throw IOException("copy stopped")
                if (req.method == "MOVE") VirtualFs.deleteTree(from)
            } else {
                Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
                if (req.method == "MOVE") from.delete()
            }
        } catch (e: IOException) {
            throw WriteFailed(500, "Couldn't finish: ${e.message}")
        } finally {
            host.transferEnded(id)
        }
        send(out, if (existed) 204 else 201, null, NOTHING)
    }

    private fun replace(tmp: File, target: File) {
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            throw IOException("couldn't replace ${target.name}", e)
        }
    }

    // ── Replies ──

    private fun text(out: OutputStream, status: Int, message: String, close: Boolean = false) {
        val b = message.toByteArray(Charsets.UTF_8)
        if (close) send(out, status, "text/plain; charset=utf-8", b, "Connection: close") else send(out, status, "text/plain; charset=utf-8", b)
    }

    private fun send(out: OutputStream, status: Int, type: String?, body: ByteArray, vararg extra: String) {
        head(out, status, type, body.size.toLong(), *extra)
        out.write(body)
    }

    private fun head(out: OutputStream, status: Int, type: String?, length: Long, vararg extra: String) {
        val sb = StringBuilder("HTTP/1.1 ").append(status).append(' ').append(REASONS[status] ?: "Status").append("\r\n")
        if (type != null) sb.append("Content-Type: ").append(type).append("\r\n")
        if (status != 204) sb.append("Content-Length: ").append(length).append("\r\n")
        extra.forEach { sb.append(it).append("\r\n") }
        out.write(sb.append("\r\n").toString().toByteArray(Charsets.ISO_8859_1))
    }

    companion object {
        const val PAIR_PATH = "/.bfe-nearby/pair"
        const val NAME_PATH = "/.bfe-nearby/name"
        const val CONFIRM_MS = 120_000
        private const val PART_PREFIX = ".bfe-nearby-"
        private const val HANDSHAKE_MS = 10_000
        private const val IDLE_MS = 120_000
        private const val MAX_CONNECTIONS = 64
        private const val MAX_STRANGERS = 4
        private const val MAX_HEADER_BYTES = 32 * 1024
        private const val IO_BYTES = 128 * 1024
        private val NOTHING = ByteArray(0)
        private val UNSATISFIABLE = LongRange(1, 0)
        private val REASONS = mapOf(
            200 to "OK", 201 to "Created", 204 to "No Content", 206 to "Partial Content", 207 to "Multi-Status", 400 to "Bad Request",
            403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed", 409 to "Conflict", 412 to "Precondition Failed",
            416 to "Range Not Satisfiable", 429 to "Too Many Requests", 500 to "Internal Server Error", 507 to "Insufficient Storage",
        )

        /** One header line without its line end; null at the end of the stream or when absurdly long. */
        internal fun readLine(input: InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return null
                if (c == '\n'.code) return sb.toString().removeSuffix("\r")
                if (sb.length >= MAX_HEADER_BYTES) return null
                sb.append(c.toChar())
            }
        }

        /** A single "bytes=" range; null = send everything. */
        internal fun parseRange(h: String?, len: Long): LongRange? {
            val spec = h?.trim()?.takeIf { it.startsWith("bytes=", true) }?.substring(6)?.trim() ?: return null
            val dash = spec.indexOf('-')
            if (dash < 0 || ',' in spec) return null
            val a = spec.substring(0, dash).trim()
            val b = spec.substring(dash + 1).trim()
            if (a.isEmpty()) {
                val n = b.toLongOrNull() ?: return null
                return if (n <= 0 || len == 0L) UNSATISFIABLE else LongRange((len - n).coerceAtLeast(0), len - 1)
            }
            val from = a.toLongOrNull() ?: return null
            val to = if (b.isEmpty()) len - 1 else b.toLongOrNull() ?: return null
            return when {
                from >= len -> UNSATISFIABLE
                to < from -> null
                else -> LongRange(from, minOf(to, len - 1))
            }
        }

        internal fun encodePath(path: String): String {
            val sb = StringBuilder()
            for (b in path.toByteArray(Charsets.UTF_8)) {
                val c = (b.toInt() and 0xff).toChar()
                if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "/-._~") sb.append(c) else sb.append("%%%02X".format(b))
            }
            return sb.toString()
        }

        /** Percent-decodes a request path ("+" is a plus, not a space); null when malformed. */
        internal fun decodePath(p: String): String? {
            val out = java.io.ByteArrayOutputStream(p.length)
            var i = 0
            while (i < p.length) {
                val c = p[i]
                if (c == '%') {
                    val v = if (i + 2 < p.length) p.substring(i + 1, i + 3).toIntOrNull(16) else null
                    out.write(v ?: return null)
                    i += 3
                } else {
                    if (c.code > 0xff) return null
                    out.write(c.code)
                    i++
                }
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }

        private val DATE = ThreadLocal.withInitial {
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }
        }

        private fun httpDate(ms: Long): String = DATE.get()!!.format(Date(ms))
    }
}
