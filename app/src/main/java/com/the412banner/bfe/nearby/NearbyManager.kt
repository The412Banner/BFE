package com.the412banner.bfe.nearby

import com.the412banner.bfe.i18n.L
import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import com.the412banner.bfe.cloud.CloudTransfers
import com.the412banner.bfe.core.StorageRoots
import com.the412banner.bfe.security.SecretVault
import com.the412banner.bfe.server.LanAddresses
import com.the412banner.bfe.server.ShareRoot
import com.the412banner.bfe.server.SharedFolder
import com.the412banner.bfe.server.VirtualFs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A device on the "Nearby devices" screen: one that is around now, or a paired one that isn't. */
data class NearbyDevice(
    val id: String,
    val name: String,
    val online: Boolean,
    val paired: Boolean,
    /** Its name in the file manager; empty until paired. */
    val remote: String = "",
    /** What it may see here: everything, or only [folders]. */
    val wholeStorage: Boolean = true,
    val folders: List<SharedFolder> = emptyList(),
    /** It may also add, change and delete files here. Only the user turns this on, after a warning. */
    val fullAccess: Boolean = false,
)

data class NearbyState(
    val enabled: Boolean = false,
    val name: String = "",
    val onNetwork: Boolean = true,
    /** Looking for devices right now ([NearbyManager.scan]). */
    val scanning: Boolean = false,
    val error: String? = null,
    val devices: List<NearbyDevice> = emptyList(),
    val incoming: Incoming? = null,
    val outgoing: Outgoing? = null,
    /** Devices copying from or to this one right now. */
    val sending: List<String> = emptyList(),
) {
    /** Another device asks to pair; [answered] = this user allowed it and the other one still has to confirm. */
    data class Incoming(val id: String, val name: String, val code: String, val answered: Boolean = false)
    /** This user asked to pair; [code] is null until the other device answered. */
    data class Outgoing(val id: String, val name: String, val code: String? = null, val confirmed: Boolean = false)
}

/**
 * "Nearby devices": finds other BFE devices on the same Wi-Fi, pairs with them and lets paired ones browse
 * and copy. Off until the user switches it on, and even then only findable while BFE is on the screen or a
 * copy is running. Never on mobile data.
 */
object NearbyManager {
    private const val TAG = "BFE_NEARBY"
    private const val PREFS = "bfe_nearby"
    private const val IDENTITY = "nearby.identity"
    private const val ANSWER_SECONDS = 60L
    /** How long after its last file a copying device still counts as busy (rclone pauses between files). */
    private const val QUIET_MS = 30_000L

    private val _state = MutableStateFlow(NearbyState())
    val state: StateFlow<NearbyState> = _state.asStateFlow()

