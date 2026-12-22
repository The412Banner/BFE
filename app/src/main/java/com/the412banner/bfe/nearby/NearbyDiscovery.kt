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
 * Finds other devices running BFE on the same network. A [scan] broadcasts a small "I'm here" packet for
 * [SCAN_MS], only on the local addresses it is given; between scans nothing is sent, but another device's
 * scan is still heard and answered, so a device that turns up later appears by itself. The packets are hints, not proof: who a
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
    private val onScan: (Boolean) -> Unit = {},
) {
    data class Seen(val id: String, val name: String, val address: InetSocketAddress, val at: Long)

    private val seen = ConcurrentHashMap<String, Seen>()
    private val answered = ConcurrentHashMap<String, Long>()
    @Volatile private var socket: DatagramSocket? = null
    private val lock = Object()
    /** When the running (or next) scan began; 0 = none. Guarded by [lock]. */
    private var scanFrom = 0L

    @Synchronized
    @Throws(IOException::class)
    fun start() {
        if (socket != null) return
        val s = DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(this@NearbyDiscovery.port)) }
        socket = s
        thread("bfe-nearby-listen") { listen(s) }
        thread("bfe-nearby-scan") { while (socket === s) scanOnce(s) }
        scan()
    }

    /** Looks around for [SCAN_MS]. During a scan it starts the time over. */
    fun scan() = synchronized(lock) { scanFrom = System.currentTimeMillis(); lock.notifyAll() }

    private fun scanOnce(s: DatagramSocket) {
        synchronized(lock) { while (scanFrom == 0L && socket === s) lock.wait() }
        if (socket !== s) return
        onScan(true)
        var from: Long
        while (true) {
            synchronized(lock) {
                from = scanFrom
                if (System.currentTimeMillis() - from >= SCAN_MS) scanFrom = 0L
            }
            if (socket !== s) return
            if (synchronized(lock) { scanFrom } == 0L) break
            broadcast(s, "hi")
            Thread.sleep(1_000)
        }
        // Whoever didn't answer during the whole scan is gone.
        if (seen.values.removeIf { it.at < from }) publish()
        if (socket === s) onScan(false)
    }

    /** [id] didn't answer at its last address: drop it and look again. */
    fun lost(id: String) { if (seen.remove(id) != null) publish(); scan() }

    /** The network changed: every address is stale. */
    fun networkChanged() { seen.clear(); publish(); scan() }

    @Synchronized
    fun stop() {
        val s = socket ?: return
        socket = null
        synchronized(lock) { scanFrom = 0L; lock.notifyAll() }
        onScan(false)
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
                // Answer whoever is looking directly: this device may not be scanning itself.
                if (o.optString("t") == "hi" && new.at - (answered[id] ?: 0L) > 1_500) {
                    if (answered.size > 4 * MAX_DEVICES) answered.clear()
                    answered[id] = new.at
                    val b = packet("re")
                    runCatching { s.send(DatagramPacket(b, b.size, p.address, p.port)) }
                }
                if (old == null || old.name != new.name || old.address != new.address) publish()
            } catch (e: IOException) {
                if (s.isClosed) return
            }
        }
    }

    private fun publish() { if (socket != null) onChange(seen.values.sortedBy { it.name.lowercase() }) }

    companion object {
        const val PORT = 45_873
        const val SCAN_MS = 15_000L
        private const val MAX_DEVICES = 64
        private val ID = Regex("[0-9a-f]{64}")
    }
}
