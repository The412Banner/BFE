package com.the412banner.bfe.nearby

import com.the412banner.bfe.i18n.L
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLSocket

/** The connecting side of "Nearby devices". Pure JVM; every call blocks. */
object NearbyClient {
    private const val CONNECT_MS = 5_000
    private const val HANDSHAKE_MS = 10_000

    /** A TLS connection to [to], refused unless the device there is [expectedId]. */
    @Throws(IOException::class)
    fun connect(identity: NearbyIdentity, to: InetSocketAddress, expectedId: String): SSLSocket {
        val raw = Socket()
        try {
            raw.connect(to, CONNECT_MS)
            raw.tcpNoDelay = true
            raw.soTimeout = HANDSHAKE_MS
            val s = identity.wrap(raw, server = false)
            s.startHandshake()
            if (NearbyIdentity.peerId(s) != expectedId) throw IOException(L("A different device answered"))
            return s
        } catch (e: Throwable) {
            runCatching { raw.close() }
            throw e as? IOException ?: IOException(e.message, e)
        }
    }

    sealed class PairResult {
        class Paired(val name: String, val token: String) : PairResult()
        /** The other user said no, or didn't answer. */
        object Declined : PairResult()
        /** The other device is already asking its user something. */
        object Busy : PairResult()
        /** This user said no. */
        object Cancelled : PairResult()
    }

    /** Lets the caller stop a pairing that is waiting: closing the socket ends it at once. */
    class PairHandle { @Volatile internal var socket: Socket? = null; @Volatile var cancelled = false; private set
        fun cancel() { cancelled = true; socket?.let { runCatching { it.close() } } }
    }

    /**
     * Asks the device [peerId] to pair. [showCode] gets the code while the other user decides;
     * [confirmed] then blocks for this user's answer.
     */
    @Throws(IOException::class)
    fun pair(
        identity: NearbyIdentity, myName: String, to: InetSocketAddress, peerId: String, handle: PairHandle,
        showCode: (String) -> Unit, confirmed: () -> Boolean,
    ): PairResult {
        try {
            connect(identity, to, peerId).use { s ->
                handle.socket = s
                if (handle.cancelled) return PairResult.Cancelled
                s.soTimeout = NearbyServer.CONFIRM_MS + 10_000
                val input = BufferedInputStream(s.inputStream)
                val mine = NearbyPairing.nonce()
                val first = post(s, input, JSONObject().put("name", myName).put("commit", NearbyPairing.commit(identity.id, mine)))
                    ?: return PairResult.Busy
                val theirs = NearbyPairing.unhex(first.optString("nonce"))?.takeIf { it.size == NearbyPairing.NONCE_BYTES }
                    ?: throw IOException(L("Unreadable answer"))
                showCode(NearbyPairing.code(identity.id, peerId, mine, theirs))
                val answer = post(s, input, JSONObject().put("nonce", NearbyIdentity.hex(mine)))
                if (answer?.optBoolean("ok") != true) return PairResult.Declined
                val yes = confirmed()
                val last = post(s, input, JSONObject().put("ok", yes), wantReply = yes)
                if (!yes) return PairResult.Cancelled
                if (last?.optBoolean("ok") != true) return PairResult.Declined
                return PairResult.Paired(NearbyPairing.cleanName(first.optString("name")), NearbyPairing.token(mine, theirs))
            }
        } catch (e: IOException) {
            if (handle.cancelled) return PairResult.Cancelled
            throw e
        }
    }

    /** The name a paired device calls itself now (asked over TLS, unlike the one in its broadcasts). */
    @Throws(IOException::class)
    fun nameOf(identity: NearbyIdentity, to: InetSocketAddress, peerId: String, token: String): String =
        connect(identity, to, peerId).use { s ->
            s.outputStream.write("GET ${NearbyServer.NAME_PATH} HTTP/1.1\r\nAuthorization: Bearer $token\r\nConnection: close\r\n\r\n".toByteArray())
            s.outputStream.flush()
            NearbyPairing.cleanName(readReply(BufferedInputStream(s.inputStream)).second.optString("name"))
        }