    private lateinit var app: Application
    private val ctl = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "bfe-nearby-ctl").apply { isDaemon = true } }
    @Volatile private var started = 0
    @Volatile private var seen: List<NearbyDiscovery.Seen> = emptyList()
    @Volatile private var paired: List<NearbyDevice> = emptyList()
    private val tokens = ConcurrentHashMap<String, String>()
    private val proxies = ConcurrentHashMap<String, NearbyProxy>()
    @Volatile private var identity: NearbyIdentity? = null
    private var server: NearbyServer? = null
    @Volatile private var discovery: NearbyDiscovery? = null
    private var multicast: WifiManager.MulticastLock? = null
    @Volatile private var lan: List<String> = emptyList()

    private class Work { var running = 0; var last = 0L }
    private val work = HashMap<String, Work>()

    @Volatile private var answer: CompletableFuture<Boolean>? = null
    @Volatile private var myAnswer: CompletableFuture<Boolean>? = null
    @Volatile private var pairHandle: NearbyClient.PairHandle? = null
    private var refusals = 0
    @Volatile private var quietUntil = 0L

    private fun prefs() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private inline fun update(f: (NearbyState) -> NearbyState) = synchronized(this) { _state.value = f(_state.value) }

    fun install(a: Application) {
        app = a
        paired = load()
        NearbyRemotes.names = paired.map { it.remote }.toSet()
        NearbyRemotes.target = ::targetFor
        update { it.copy(enabled = prefs().getBoolean("enabled", false), name = deviceName()) }
        publish()
        a.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { started++; apply() }
            // A little later, so turning the screen or opening another BFE screen doesn't drop out of sight.
            override fun onActivityStopped(activity: Activity) { started--; applyLater(5) }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, out: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        ctl.scheduleWithFixedDelay({ runCatching { if (server != null || (state.value.enabled && started > 0)) reconcile() } }, 5, 5, TimeUnit.SECONDS)
    }

    // ── Settings ──

    fun setEnabled(on: Boolean) {
        prefs().edit().putBoolean("enabled", on).apply()
        update { it.copy(enabled = on, error = null) }
        if (!on) cancelPairing()
        apply()
    }

    fun setName(name: String) {
        prefs().edit().putString("name", name.trim()).apply()
        update { it.copy(name = deviceName()) }
        scan()   // tells the others
    }

    /** Looks for devices on this Wi-Fi for a few seconds. */
    fun scan() { discovery?.scan() }

    private fun deviceName(): String = NearbyPairing.cleanName(
        prefs().getString("name", null)?.takeIf { it.isNotBlank() }
            ?: runCatching { Settings.Global.getString(app.contentResolver, "device_name") }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: Build.MODEL.orEmpty(),
    )

    fun setAccess(id: String, wholeStorage: Boolean, folders: List<SharedFolder>) = change(id) { it.copy(wholeStorage = wholeStorage, folders = folders) }
    fun setFullAccess(id: String, on: Boolean) = change(id) { it.copy(fullAccess = on) }

    fun forget(id: String) {
        synchronized(this) { paired = paired.filter { it.id != id }; save() }
        tokens -= id
        proxies.remove(id)?.close()
        ctl.execute { runCatching { SecretVault.remove(app, tokenEntry(id)) } }
    }

    private fun change(id: String, f: (NearbyDevice) -> NearbyDevice) = synchronized(this) {
        paired = paired.map { if (it.id == id) f(it) else it }
        save()
    }

    private fun load(): List<NearbyDevice> = runCatching {
        val arr = JSONArray(prefs().getString("devices", "[]"))
        List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            val f = o.optJSONArray("folders") ?: JSONArray()
            NearbyDevice(
                o.getString("id"), o.getString("name"), online = false, paired = true, remote = o.getString("remote"),
                wholeStorage = o.optBoolean("whole", false),
                folders = List(f.length()) { j -> f.getJSONObject(j).let { SharedFolder(it.getString("path"), true, it.getString("label")) } },
                fullAccess = o.optBoolean("full", false),
            )
        }
    }.onFailure { Log.w(TAG, "Couldn't read the paired devices", it) }.getOrDefault(emptyList())

    private fun save() {
        val arr = JSONArray()
        paired.forEach { d ->
            val f = JSONArray()
            d.folders.forEach { f.put(JSONObject().put("path", it.path).put("label", it.label)) }
            arr.put(JSONObject().put("id", d.id).put("name", d.name).put("remote", d.remote).put("whole", d.wholeStorage).put("folders", f).put("full", d.fullAccess))
        }
        prefs().edit().putString("devices", arr.toString()).apply()
        NearbyRemotes.names = paired.map { it.remote }.toSet()
        publish()
    }

    /** Paired devices first, then the others that are around. */
    private fun publish() {
        val here = seen.associateBy { it.id }
        val known = paired.map { it.copy(online = it.id in here) }
        val ids = known.map { it.id }.toSet()
        val others = seen.filter { it.id !in ids }.map { NearbyDevice(it.id, it.name, online = true, paired = false) }
        update { it.copy(devices = known.sortedWith(compareBy({ d -> !d.online }, { d -> d.name.lowercase() })) + others) }
    }

    /** A paired device announces another name than the saved one: ask it over the paired connection and save that. */
    private fun refreshNames(around: List<NearbyDiscovery.Seen>) {
        around.filter { s -> paired.any { it.id == s.id && it.name != s.name } }.forEach { s ->
            if (!asking.add(s.id)) return@forEach
            Thread({
                try {
                    val name = NearbyClient.nameOf(me(), s.address, s.id, tokenOf(s.id) ?: return@Thread)
                    if (paired.any { it.id == s.id && it.name != name }) change(s.id) { it.copy(name = name) }
                } catch (e: Exception) {
                    Log.i(TAG, "Couldn't ask a paired device its name: ${e.message}")
                } finally {
                    asking -= s.id
                }
            }, "bfe-nearby-name").apply { isDaemon = true; start() }
        }
    }
    private val asking = ConcurrentHashMap.newKeySet<String>()

    private fun tokenEntry(id: String) = "nearby.token.$id"
    private fun tokenOf(id: String): String? = tokens[id]
        ?: runCatching { SecretVault.get(app, tokenEntry(id)) }.getOrNull()?.also { tokens[id] = it }

    private fun me(): NearbyIdentity = identity ?: synchronized(ctl) {
        identity ?: run {
            val saved = SecretVault.get(app, IDENTITY)?.let { t -> runCatching { NearbyIdentity.decode(t) }.getOrNull() }
            saved ?: NearbyIdentity.create().also { SecretVault.put(app, IDENTITY, it.encode()) }
        }.also { identity = it }
    }

    // ── Being visible ──

    private fun apply() { ctl.execute { runCatching { reconcile() } } }
    private fun applyLater(seconds: Long) { ctl.schedule({ runCatching { reconcile() } }, seconds, TimeUnit.SECONDS) }

    /** Starts or stops everything to match the switch, the screen and running copies. [ctl] thread only. */
    private fun reconcile() {
        val sending = busyIds()
        update { st -> st.copy(sending = sending.map { id -> paired.firstOrNull { it.id == id }?.name ?: L("A device") }) }
        val receiving = CloudTransfers.items.value.any { it.isActive && (it.remote in NearbyRemotes.names || NearbyRemotes.isNearby(it.srcFs) || NearbyRemotes.isNearby(it.dstFs)) }
        if (!state.value.enabled || !(started > 0 || sending.isNotEmpty() || receiving)) { shutDown(); return }
        val before = lan
        lan = LanAddresses.detect(app).map { it.ip }
        update { it.copy(onNetwork = lan.isNotEmpty()) }
        if (lan != before) discovery?.networkChanged()
        if (server != null) return
        try {
            val id = me()
            val s = NearbyServer(id, Sharing).also { it.start() }
            server = s
            if (multicast == null) multicast = runCatching {
                (app.getSystemService(Context.WIFI_SERVICE) as WifiManager).createMulticastLock("bfe:nearby").apply { setReferenceCounted(false); acquire() }
            }.getOrNull()
            discovery = NearbyDiscovery(id.id, myName = { state.value.name }, sharePort = { s.port }, addresses = { lan }, onChange = { seen = it; publish(); refreshNames(it) }, onScan = { on -> update { it.copy(scanning = on) } }).also { it.start() }
            update { it.copy(error = null) }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't start", e)
            shutDown()
            update { it.copy(error = L("Couldn't start: %1\$s", e.message ?: e.javaClass.simpleName)) }
        }
    }

    private fun shutDown() {
        discovery?.stop()
        discovery = null
        server?.stop()
        server = null
        multicast?.let { runCatching { it.release() } }
        multicast = null
        if (seen.isNotEmpty()) { seen = emptyList(); publish() }
        // The proxies stay: they cost one idle thread each, and a queued copy may still need its port.
    }

    // ── Sharing with paired devices ──

    private object Sharing : NearbyServer.Host {
        override fun allowed(local: InetAddress): Boolean = local.hostAddress in lan
        override fun deviceName(): String = state.value.name
        override fun access(id: String): NearbyServer.Access? {
            val d = paired.firstOrNull { it.id == id } ?: return null
            return NearbyServer.Access(tokenOf(id) ?: return null, filesFor(d))
        }

        override fun confirmPair(id: String, name: String, code: String): Boolean {
            // Only ask when someone is looking, and stop asking after repeated refusals.
            if (started <= 0 || state.value.outgoing != null || System.currentTimeMillis() < quietUntil) return false
            val f = CompletableFuture<Boolean>().also { answer = it }
            update { it.copy(incoming = NearbyState.Incoming(id, name, code)) }
            val yes = runCatching { f.get(ANSWER_SECONDS, TimeUnit.SECONDS) }.getOrDefault(false)
            answer = null
            if (yes) refusals = 0 else if (++refusals >= 3) { refusals = 0; quietUntil = System.currentTimeMillis() + 300_000 }
            update { it.copy(incoming = if (yes) it.incoming?.copy(answered = true) else null) }
            return yes
        }

        override fun paired(id: String, name: String, token: String) = remember(id, name, token)
        override fun pairEnded(id: String) = update { it.copy(incoming = it.incoming?.takeIf { i -> i.id != id }) }
        override fun seen(id: String) = Unit

        override fun transferStarted(id: String) {
            val first = synchronized(work) { work.isEmpty().also { work.getOrPut(id) { Work() }.running++ } }
            if (first) { apply(); NearbyService.start(app) }
        }

        override fun transferEnded(id: String) {
            synchronized(work) { work[id]?.let { it.running--; it.last = System.currentTimeMillis() } }
        }
    }

    /** Devices with a copy running, or one that only just ended. */
    private fun busyIds(): List<String> = synchronized(work) {
        val now = System.currentTimeMillis()
        work.entries.removeAll { it.value.running <= 0 && now - it.value.last > QUIET_MS }
        work.keys.toList()
    }

    internal fun isBusy(): Boolean = busyIds().isNotEmpty()

    @Volatile private var drives: List<ShareRoot> = emptyList()
    @Volatile private var drivesAt = 0L

    private fun filesFor(d: NearbyDevice): VirtualFs {
        val roots = if (d.wholeStorage) {
            val now = System.currentTimeMillis()
            if (now - drivesAt > 10_000) {
                drives = StorageRoots.list(app).filter { it.readable }.map { ShareRoot(it.label, it.dir, true) }
                drivesAt = now
            }
            drives
        } else d.folders.map { ShareRoot(it.label, File(it.path), true) }
        return VirtualFs.of(roots.map { it.copy(readOnly = !d.fullAccess) }, single = false)
    }

    // ── Pairing ──

    private fun remember(id: String, name: String, token: String) {
        SecretVault.put(app, tokenEntry(id), token)
        tokens[id] = token
        synchronized(this) {
            val old = paired.firstOrNull { it.id == id }
            // Pairing again starts from "view and copy" too: full access is only ever given by hand.
            val d = old?.copy(name = name, fullAccess = false)
                ?: NearbyDevice(id, name, online = true, paired = true, remote = NearbyRemotes.remoteName(name, paired.map { it.remote }))
            paired = paired.filter { it.id != id } + d
            save()
        }
    }

    /** This user's answer to another device's request. */
    fun answerIncoming(yes: Boolean) { answer?.complete(yes) }

    /** Asks device [d] to pair; the result is reported through [done] as a short message (null = nothing to say). */
    fun pair(d: NearbyDevice, done: (String?) -> Unit) {
        if (state.value.outgoing != null || state.value.incoming != null) return
        val to = discovery?.find(d.id) ?: run { done(L("%1\$s isn't answering", d.name)); return }
        val handle = NearbyClient.PairHandle().also { pairHandle = it }
        val mine = CompletableFuture<Boolean>().also { myAnswer = it }
        update { it.copy(outgoing = NearbyState.Outgoing(d.id, d.name)) }
        Thread({
            val message = try {
                val r = NearbyClient.pair(
                    me(), state.value.name, to, d.id, handle,
                    showCode = { c -> update { it.copy(outgoing = it.outgoing?.copy(code = c)) } },
                    confirmed = { runCatching { mine.get(ANSWER_SECONDS, TimeUnit.SECONDS) }.getOrDefault(false) },
                )
                when (r) {
                    is NearbyClient.PairResult.Paired -> { remember(d.id, r.name, r.token); L("Paired with %1\$s", r.name) }
                    NearbyClient.PairResult.Declined -> L("%1\$s said no or didn't answer", d.name)
                    NearbyClient.PairResult.Busy -> L("%1\$s is busy with another request", d.name)
                    NearbyClient.PairResult.Cancelled -> null
                }
            } catch (e: Exception) {
                Log.w(TAG, "Pairing failed", e)
                L("Couldn't pair with %1\$s", d.name)
            }
            myAnswer = null
            pairHandle = null
            update { it.copy(outgoing = null) }
            done(message)
        }, "bfe-nearby-pair").apply { isDaemon = true; start() }
    }

    /** This user checked that both codes are the same. */
    fun confirmOutgoing() {
        update { it.copy(outgoing = it.outgoing?.copy(confirmed = true)) }
        myAnswer?.complete(true)
    }

    fun cancelPairing() {
        myAnswer?.complete(false)
        pairHandle?.cancel()
        answer?.complete(false)
    }

    // ── Reaching a paired device ──

    private fun targetFor(remote: String): NearbyRemotes.Target? {
        val d = paired.firstOrNull { it.remote == remote } ?: return null
        val token = tokenOf(d.id) ?: throw IOException("nearby-unpaired")
        val p = synchronized(proxies) { proxies.getOrPut(d.id) { NearbyProxy(me(), d.id, ::locate) { id -> discovery?.lost(id) } } }
        return NearbyRemotes.Target(p.port, token)
    }

    /** Where [id] is now; gives a device that just dropped off the Wi-Fi a few seconds to come back. */
    private fun locate(id: String): InetSocketAddress? {
        val until = System.currentTimeMillis() + 5_000
        if (discovery?.find(id) == null) scan()
        while (state.value.enabled) {
            discovery?.find(id)?.let { return it }
            if (System.currentTimeMillis() > until) return null
            Thread.sleep(200)
        }
        return null
    }
}
