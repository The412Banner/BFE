package com.the412banner.bfe.nearby

import com.the412banner.bfe.cloud.RcClient
import com.the412banner.bfe.cloud.RemoteHosts
import org.json.JSONObject

/**
 * Makes a paired device look like any other remote to the file manager and the transfer service: they use
 * its name ("Red Magic (nearby):Movies"), and just before a call reaches rclone the name is replaced by a
 * WebDAV address on this phone ([NearbyProxy]). Nothing is written to rclone's config. Pure JVM.
 */
object NearbyRemotes {
    class Target(val port: Int, val token: String)

    /** Every paired device's remote name, whether or not it is around. */
    @Volatile var names: Set<String> = emptySet()

    /** The local end for a remote name (started on first use); null when it isn't a nearby device. */
    @Volatile var target: (String) -> Target? = { null }

    /** "Red Magic" → "Red Magic (nearby)", without characters that mean something in a remote path. */
    fun remoteName(device: String, taken: Collection<String>): String {
        val base = device.filter { it !in ",:/\\\"'{}" }.trim().ifEmpty { "Device" }
        var name = "$base (nearby)"
        var i = 2
        while (taken.any { it.equals(name, ignoreCase = true) }) name = "$base ${i++} (nearby)"
        return name
    }

    fun isNearby(fs: String): Boolean = RemoteHosts.remoteOf(fs)?.let { it in names } == true

    fun routerFor(next: RcClient.Router): RcClient.Router = object : RcClient.Router {
        override fun route(fs: String): String {
            if (!isNearby(fs)) return next.route(fs)
            val name = RemoteHosts.remoteOf(fs)!!
            val t = target(name) ?: return next.route(fs)
            return ":webdav,url=\"http://127.0.0.1:${t.port}/\",vendor=rclone,bearer_token=${t.token}" + fs.substring(name.length)
        }
        override fun failed(fs: String) { if (!isNearby(fs)) next.failed(fs) }
        override fun configChanged() = next.configChanged()
    }

    /**
     * Copies from a nearby device read each big file over several connections at once. Not onto an SD card
     * or USB drive: starting a file in several places makes those fill the whole gap with zeros first.
     */
    fun tune(params: JSONObject, config: JSONObject): JSONObject {
        if (!isNearby(params.optString("srcFs"))) return config
        val to = "/" + (params.optString("dstFs") + "/" + params.optString("dstRemote")).trim('/')
        val removable = to.startsWith("/storage/") && !to.startsWith("/storage/emulated/") && !to.startsWith("/storage/self/")
        return config.put("MultiThreadSet", true).put("MultiThreadStreams", if (removable) 1 else 4)
    }
}
