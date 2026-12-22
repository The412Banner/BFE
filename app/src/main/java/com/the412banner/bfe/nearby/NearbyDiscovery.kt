package com.the412banner.bfe.nearby

import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

/**
 * Finds other devices running BFE on the same network: each one broadcasts a small "I'm here" packet
 * every few seconds, only on the local addresses it is given. The packets are hints, not proof: who a
 * device really is gets checked by TLS when connecting. Pure JVM.
 */
class NearbyDiscovery(
    private val myId: String,
    private val port: Int = PORT,
    private val myName: () -> String,
    private val sharePort: () -> Int,
    /** This device's own LAN addresses (never mobile data). */
    private val addresses: () -> List<String>,
    private val onChange: (List<Seen>) -> Unit,
) {
    data class Seen(val id: String, val name: String, val address: InetSocketAddress, val at: Long)

    private val seen = ConcurrentHashMap<String, Seen>()
    private val answered = ConcurrentHashMap<String, Long>()
    @Volatile private var socket: DatagramSocket? = null

    @Synchronized
    @Throws(IOException::class)
    fun start() {
        if (socket != null) return
        val s = DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(this@NearbyDiscovery.port)) }
        socket = s
        thread("bfe-nearby-listen") { listen(s) }
        thread("bfe-nearby-hello") {
            var n = 0
            while (!s.isClosed) {
                broadcast(s, "hi")
                forgetOld()
                try { Thread.sleep(if (n++ < 5) 1_000 else BEACON_MS) } catch (e: InterruptedException) { break }
            }
        }
    }

    @Synchronized
    fun stop() {
        val s = socket ?: return
        socket = null
        // Networking isn't allowed on Android's main thread.
        thread("bfe-nearby-bye") { broadcast(s, "bye"); s.close() }
        seen.clear()
        onChange(emptyList())
    }

    fun find(id: String): InetSocketAddress? = seen[id]?.address

    private fun thread(name: String, block: () -> Unit) = Thread(block, name).apply { isDaemon = true; start() }

    private fun packet(kind: String) = JSONObject().put("bfe", 1).put("t", kind).put("id", myId).put("n", myName()).put("p", sharePort())
        .toString().toByteArray(Charsets.UTF_8)

    private fun broadcast(s: DatagramSocket, kind: String) {
        val b = packet(kind)
        for (to in broadcastAddresses()) runCatching { s.send(DatagramPacket(b, b.size, to, port)) }
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val mine = addresses().toSet()
        return runCatching {
            NetworkInterface.getNetworkInterfaces().toList().flatMap { it.interfaceAddresses }
                .filter { it?.address is Inet4Address && it.address.hostAddress in mine }.mapNotNull { it.broadcast }.distinct()
        }.getOrDefault(emptyList())
    }

    /** True when [a] is on one of this device's own local networks. */
    private fun isLocal(a: InetAddress): Boolean {
        val from = a.address.takeIf { it.size == 4 } ?: return false
        val mine = addresses().toSet()
        return runCatching {
            NetworkInterface.getNetworkInterfaces().toList().flatMap { it.interfaceAddresses }
                .filter { it?.address is Inet4Address && it.address.hostAddress in mine }
                .any { i ->
                    val own = i.address.address
                    (0 until i.networkPrefixLength.toInt().coerceIn(1, 32)).all { b -> ((own[b / 8].toInt() xor from[b / 8].toInt()) shr (7 - b % 8)) and 1 == 0 }
                }
        }.getOrDefault(false)
    }

    private fun listen(s: DatagramSocket) {
        val buf = ByteArray(2048)
        while (!s.isClosed) {
            try {
                val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                if (!isLocal(p.address)) continue
                val o = runCatching { JSONObject(String(p.data, 0, p.length, Charsets.UTF_8)) }.getOrNull() ?: continue
                val id = o.optString("id")
                if (o.optInt("bfe") != 1 || id == myId || !ID.matches(id)) continue
                if (o.optString("t") == "bye") { if (seen[id]?.address?.address == p.address) { seen -= id; publish() }; continue }
                val to = o.optInt("p")
                if (to !in 1024..65535 || (seen.size >= MAX_DEVICES && !seen.containsKey(id))) continue
                val new = Seen(id, NearbyPairing.cleanName(o.optString("n")), InetSocketAddress(p.address, to), System.currentTimeMillis())
                val old = seen.put(id, new)
                // Answer a newcomer directly, so it doesn't have to wait for the next broadcast.
                if (o.optString("t") == "hi" && new.at - (answered[id] ?: 0L) > 900 && (old == null || new.at - (answered[id] ?: 0L) > 10_000)) {
                    if (answered.size > 4 * MAX_DEVICES) answered.clear()
                    answered[id] = new.at
                    val b = packet("re")
                    runCatching { s.send(DatagramPacket(b, b.size, p.address, port)) }
                }
                if (old == null || old.name != new.name || old.address != new.address) publish()
            } catch (e: IOException) {
                if (s.isClosed) return
            }
        }
    }

    private fun forgetOld() {
        val limit = System.currentTimeMillis() - EXPIRE_MS
        if (seen.values.removeIf { it.at < limit }) publish()
    }

    private fun publish() { if (socket != null) onChange(seen.values.sortedBy { it.name.lowercase() }) }

    companion object {
        const val PORT = 45_873
        private const val BEACON_MS = 4_000L
        private const val EXPIRE_MS = 20_000L
        private const val MAX_DEVICES = 64
        private val ID = Regex("[0-9a-f]{64}")
    }
}
