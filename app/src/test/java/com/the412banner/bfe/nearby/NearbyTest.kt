package com.the412banner.bfe.nearby

import com.the412banner.bfe.cloud.RcClient
import com.the412banner.bfe.server.ShareRoot
import com.the412banner.bfe.server.VirtualFs
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

class NearbyTest {
    private val asker = NearbyIdentity.create()
    private val sharer = NearbyIdentity.decode(NearbyIdentity.create().encode())
    private lateinit var root: File
    private lateinit var server: NearbyServer
    private val pairs = ConcurrentHashMap<String, String>()
    @Volatile private var allow = true
    @Volatile private var full = false
    @Volatile private var askedCode = ""

    @Before fun start() {
        root = Files.createTempDirectory("nearby").toFile()
        File(root, "a b.txt").writeText("0123456789")
        server = NearbyServer(sharer, object : NearbyServer.Host {
            override fun access(id: String) = pairs[id]?.let { NearbyServer.Access(it, VirtualFs.of(listOf(ShareRoot("Internal", root, !full)), false)) }
            override fun deviceName() = "Sharer"
            override fun confirmPair(id: String, name: String, code: String): Boolean { askedCode = code; return allow }
            override fun paired(id: String, name: String, token: String) { pairs[id] = token }
            override fun pairEnded(id: String) = Unit
            override fun seen(id: String) = Unit
            override fun transferStarted(id: String) = Unit
            override fun transferEnded(id: String) = Unit
        })
        server.start(InetSocketAddress("127.0.0.1", 0))
    }

    @After fun stop() { server.stop(); root.deleteRecursively() }

    private fun pair(yes: Boolean = true): Pair<NearbyClient.PairResult, String> {
        var shown = ""
        val r = NearbyClient.pair(asker, "Asker", InetSocketAddress("127.0.0.1", server.port), sharer.id, NearbyClient.PairHandle(), { shown = it }, { yes })
        return r to shown
    }

    private fun send(who: NearbyIdentity, request: String): String =
        NearbyClient.connect(who, InetSocketAddress("127.0.0.1", server.port), sharer.id).use { s ->
            s.outputStream.write(request.toByteArray()); s.outputStream.flush()
            s.inputStream.bufferedReader().readText()
        }

    private fun auth() = "Authorization: Bearer ${pairs[asker.id]}\r\nConnection: close\r\n"

    @Test fun bothSidesSeeTheSameCodeAndToken() {
        val (r, shown) = pair()
        assertEquals(askedCode, shown)
        assertEquals(pairs[asker.id], (r as NearbyClient.PairResult.Paired).token)
    }

    @Test fun aNoOnEitherSideSavesNothing() {
        assertSame(NearbyClient.PairResult.Cancelled, pair(yes = false).first)
        allow = false
        assertSame(NearbyClient.PairResult.Declined, pair().first)
        assertTrue(pairs.isEmpty())
    }

    @Test fun strangersAndWrongTokensGetNothing() {
        pair()
        assertTrue(send(NearbyIdentity.create(), "GET /Internal/a%20b.txt HTTP/1.1\r\n${auth()}\r\n").startsWith("HTTP/1.1 403"))
        assertTrue(send(asker, "GET /Internal/a%20b.txt HTTP/1.1\r\n\r\n").startsWith("HTTP/1.1 403"))
        assertTrue(runCatching { NearbyClient.connect(asker, InetSocketAddress("127.0.0.1", server.port), "0".repeat(64)) }.isFailure)
    }

    @Test fun viewAndCopyOnlyUntilFullAccess() {
        pair()
        val delete = "DELETE /Internal/a%20b.txt HTTP/1.1\r\n${auth()}\r\n"
        server.stop(); server.start(InetSocketAddress("127.0.0.1", 0))
        assertTrue(readFirst(delete).startsWith("HTTP/1.1 403"))
        assertTrue(File(root, "a b.txt").exists())
        full = true
        assertTrue(readFirst(delete).startsWith("HTTP/1.1 204"))
        assertFalse(File(root, "a b.txt").exists())
    }

    @Test fun rangesAndEscapes() {
        pair()
        assertTrue(readFirst("GET /Internal/a%20b.txt HTTP/1.1\r\n${auth()}Range: bytes=2-4\r\n\r\n").let { it.startsWith("HTTP/1.1 206") && it.endsWith("234") })
        assertTrue(readFirst("GET /Internal/%2e%2e/x HTTP/1.1\r\n${auth()}\r\n").startsWith("HTTP/1.1 404"))
        assertEquals("/a%20b/%C3%A4%2B", NearbyServer.encodePath("/a b/ä+"))
        assertEquals("/a b/ä+", NearbyServer.decodePath("/a%20b/%C3%A4+"))
        assertNull(NearbyServer.decodePath("/a%2"))
    }

    private fun readFirst(request: String): String =
        NearbyClient.connect(asker, InetSocketAddress("127.0.0.1", server.port), sharer.id).use { s ->
            s.outputStream.write(request.toByteArray()); s.outputStream.flush()
            val b = ByteArray(8192)
            var n = 0
            s.soTimeout = 1500
            try { while (n < b.size) { val r = s.inputStream.read(b, n, b.size - n); if (r < 0) break; n += r } } catch (_: java.net.SocketTimeoutException) { }
            String(b, 0, n)
        }

    @Test fun remoteNamesAreRoutedToTheLocalPort() {
        val name = NearbyRemotes.remoteName("Red: Magic, 12", emptyList())
        assertEquals("Red Magic 12 (nearby)", name)
        assertEquals("Red Magic 12 2 (nearby)", NearbyRemotes.remoteName("Red Magic 12", listOf(name)))
        NearbyRemotes.names = setOf(name)
        NearbyRemotes.target = { NearbyRemotes.Target(5555, "tok") }
        val r = NearbyRemotes.routerFor(object : RcClient.Router {
            override fun route(fs: String) = fs
            override fun failed(fs: String) = Unit
            override fun configChanged() = Unit
        })
        assertEquals(":webdav,url=\"http://127.0.0.1:5555/\",vendor=rclone,bearer_token=tok:Games/x", r.route("$name:Games/x"))
        assertEquals("nas:a", r.route("nas:a"))
        assertEquals("/", r.route("/"))
        fun streams(dstFs: String, dst: String) = NearbyRemotes.tune(JSONObject().put("srcFs", "$name:").put("dstFs", dstFs).put("dstRemote", dst), JSONObject()).optInt("MultiThreadStreams")
        assertEquals(4, streams("/", "storage/emulated/0/x"))
        assertEquals(1, streams("/", "storage/7B7F-E3AA/x"))
        assertEquals(0, NearbyRemotes.tune(JSONObject().put("srcFs", "nas:"), JSONObject()).optInt("MultiThreadStreams"))
    }
}