    /** Null when the other side answered "busy". */
    private fun post(s: SSLSocket, input: InputStream, o: JSONObject, wantReply: Boolean = true): JSONObject? {
        val body = o.toString().toByteArray(Charsets.UTF_8)
        s.outputStream.write("POST ${NearbyServer.PAIR_PATH} HTTP/1.1\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray() + body)
        s.outputStream.flush()
        if (!wantReply) return null
        val (status, reply) = readReply(input)
        return reply.takeIf { status != 429 }
    }

    private fun readReply(input: InputStream): Pair<Int, JSONObject> {
        val status = NearbyServer.readLine(input)?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: throw IOException(L("The other device closed the connection"))
        var length = 0
        while (true) {
            val l = NearbyServer.readLine(input) ?: throw IOException(L("The other device closed the connection"))
            if (l.isEmpty()) break
            if (l.startsWith("content-length:", true)) length = l.substringAfter(':').trim().toIntOrNull()?.takeIf { it in 0..65536 } ?: 0
        }
        val b = ByteArray(length)
        var n = 0
        while (n < length) { val r = input.read(b, n, length - n); if (r < 0) throw IOException(L("The other device closed the connection")); n += r }
        if (status == 429) return status to JSONObject()
        if (status != 200) throw IOException(L("The other device refused (%1\$s)", status))
        return status to JSONObject(String(b, Charsets.UTF_8))
    }
}

/**
 * The local end of a paired device: a port on 127.0.0.1 that carries whatever connects to it over TLS to
 * that device, wherever it is now. rclone talks plain WebDAV to this port. The port gives nothing away by
 * itself: the device only answers requests carrying the pair's token.
 */
class NearbyProxy(
    private val identity: NearbyIdentity,
    private val peerId: String,
    /** The device's current address, waiting a little for it to turn up; null when it isn't around. */
    private val locate: (String) -> InetSocketAddress?,
    /** It didn't answer at that address; [locate] should look again. */
    private val lost: (String) -> Unit = {},
) {
    private val listener = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
    private val open = ConcurrentHashMap.newKeySet<Socket>()
    val port: Int get() = listener.localPort

    init {
        thread("bfe-nearby-proxy") {
            while (!listener.isClosed) {
                val c = try { listener.accept() } catch (e: IOException) { if (listener.isClosed) break else continue }
                open += c
                thread("bfe-nearby-pipe") { try { carry(c) } catch (_: Exception) {} finally { open -= c; runCatching { c.close() } } }
            }
        }
    }

    fun close() {
        runCatching { listener.close() }
        open.forEach { runCatching { it.close() } }
    }

    private fun carry(c: Socket) {
        c.tcpNoDelay = true
        var s: SSLSocket? = null
        for (attempt in 1..2) {
            val at = locate(peerId) ?: break
            s = runCatching { NearbyClient.connect(identity, at, peerId) }.getOrNull()
            if (s != null) break
            lost(peerId)
        }
        if (s == null) { offline(c); return }
        open += s
        try {
            s.soTimeout = 0
            val up = thread("bfe-nearby-up") { pipe(c.getInputStream(), s); runCatching { s.close() } }
            pipe(s.inputStream, c)
            runCatching { c.close() }
            up.join()
        } finally {
            open -= s
            runCatching { s.close() }
        }
    }

    private fun pipe(from: InputStream, to: Socket) {
        val buf = ByteArray(128 * 1024)
        try {
            val out = to.getOutputStream()
            while (true) { val n = from.read(buf); if (n < 0) break; out.write(buf, 0, n); out.flush() }
        } catch (_: IOException) {
        }
    }

    /** 410 is an answer rclone doesn't retry over and over, so the user hears about it right away. */
    private fun offline(c: Socket) {
        c.soTimeout = 5_000
        val input = BufferedInputStream(c.getInputStream())
        while (!NearbyServer.readLine(input).isNullOrEmpty()) Unit
        c.getOutputStream().write("HTTP/1.1 410 $OFFLINE\r\nContent-Type: text/plain\r\nContent-Length: ${OFFLINE.length}\r\nConnection: close\r\n\r\n$OFFLINE".toByteArray())
        c.getOutputStream().flush()
        c.shutdownOutput()
    }

    private fun thread(name: String, block: () -> Unit) = Thread(block, name).apply { isDaemon = true; start() }

    companion object {
        const val OFFLINE = "nearby-offline"
    }
}
