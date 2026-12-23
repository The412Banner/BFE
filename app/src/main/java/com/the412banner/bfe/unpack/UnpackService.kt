package com.the412banner.bfe.unpack

import com.the412banner.bfe.i18n.L
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.the412banner.bfe.MainActivity
import com.the412banner.bfe.UnpackArchiveActivity
import com.the412banner.bfe.core.StringUtils
import com.the412banner.bfe.util.ErrorLog
import com.the412banner.bfe.util.IncomingFile
import java.io.File

/**
 * Foreground service that runs archive extractions to completion, surviving the app going to
 * background for the hour-or-two a big repack takes. Each job has its own worker thread, engine
 * process, progress in [UnpackManager] and notification with Pause / Cancel. A few run side by side
 * ([UnpackManager.limit]); the rest, and jobs that touch the same files, wait ([UnpackSchedule]).
 *
 * Modelled on the download foreground service; kept separate because a
 * download and an unpack can legitimately run at once and want distinct notifications.
 */
class UnpackService : Service() {

    companion object {
        private const val TAG = "UnpackService"
        private const val CHANNEL_ID = "unpack_channel"
        private const val NOTIFICATION_ID = 9003
        private val JOB_NOTIFICATIONS = 200_000..299_999
        private val COPYING: String get() = L("Copying into BFE…")

        const val ACTION_START = "com.the412banner.bfe.unpack.START"
        const val ACTION_CANCEL = "com.the412banner.bfe.unpack.CANCEL"
        // Background "Extract to ./<Archive name>/" requests (see QuickExtractActivity) + live controls.
        const val ACTION_QUICK = "com.the412banner.bfe.unpack.QUICK"
        const val ACTION_PAUSE = "com.the412banner.bfe.unpack.PAUSE"
        const val ACTION_RESUME = "com.the412banner.bfe.unpack.RESUME"
        const val ACTION_CANCEL_ALL = "com.the412banner.bfe.unpack.CANCEL_ALL"
        const val EXTRA_ARCHIVE = "archive"
        // GOG DLC batch: several InnoSetup installers (base + DLC setups) extracted back-to-back into
        // one destination. When present it supersedes EXTRA_ARCHIVE; element 0 is the primary/base.
        const val EXTRA_ARCHIVES = "archives"
        const val EXTRA_DEST = "dest"
        const val EXTRA_MMT = "mmt"
        const val EXTRA_BUFFER = "buffer"
        const val EXTRA_IS_INNO = "isInno"
        const val EXTRA_TOTAL_SIZE = "totalSize"
        const val EXTRA_ENGINE = "engine"   // "7z" | "inno" | "unarc" | "unarc-layers" | "extra" (ExtraFormats) | "inplace" (SpaceSaver)
        // OTA payload.bin: the partitions to write out (engine "extra"); absent = every extractable one.
        const val EXTRA_PARTS = "parts"
        // Space-saving unpack: delete as it goes even while there is room (bfecut --eager).
        const val EXTRA_SPACE_EAGER = "spaceEager"
        // The job Pause / Resume / Cancel is for; absent = all of them.
        const val EXTRA_JOB = "job"

        /** One request, from being asked for to its end. [spec] is null until a handed-over file has been looked at. */
        private class Job(val id: Long, val name: String, val path: String?, val uri: Uri?, var spec: UnpackJob?) {
            @Volatile var cancelled = false
            @Volatile var paused = false
            /** Engine processes it started (some formats use more than one). */
            val procs = java.util.concurrent.CopyOnWriteArrayList<Process>()

            fun claim(): Claim {
                fun real(p: String) = runCatching { File(p).canonicalPath }.getOrDefault(p)
                val sp = spec
                return Claim(
                    sources = (sp?.archives ?: listOfNotNull(path)).map(::real),
                    dest = sp?.dest?.let(::real),
                    alone = sp?.engine == SpaceSaver.ENGINE,
                )
            }
        }

        // Process-static so the controls work whichever service instance gets them. All under [lock].
        private val running = LinkedHashMap<Long, Job>()
        private val waiting = ArrayList<Job>()
        private val lock = Any()
        private val ids = java.util.concurrent.atomic.AtomicLong(1)
        // Each finished / failed / refused job keeps its own notification; the ongoing one moves on.
        private val terminalIds = java.util.concurrent.atomic.AtomicInteger(9100)

        // Pause = SIGSTOP the engine process (7zz / innoextract / unarc / the ExtraFormats tools),
        // resume = SIGCONT. The in-app EGG / OTA decoders wait on the job's flag instead.
        private const val SIGKILL = 9
        private const val SIGCONT = 18
        private const val SIGSTOP = 19
        private const val FAST = android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY
        private const val NORMAL = android.os.Process.THREAD_PRIORITY_DEFAULT
        // bfecut (space-saving unpack) is safe to kill at any moment: its journal resumes the job.
        private val ENGINE_BINARIES = listOf("lib7zz.so", "libinnoextract.so", "libunarc.so", Unarc.LAYERS_BINARY, SpaceSaver.BINARY) + ExtraFormats.TOOL_BINARIES

        /** Whether a new request would have to wait for its turn. */
        fun isBusy(ctx: Context): Boolean = synchronized(lock) { running.size >= UnpackManager.limit(ctx) }

        /**
         * Queues [uri] (a file another app handed over) for a background extraction with default
         * settings; progress, controls and the result live in notifications only. The read grant on
         * [uri] is passed on to the service with the intent.
         */
        fun enqueue(ctx: Context, uri: Uri) {
            val i = Intent(ctx, UnpackService::class.java).apply {
                action = ACTION_QUICK
                data = uri
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun start(
            ctx: Context, archive: String, dest: String, mmt: Int, bufferBytes: Int, isInno: Boolean, totalSize: Long,
            engine: String = "7z", parts: List<String>? = null, spaceEager: Boolean = false,
        ) {
            val app = ctx.applicationContext
            val i = Intent(app, UnpackService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_ARCHIVE, archive)
                putExtra(EXTRA_DEST, dest)
                putExtra(EXTRA_MMT, mmt)
                putExtra(EXTRA_BUFFER, bufferBytes)
                putExtra(EXTRA_IS_INNO, isInno)
                putExtra(EXTRA_TOTAL_SIZE, totalSize)
                putExtra(EXTRA_ENGINE, engine)
                parts?.let { putStringArrayListExtra(EXTRA_PARTS, ArrayList(it)) }
                putExtra(EXTRA_SPACE_EAGER, spaceEager)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) app.startForegroundService(i) else app.startService(i)
        }

        /**
         * Extract several InnoSetup installers ([archives], base game first, then DLC setups) one after
         * another into the SAME [dest] — the GOG DLC auto-batch. [totalSize] is the combined `.bin`
         * payload of the whole folder so the one progress bar climbs across the entire batch.
         */
        fun startBatch(ctx: Context, archives: List<String>, dest: String, totalSize: Long) {
            val app = ctx.applicationContext
            val i = Intent(app, UnpackService::class.java).apply {
                action = ACTION_START
                putStringArrayListExtra(EXTRA_ARCHIVES, ArrayList(archives))
                putExtra(EXTRA_ARCHIVE, archives.firstOrNull() ?: "")
                putExtra(EXTRA_DEST, dest)
                putExtra(EXTRA_MMT, 1)
                putExtra(EXTRA_BUFFER, ReadBuffer.MB1.bytes)
                putExtra(EXTRA_IS_INNO, true)
                putExtra(EXTRA_TOTAL_SIZE, totalSize)
                putExtra(EXTRA_ENGINE, "inno")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) app.startForegroundService(i) else app.startService(i)
        }

        /** Stops job [id], or takes it out of the queue. */
        fun cancel(ctx: Context, id: Long) {
            val app = ctx.applicationContext
            app.startService(Intent(app, UnpackService::class.java).apply { action = ACTION_CANCEL; putExtra(EXTRA_JOB, id) })
        }
    }

    // Held for the whole extraction so the CPU keeps running with the screen off — screen-off CPU
    // suspend is the main reason a long background extraction appears to "pause". Balanced by a
    // finally in the worker thread AND onDestroy, so it can never leak.
    @Volatile private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        AppFront.onChange = ::onFrontChanged
        // BFE was killed while several ran: only the service's own notification goes away with it.
        synchronized(lock) {
            if (running.isEmpty()) {
                val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                nm.activeNotifications.filter { it.id in JOB_NOTIFICATIONS }.forEach { nm.cancel(it.id) }
            }
        }
    }

    /** Awake while any job is working (not when all are paused). */
    private fun updateWakeLock() = synchronized(lock) {
        if (running.values.any { !it.paused }) acquireWakeLock() else releaseWakeLock()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bfe:unpack").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
    }

    /** (file count, total bytes) of everything under [dir]; (0, 0) if it can't be walked. */
    private fun measureDir(dir: File): Pair<Int, Long> = runCatching {
        var c = 0; var b = 0L
        dir.walkTopDown().forEach { if (it.isFile) { c++; b += it.length() } }
        c to b
    }.getOrDefault(0 to 0L)

    /**
     * A running destination-size poller plus the baseline it subtracts. [baseCount]/[baseBytes] are
     * what was ALREADY in the destination when the job started, so progress reflects only what this
     * job adds — see [startDestPoller].
     */
    private class DestPoll(
        val polling: java.util.concurrent.atomic.AtomicBoolean,
        val thread: Thread,
        val baseCount: Int,
        val baseBytes: Long,
    )

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        // START_STICKY restart re-delivers a null intent. The worker thread and the 7zz process died
        // with the old process (7-Zip extraction isn't resumable), and our process-static state reset
        // to IDLE, so there is nothing to resume — clear any stale notification and stop cleanly. The
        // wake lock + battery-optimisation exemption are what prevent this kill in the first place.
        if (intent == null || intent.action == null) {
            stopIfIdle()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_CANCEL, ACTION_CANCEL_ALL -> {
                forJobs(intent) { job ->
                    job.cancelled = true
                    // External layers run as unarc → sh → libbfeext → precomp; destroy() only reaches unarc.
                    signalEngines(job, SIGKILL)
                    job.procs.forEach { runCatching { it.destroy() } }
                    // A stopped process only acts on the kill once it runs again.
                    if (job.paused) { signalEngines(job, SIGCONT); job.paused = false }
                }
                Log.i(TAG, "Cancel requested (${intent.action})")
                stopIfIdle()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                forJobs(intent, alsoWaiting = false) { job ->
                    if (!job.paused) {
                        job.paused = true
                        signalEngines(job, SIGSTOP)
                        UnpackManager.update(job.id) { it.copy(paused = true) }
                        refresh(job.id)
                    }
                }
                updateWakeLock()
                stopIfIdle()
                return START_NOT_STICKY
            }
            ACTION_RESUME -> {
                forJobs(intent, alsoWaiting = false) { job ->
                    if (job.paused) {
                        job.paused = false
                        updateWakeLock()
                        signalEngines(job, SIGCONT)
                        UnpackManager.update(job.id) { it.copy(paused = false) }
                        refresh(job.id)
                    }
                }
                stopIfIdle()
                return START_NOT_STICKY
            }
            ACTION_QUICK -> {
                val uri = intent.data
                if (uri == null) {
                    stopIfIdle()
                    return START_NOT_STICKY
                }
                val path = if (uri.scheme == "file") uri.path else null
                val name = path?.let { File(it).name } ?: IncomingFile.meta(this, uri).name
                submit(Job(ids.getAndIncrement(), name, path, uri, null))
                return START_STICKY
            }
            ACTION_START -> {
                val archive = intent.getStringExtra(EXTRA_ARCHIVE)
                val dest = intent.getStringExtra(EXTRA_DEST)
                // A GOG DLC batch arrives as EXTRA_ARCHIVES (base first); a normal job as EXTRA_ARCHIVE.
                val archives = intent.getStringArrayListExtra(EXTRA_ARCHIVES)?.takeIf { it.isNotEmpty() } ?: listOfNotNull(archive)
                if (archives.isEmpty() || dest == null) { stopIfIdle(); return START_NOT_STICKY }
                val spec = UnpackJob(
                    archives = archives,
                    dest = dest,
                    mmt = intent.getIntExtra(EXTRA_MMT, 1),
                    bufferBytes = intent.getIntExtra(EXTRA_BUFFER, ReadBuffer.MB1.bytes),
                    isInno = intent.getBooleanExtra(EXTRA_IS_INNO, false),
                    totalSize = intent.getLongExtra(EXTRA_TOTAL_SIZE, 0L),
                    engine = intent.getStringExtra(EXTRA_ENGINE) ?: "7z",
                    parts = intent.getStringArrayListExtra(EXTRA_PARTS),
                    spaceEager = intent.getBooleanExtra(EXTRA_SPACE_EAGER, false),
                )
                submit(Job(ids.getAndIncrement(), File(archives.first()).name, archives.first(), null, spec))
                return START_STICKY
            }
        }
        stopIfIdle()
        return START_NOT_STICKY
    }

    // ── Which job runs when ──

    /** Puts [job] in line and starts whatever may start. */
    private fun submit(job: Job) {
        synchronized(lock) {
            // A second tap on the same request (same archive, same folder) changes nothing.
            val same = job.spec?.let { sp -> (running.values + waiting).any { it.spec?.archives == sp.archives && it.spec?.dest == sp.dest } } == true
            if (!same) {
                UnpackManager.put(
                    UnpackState(
                        id = job.id, phase = UnpackPhase.WAITING, archivePath = job.path ?: "", archiveName = job.name,
                        destPath = job.spec?.dest ?: "", isInno = job.spec?.isInno ?: false, engine = job.spec?.engine ?: "7z",
                    ),
                )
                waiting += job
            }
            startWaiting()
            // Foreground within seconds of startForegroundService, whether it runs now or waits.
            showForeground()
        }
    }

    /** Runs [block] for the job named in [intent], or for every job. A waiting job that was cancelled leaves the line. */
    private fun forJobs(intent: Intent, alsoWaiting: Boolean = true, block: (Job) -> Unit) {
        val id = intent.getLongExtra(EXTRA_JOB, 0L)
        synchronized(lock) {
            if (alsoWaiting) {
                for (job in waiting.filter { id == 0L || it.id == id }) {
                    block(job)
                    waiting.remove(job)
                    UnpackManager.update(job.id) { it.copy(phase = UnpackPhase.CANCELLED) }
                }
            }
            running.values.filter { id == 0L || it.id == id }.forEach(block)
            if (running.isNotEmpty()) showForeground()
        }
    }

    /** Starts every waiting job that may run now. Caller holds [lock]. */
    private fun startWaiting() {
        val next = UnpackSchedule.startable(running.values.map { it.claim() }, waiting.map { it.claim() }, UnpackManager.limit(this))
            .map { waiting[it] }
        for (job in next) {
            waiting.remove(job)
            running[job.id] = job
            UnpackManager.update(job.id) { it.copy(phase = UnpackPhase.LISTING) }
        }
        updateWakeLock()
        for (job in next) Thread({ runJob(job) }, "unpack-${job.id}").start()
    }

    /** A job's whole life on its worker thread. */
    private fun runJob(job: Job) {
        try {
            if (job.spec == null && !prepare(job)) return
            synchronized(lock) {
                // Only now is it known where a handed-over file goes: it may have to wait after all.
                val mine = job.claim()
                if (!job.cancelled && running.values.any { it.id != job.id && UnpackSchedule.conflicts(it.claim(), mine) }) {
                    running.remove(job.id)
                    cancelJobNotification(job.id)
                    waiting.add(0, job)
                    UnpackManager.update(job.id) { it.copy(phase = UnpackPhase.WAITING) }
                    return
                }
            }
            runExtraction(job)
        } catch (t: Throwable) {
            Log.e(TAG, "unpack ${job.id} failed", t)
            UnpackManager.update(job.id) {
                if (it.isActive) it.copy(phase = UnpackPhase.ERROR, errorTail = t.message ?: t.javaClass.simpleName) else it
            }
        } finally {
            synchronized(lock) {
                running.remove(job.id)
                cancelJobNotification(job.id)
                startWaiting()
                if (running.isEmpty()) stopIfIdle() else showForeground()
            }
        }
    }

    /** Ends the service when nothing runs or waits. */
    private fun stopIfIdle() = synchronized(lock) {
        if (running.isEmpty() && waiting.isEmpty()) {
            releaseWakeLock()
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
            // Only stops when no newer start arrived meanwhile (a request added at the last moment).
            stopSelf(lastStartId)
        }
    }

    private fun runExtraction(job: Job) {
        val spec = job.spec ?: return
        val archives = spec.archives.map { File(it) }
        val destDir = File(spec.dest)
        val mmt = spec.mmt
        val buffer = spec.bufferBytes
        val isInno = spec.isInno
        val totalSize = spec.totalSize
        val engine = spec.engine
        fun update(block: (UnpackState) -> UnpackState) = UnpackManager.update(job.id, block)
        // Android drops notification updates that come too fast, and several jobs share its limit.
        var painted = 0L
        var paintedPhase: UnpackPhase? = null
        fun refresh() {
            val now = SystemClock.elapsedRealtime()
            val phase = UnpackManager.get(job.id)?.phase
            if (phase == paintedPhase && now - painted < 500) return
            painted = now
            paintedPhase = phase
            refresh(job.id)
        }
        val ctx = applicationContext
        // The primary (base-game) installer drives the state's name/path; the rest are DLC siblings
        // extracted into the same destDir after it (inno batch only).
        val archive = archives.first()
        val batchTotal = if (isInno) archives.size else 1
        // Speed/ETA and the reported size track the DATA the engine reads. For an InnoSetup installer
        // that is the Setup-*.bin payload total (passed in), not the small Setup.exe.
        val dataSize = if (totalSize > 0) totalSize else archive.length()
        val startMs = SystemClock.elapsedRealtime()

        UnpackManager.put(
            UnpackState(
                id = job.id,
                paused = job.paused,
                phase = UnpackPhase.LISTING,
                archivePath = archive.absolutePath,
                archiveName = archive.name,
                destPath = destDir.absolutePath,
                archiveSize = dataSize,
                isInno = isInno,
                engine = engine,
                batchTotal = batchTotal,
            )
        )
        refresh()
        com.the412banner.bfe.util.FullUnpackLog.begin(
            ctx, archives.joinToString(" + ") { it.absolutePath }, destDir.absolutePath, engine,
        )
        // FreeArc: the layers of each block, for the logs (layer names and settings are no personal detail).
        val arcInfo = if (engine == Unarc.ENGINE || engine == Unarc.ENGINE_LAYERS) FreeArcInfo.read(archive) else null
        val layerSummary = arcInfo?.let { RepackLayers.summary(RepackLayers.analyze(it)) }
        layerSummary?.let { com.the412banner.bfe.util.FullUnpackLog.line("[BFE] layers: $it") }
        // Every block's full chain with its settings (dictionary sizes, threads…): what a decode failure needs.
        arcInfo?.blocks?.forEachIndexed { i, b ->
            com.the412banner.bfe.util.FullUnpackLog.line("[BFE] block ${i + 1}: ${b.compressor} (${b.files} files, ${b.packedSize} bytes packed)")
        }
        val chains = arcInfo?.blocks?.map { it.compressor }?.distinct()?.take(8)?.joinToString(" | ")

        // engine: "unarc" = FreeArc native, "unarc-layers" = FreeArc with external layers (precomp…),
        // "inno" = innoextract (standard-Inno/GOG), "extra" = the
        // ExtraFormats engines (lzip/lzop/LZ4/ECM/ALZ/EGG/ACE/LZX/OTA payload), else 7-Zip.
        val isExtra = engine == ExtraFormats.ENGINE
        val isInplace = engine == SpaceSaver.ENGINE
        val extraProbe = if (isExtra) ExtraFormats.probe(ctx, archive) else null
        val info = if (isInno || isExtra || isInplace) null else SevenZip.list(ctx, archive)
        update {
            it.copy(
                phase = UnpackPhase.EXTRACTING,
                archiveType = when {
                    engine == Unarc.ENGINE -> L("FreeArc repack")
                    engine == Unarc.ENGINE_LAYERS -> L("FreeArc repack (with extra layers)")
                    isInno -> L("InnoSetup installer")
                    isExtra -> extraProbe?.typeLabel
                    isInplace -> L("Space-saving unpack")
                    else -> info?.type
                },
            )
        }
        refresh()

        // Speed/ETA: the engine reports percent, not bytes, so processed-bytes = percent/100 *
        // source size — genuine read throughput of the source, smoothed with a light EMA.
        var lastTick = SystemClock.elapsedRealtime()
        var lastBytes = 0L
        var emaBps = 0L
        var files = 0
        val size = dataSize.coerceAtLeast(1L)

        fun pushProgress(percent: Int, currentFile: String?) {
            val now = SystemClock.elapsedRealtime()
            val bytes = (size * percent / 100).coerceIn(0, size)
            if (now - lastTick >= 500) {
                val dt = (now - lastTick).coerceAtLeast(1)
                val inst = ((bytes - lastBytes) * 1000 / dt).coerceAtLeast(0)
                emaBps = if (emaBps == 0L) inst else (emaBps * 2 + inst) / 3
                lastTick = now
                lastBytes = bytes
            }
            val eta = if (emaBps > 0) (size - bytes) / emaBps else -1L
            update {
                it.copy(
                    phase = UnpackPhase.EXTRACTING, percent = percent,
                    currentFile = currentFile ?: it.currentFile,
                    bytesProcessed = bytes, speedBps = emaBps, etaSeconds = eta,
                    elapsedMs = now - startMs, filesExtracted = files,
                )
            }
            refresh()
        }

        // The ExtraFormats engines report bytes against their own total (input bytes for the
        // single-stream tools, output bytes for EGG / the destination pollers, payload bytes for an
        // OTA); they can fire per chunk and from a poller thread, so repaint only when the percent
        // moves or every 500 ms.
        val byteLock = Any()
        var lastPaint = 0L
        var lastPct = -1
        fun pushBytes(done: Long, total: Long) = synchronized(byteLock) {
            val now = SystemClock.elapsedRealtime()
            val tot = total.coerceAtLeast(1L)
            val bytes = done.coerceIn(0L, tot)
            val pct = (bytes * 100 / tot).toInt()
            if (pct == lastPct && now - lastPaint < 500) return@synchronized
            if (now - lastTick >= 500) {
                val inst = ((bytes - lastBytes) * 1000 / (now - lastTick).coerceAtLeast(1)).coerceAtLeast(0)
                emaBps = if (emaBps == 0L) inst else (emaBps * 2 + inst) / 3
                lastTick = now
                lastBytes = bytes
            }
            lastPct = pct
            lastPaint = now
            val eta = if (emaBps > 0) (tot - bytes) / emaBps else -1L
            update {
                it.copy(
                    phase = UnpackPhase.EXTRACTING, percent = pct, bytesProcessed = bytes,
                    speedBps = emaBps, etaSeconds = eta, elapsedMs = now - startMs,
                )
            }
            refresh()
        }

        // Destination-size polling shared by the FreeArc and innoextract paths (their engines don't
        // report a usable overall percent). It measures what THIS job adds to destDir: a baseline of
        // whatever was already there is subtracted — a previous or partial extract of the same game,
        // or the installer itself sitting inside the target folder. Without the baseline the very
        // first tick already sees gigabytes, so the bar reads 100% / ETA 0s from the start and never
        // moves while the file count keeps climbing (user-reported on a Fallout NV re-extract).
        fun startDestPoller(total: Long, threadName: String): DestPoll {
            val (baseCount, baseBytes) = measureDir(destDir)
            val polling = java.util.concurrent.atomic.AtomicBoolean(true)
            val tot = total.coerceAtLeast(1L)
            val t = Thread {
                var pLastB = 0L; var pLastT = SystemClock.elapsedRealtime(); var pEma = 0L
                while (polling.get()) {
                    runCatching { Thread.sleep(2500) }
                    val (count, bytes) = measureDir(destDir)
                    val written = (bytes - baseBytes).coerceAtLeast(0L)
                    val added = (count - baseCount).coerceAtLeast(0)
                    val now = SystemClock.elapsedRealtime()
                    val dt = (now - pLastT).coerceAtLeast(1)
                    val inst = ((written - pLastB) * 1000 / dt).coerceAtLeast(0)
                    pEma = if (pEma == 0L) inst else (pEma * 2 + inst) / 3
                    pLastB = written; pLastT = now
                    val pct = (written * 100 / tot).toInt().coerceIn(0, 100)
                    val eta = if (pEma > 0) (tot - written).coerceAtLeast(0) / pEma else -1L
                    files = added
                    update {
                        it.copy(
                            phase = UnpackPhase.EXTRACTING, percent = pct,
                            bytesProcessed = written, speedBps = pEma, etaSeconds = eta,
                            elapsedMs = now - startMs, filesExtracted = added,
                        )
                    }
                    refresh()
                }
            }.also { it.name = threadName; it.start() }
            return DestPoll(polling, t, baseCount, baseBytes)
        }
        /** Files this job added to destDir (final tally after the engine exits). */
        fun addedFiles(poll: DestPoll): Int = (measureDir(destDir).first - poll.baseCount).coerceAtLeast(0)

        var inplaceError: String? = null
        val result = runCatching {
            if (isInplace) {
                // Unpacks and frees the download as it goes. Progress = bytes written against the
                // unpacked total (or the download freed, when the total isn't known up front).
                val (baseCount, _) = measureDir(destDir)
                update { it.copy(currentFile = L("Checking the download before anything is deleted…")) }
                refresh()
                val r = SpaceSaver.run(
                    ctx, archive, destDir, verify = true, eager = spec.spaceEager,
                    onProgress = { p ->
                        update { it.copy(freedBytes = p.freed, currentFile = p.file ?: it.currentFile) }
                        if (p.totalOut > 0) pushBytes(p.out, p.totalOut) else pushBytes(p.freed, dataSize)
                    },
                    onPhase = { },
                    onProcess = { started(job, it) },
                )
                files = (measureDir(destDir).first - baseCount).coerceAtLeast(0)
                if (r.exitCode != 0) inplaceError = SpaceSaver.explain(r.errorCode, r.message)
                SevenZip.Result(if (r.exitCode == 0) 0 else 2, inplaceError ?: r.tail.takeLast(600))
            } else if (isExtra) {
                val r = ExtraFormats.extract(
                    ctx, archive, destDir, spec.parts?.toSet(), extraProbe?.totalBytes ?: 0L,
                    object : ExtractSink {
                        override fun onBytes(done: Long, total: Long) = pushBytes(done, total)
                        override fun onFile(name: String) { update { it.copy(currentFile = name) } }
                    },
                    onProcess = { started(job, it) },
                    // The in-app decoders poll this between chunks: it holds them while paused.
                    cancelled = {
                        while (job.paused && !job.cancelled) Thread.sleep(200)
                        job.cancelled
                    },
                )
                files = r.files
                SevenZip.Result(if (r.exitCode == 0) 0 else 2, r.tail)
            } else if (engine == Unarc.ENGINE || engine == Unarc.ENGINE_LAYERS) {
                // FreeArc: unarc block-buffers stdout, so drive progress by POLLING the destination
                // size against the total from `unarc l` (140 GB-class). Speed/ETA from the byte delta.
                val unarcTotal = Unarc.list(ctx, archive)?.totalBytes?.takeIf { it > 0 } ?: dataSize
                update { it.copy(archiveSize = unarcTotal) }
                val layers = if (engine == Unarc.ENGINE_LAYERS) Unarc.prepareLayers(ctx, archive, destDir) else null
                val poll = startDestPoller(unarcTotal, "unarc-poller")
                val r = Unarc.extract(
                    ctx, archive, destDir,
                    listener = { name -> update { it.copy(currentFile = name) } },
                    onProcess = { started(job, it) },
                    layers = layers,
                )
                poll.polling.set(false)
                runCatching { poll.thread.join(3000) }
                if (r.exitCode == 0) files = addedFiles(poll)
                SevenZip.Result(if (r.exitCode == 0) 0 else 2, r.stderrTail)
            } else if (isInno) {
                // innoextract's --progress percent is unreliable for GOG multi-part installers: it
                // sawtooths ~0-9 (per-chunk, not overall) instead of climbing 0-100, which made the
                // bar look deceiving. Drive progress the same way as the FreeArc path — POLL the
                // destination size against the payload total. innoextract still does the extraction;
                // we just ignore its percent for the bar.
                val poll = startDestPoller(dataSize, "inno-poller")
                // Run each installer — base game first, then any auto-detected DLC setups — into the
                // SAME destDir so the DLC files overlay the base install. The single poller above
                // spans the whole batch because it measures cumulative dest size, not per-installer.
                var primaryExit = 0
                var stderrTail = ""
                var dlcFailed = 0
                for ((idx, installer) in archives.withIndex()) {
                    if (job.cancelled) break
                    update {
                        it.copy(
                            batchIndex = idx + 1,
                            currentFile = if (batchTotal > 1) L("Installer %1\$s/%2\$s — %3\$s", idx + 1, batchTotal, installer.name) else it.currentFile,
                        )
                    }
                    refresh()
                    val r = Innoextract.extract(
                        ctx, installer, destDir,
                        listener = { /* innoextract percent ignored — poller above drives the bar */ },
                        onProcess = { started(job, it) },
                    )
                    if (r.exitCode != 0) {
                        stderrTail = r.stderrTail
                        // The base game (idx 0) failing is fatal; a DLC failing is soft — the game is
                        // still usable, so record it and carry on to the next sibling.
                        if (idx == 0) { primaryExit = r.exitCode; break }
                        dlcFailed++
                        update { it.copy(batchFailed = dlcFailed) }
                        refresh()
                    }
                }
                poll.polling.set(false)
                runCatching { poll.thread.join(3000) }
                // innoextract has no per-file callback; count the files this job added for the summary.
                if (primaryExit == 0) files = addedFiles(poll)
                // innoextract uses 0=ok; map a non-zero BASE exit to an error code (2) for the terminal
                // logic. Failed DLC siblings don't fail the job — they surface as batchFailed instead.
                SevenZip.Result(if (primaryExit == 0) 0 else 2, stderrTail)
            } else {
                val listener = object : SevenZip.Listener {
                    override fun onProgress(percent: Int, currentFile: String?) = pushProgress(percent, currentFile)
                    override fun onFile(name: String) {
                        files++
                        update { it.copy(currentFile = name, filesExtracted = files) }
                    }
                }
                // Several unpacks side by side share the cores.
                val sharing = synchronized(lock) { running.size }.coerceAtLeast(1)
                val split = SevenZip.planSplit(ctx, archive, destDir, mmt / sharing)
                split?.let {
                    com.the412banner.bfe.util.FullUnpackLog.line("[BFE] split over ${it.parts.size} processes, ${it.files} files")
                    SevenZip.extractSplit(ctx, archive, destDir, it, listener) { p -> started(job, p) }
                } ?: if (job.cancelled) SevenZip.Result(-1, "") else {
                    files = 0
                    SevenZip.extract(ctx, archive, destDir, mmt, buffer, listener, onProcess = { started(job, it) })
                }
            }
        }.getOrElse { SevenZip.Result(-1, it.message ?: L("exec failed")) }

        // Unwrap a single inner .tar (a .wcp/.tzst/.tar.gz decompresses to just its .tar) so one
        // action lands the real files. 7-Zip path only; best-effort; only when the first pass won.
        if (!isInno && !isInplace && !job.cancelled && result.exitCode <= 1) {
            update { it.copy(currentFile = L("Unpacking inner archive…"), percent = 0) }
            refresh()
            runCatching {
                SevenZip.unwrapSingleTar(
                    ctx, destDir, mmt, buffer,
                    object : SevenZip.Listener {
                        override fun onProgress(percent: Int, currentFile: String?) {
                            update { it.copy(phase = UnpackPhase.EXTRACTING, percent = percent) }
                            refresh()
                        }
                        override fun onFile(name: String) {
                            files++
                            update { it.copy(currentFile = name, filesExtracted = files) }
                        }
                    },
                    onProcess = { started(job, it) },
                )
            }
        }

        val last = UnpackManager.get(job.id) ?: UnpackState(id = job.id, archivePath = archive.absolutePath, archiveName = archive.name)
        val elapsed = SystemClock.elapsedRealtime() - startMs
        val wrongPassword = engine == "7z" && result.exitCode > 1 && SevenZip.isPasswordError(result.stderrTail)
        if (wrongPassword) com.the412banner.bfe.storage.ArchivePasswords.forget(archive)
        val terminal = when {
            job.cancelled -> UnpackState(
                id = job.id,
                phase = UnpackPhase.CANCELLED, archivePath = archive.absolutePath,
                archiveName = archive.name, destPath = destDir.absolutePath, elapsedMs = elapsed,
                filesExtracted = files, archiveSize = dataSize, isInno = isInno, engine = engine,
                freedBytes = last.freedBytes,
            )
            result.exitCode <= 1 -> last.copy(
                phase = UnpackPhase.DONE, percent = 100, elapsedMs = elapsed,
                filesExtracted = files, speedBps = 0, etaSeconds = 0, currentFile = null,
            )
            else -> last.copy(
                phase = UnpackPhase.ERROR, elapsedMs = elapsed, filesExtracted = files,
                errorTail = if (wrongPassword) L("Wrong password — try again.")
                else result.stderrTail.takeIf { it.isNotBlank() } ?: L("7-Zip exit code %1\$s", result.exitCode),
            )
        }
        UnpackManager.put(terminal)
        postTerminalNotification(terminal)
        val keptLog = com.the412banner.bfe.util.FullUnpackLog.finish(
            failed = terminal.phase == UnpackPhase.ERROR,
            summary = "${terminal.phase}, exit code ${result.exitCode}, files extracted $files, elapsed ${elapsed / 1000} s",
        )
        if (terminal.phase == UnpackPhase.ERROR) {
            ErrorLog.record(
                ctx, "Extraction", terminal.errorTail,
                details = listOfNotNull(
                    ErrorLog.archiveFacts(archive.name, dataSize) + (if (archives.size > 1) " (${archives.size} parts)" else ""),
                    "Engine: $engine${if (isInno) " (Inno Setup)" else ""}, exit code ${result.exitCode}, files extracted $files, " +
                        "elapsed ${elapsed / 1000} s" + (if (terminal.batchFailed > 0) ", ${terminal.batchFailed} DLC failed" else ""),
                    layerSummary?.let { "Layers: $it" },
                    chains?.let { "Block chains: $it" },
                    keptLog?.let { "Full unpack log: Download/BFE/${it.name}" },
                ),
            )
        }
        // A file another app streamed in (no real path to it) was copied to app storage just for this
        // job; once it's extracted the copy is dead weight. Kept after an error/cancel so a retry works.
        if (terminal.phase == UnpackPhase.DONE &&
            archive.absolutePath.startsWith(IncomingFile.incomingDir(this).absolutePath + "/")
        ) archive.delete()
    }

    /** Remembers an engine process of [job]; one that starts just after Cancel or Pause gets the same treatment. */
    private fun started(job: Job, p: Process) {
        job.procs += p
        if (job.cancelled) {
            signalEngines(job, SIGKILL)
            runCatching { p.destroy() }
        } else {
            if (job.paused) signalEngines(job, SIGSTOP)
            pidOf(p)?.let { setNice(it, if (AppFront.visible) FAST else NORMAL) }
        }
    }

    /**
     * Ahead of other apps' background work while BFE is on the screen; ordinary once another app is, so a
     * game in front never waits for an unpack.
     */
    private fun onFrontChanged(front: Boolean) {
        val jobs = synchronized(lock) { running.keys.toList() }
        jobs.forEach { id -> synchronized(lock) { running[id] }?.let { job -> enginePids(job).forEach { setNice(it, if (front) FAST else NORMAL) } } }
    }

    /** Every thread of [pid]; threads it starts later take over the priority of the one starting them. */
    private fun setNice(pid: Int, nice: Int) {
        runCatching { android.os.Process.setThreadPriority(pid, nice) }
        File("/proc/$pid/task").list()?.mapNotNull { it.toIntOrNull() }?.forEach { runCatching { android.os.Process.setThreadPriority(it, nice) } }
    }

    /**
     * Turns a handed-over file into a job: find the real file (or copy a streamed one into app storage,
     * extracting to Download/), plan it like the Unpack screen would. A request that can't run leaves a
     * notification saying why (tap opens the full Unpack screen for it). True when [Job.spec] is set.
     */
    private fun prepare(job: Job): Boolean {
        UnpackManager.put(UnpackState(id = job.id, phase = UnpackPhase.LISTING, archivePath = job.path ?: "", archiveName = job.name, paused = job.paused))
        refresh(job.id)
        var file: File? = job.path?.let { File(it) }?.takeIf { it.isFile }
        val plan = try {
            var destBase: File? = null
            if (file == null && job.uri != null) file = IncomingFile.resolvePath(this, job.uri)?.let { File(it) }
            if (file == null && job.uri != null) {
                val meta = IncomingFile.meta(this, job.uri)
                IncomingFile.clean(this, archivesInUse())
                val free = IncomingFile.freeBytes(IncomingFile.incomingDir(this))
                if (meta.size > 0 && meta.size > free) {
                    throw IllegalStateException(
                        L("%1\$s is %2\$s but only %3\$s is free.", meta.name, StringUtils.formatBytes(meta.size), StringUtils.formatBytes(free)),
                    )
                }
                file = IncomingFile.copyInBlocking(this, job.uri, meta, isCancelled = {
                    while (job.paused && !job.cancelled) Thread.sleep(200)
                    job.cancelled
                }) { copied ->
                    val pct = if (meta.size > 0) (copied * 100 / meta.size).toInt() else 0
                    UnpackManager.update(job.id) { it.copy(percent = pct, bytesProcessed = copied, currentFile = COPYING) }
                    refresh(job.id)
                }
                destBase = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            }
            val f = file ?: throw IllegalStateException(L("%1\$s couldn't be read.", job.name))
            QuickExtract.plan(this, f, destBase)
        } catch (c: java.util.concurrent.CancellationException) {
            null
        } catch (t: Throwable) {
            QuickExtract.Plan.Refuse(t.message ?: t.javaClass.simpleName)
        }
        // Cancel pressed while it was still being planned (listing/classifying runs no process to kill).
        when (val decided = if (job.cancelled) null else plan) {
            is QuickExtract.Plan.Run -> {
                synchronized(lock) { job.spec = decided.job }
                UnpackManager.update(job.id) {
                    it.copy(archivePath = decided.job.archives.first(), destPath = decided.job.dest, percent = 0, currentFile = null)
                }
                return true
            }
            is QuickExtract.Plan.Refuse -> {
                ErrorLog.record(this, "Extraction (couldn't start)", decided.reason,
                    details = listOf(ErrorLog.archiveFacts(job.name, file?.length() ?: -1L) + if (job.path == null) " (shared from another app)" else ""))
                UnpackManager.update(job.id) { it.copy(phase = UnpackPhase.ERROR, errorTail = decided.reason) }
                postNotice(L("Can't extract %1\$s", job.name), decided.reason, file?.absolutePath)
            }
            null -> {
                UnpackManager.update(job.id) { it.copy(phase = UnpackPhase.CANCELLED) }
                postNotice(L("Extraction cancelled"), job.name, null)
            }
        }
        return false
    }

    private fun archivesInUse(): Set<String> = UnpackManager.active.map { it.archivePath }.toSet()

    private val pidInText = Regex("""pid=(\d+)""")

    /** Android's Process prints its pid but has no getter for it before Java 9's. */
    private fun pidOf(p: Process): Int? = pidInText.find(p.toString())?.groupValues?.get(1)?.toIntOrNull()
        ?: runCatching { p.javaClass.getDeclaredField("pid").apply { isAccessible = true }.getInt(p) }.getOrNull()

    /**
     * Running engine processes of [job]: the extractors exec'd as our children, plus everything they
     * started in turn (unarc runs external layers through sh → libbfeext → precomp), so Pause / Cancel
     * reach the whole chain.
     */
    private fun enginePids(job: Job): List<Int> {
        val me = android.os.Process.myPid()
        val parent = HashMap<Int, Int>()
        File("/proc").list()?.mapNotNull { it.toIntOrNull() }?.forEach { pid ->
            runCatching {
                parent[pid] = File("/proc/$pid/stat").readText().substringAfterLast(')').trim().split(' ')[1].toInt()
            }
        }
        val own = job.procs.map { pidOf(it) }
        val children = parent.filter { (pid, ppid) ->
            ppid == me && runCatching {
                File("/proc/$pid/cmdline").readText().let { cmd -> ENGINE_BINARIES.any { cmd.contains(it) } }
            }.getOrDefault(false)
        }.keys
        val engines = if (null !in own) children.filter { it in own } else {
            // No pid to be had: go by the file names on the command line.
            val paths = job.spec?.let { it.archives + it.dest } ?: emptyList()
            children.filter { pid ->
                val cmd = runCatching { File("/proc/$pid/cmdline").readText() }.getOrDefault("")
                running.size <= 1 || paths.any { cmd.contains(it) }
            }
        }
        fun underEngine(pid: Int): Boolean {
            var p = parent[pid] ?: return false
            repeat(16) {
                if (p in engines) return true
                if (p == me || p <= 1) return false
                p = parent[p] ?: return false
            }
            return false
        }
        return engines.toList() + parent.keys.filter { it !in engines && underEngine(it) }
    }

    private fun signalEngines(job: Job, signal: Int) = enginePids(job).forEach { runCatching { android.os.Process.sendSignal(it, signal) } }

    override fun onDestroy() {
        AppFront.onChange = null
        releaseWakeLock()   // backstop — the worker's finally already releases on normal exits
        super.onDestroy()
    }

    // ── Notification ──

    private fun createChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, L("Unpacking"), NotificationManager.IMPORTANCE_LOW).apply {
                description = L("Shows archive extraction progress and keeps it running in the background")
                setShowBadge(false)
            }
        )
    }

    /**
     * The ongoing notification of one job. The first running job's is the service's own ([lead]) and
     * also lists what waits; the others stand beside it.
     */
    private fun buildNotification(s: UnpackState, lead: Boolean): Notification {
        val base = (s.id * 8).toInt()
        val tap = PendingIntent.getActivity(
            this, base,
            UnpackArchiveActivity.intent(this, s.archivePath.ifEmpty { s.archiveName }),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        fun action(n: Int, label: String, what: String, job: Long = s.id) = Notification.Action.Builder(
            null, label,
            PendingIntent.getService(
                this, base + n,
                Intent(this, UnpackService::class.java).apply { action = what; if (job != 0L) putExtra(EXTRA_JOB, job) },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        ).build()
        val (others, next) = if (!lead) 0 to emptyList() else synchronized(lock) { (running.size - 1).coerceAtLeast(0) to waiting.map { it.name } }
        val paused = s.paused
        val body = when {
            s.phase == UnpackPhase.WAITING -> L("Waiting for its turn")
            s.phase == UnpackPhase.LISTING && s.currentFile == COPYING -> "$COPYING ${s.percent}%"
            s.phase == UnpackPhase.LISTING -> L("Reading %1\$s…", s.archiveName)
            else -> buildString {
                append("${s.percent}%")
                if (!paused && s.speedBps > 0) append("  •  ${StringUtils.formatBytes(s.speedBps)}/s")
                if (!paused && s.etaSeconds >= 0) append("  •  " + L("ETA %1\$s", formatDuration(s.etaSeconds * 1000)))
                if (s.engine == SpaceSaver.ENGINE && s.freedBytes > 0) append("  •  " + L("%1\$s freed", StringUtils.formatBytes(s.freedBytes)))
            }
        }
        val big = if (next.isEmpty()) body else body + "\nNext: " + next.joinToString(", ")
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(if (paused) android.R.drawable.ic_media_pause else android.R.drawable.stat_sys_download)
            .setContentTitle(if (paused) L("Paused · %1\$s", s.archiveName) else L("Extracting %1\$s", s.archiveName))
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(big))
            .apply { if (next.isNotEmpty()) setSubText(L("%1\$s queued", next.size)) }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, s.percent, s.phase != UnpackPhase.EXTRACTING && s.currentFile != COPYING)
            .setContentIntent(tap)
            .apply { if (s.phase != UnpackPhase.WAITING) addAction(if (paused) action(2, L("Resume"), ACTION_RESUME) else action(2, L("Pause"), ACTION_PAUSE)) }
            .addAction(action(1, L("Cancel"), ACTION_CANCEL))
            .apply { if (next.isNotEmpty() || others > 0) addAction(action(3, L("Cancel all"), ACTION_CANCEL_ALL, job = 0L)) }
            .build()
    }

    /** Notification id of a job that isn't the lead. */
    private fun jobNotificationId(id: Long) = JOB_NOTIFICATIONS.first + (id % 100_000).toInt()

    private fun cancelJobNotification(id: Long) =
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancel(jobNotificationId(id))

    /** The service's own notification: the first running job, else the first waiting one. Caller holds [lock]. */
    private fun showForeground() {
        val id = running.keys.firstOrNull() ?: waiting.firstOrNull()?.id
        val s = id?.let { UnpackManager.get(it) } ?: UnpackState(phase = UnpackPhase.LISTING)
        if (id != null) cancelJobNotification(id)
        startForegroundCompat(buildNotification(s, lead = true))
    }

    /** Repaints job [id]'s notification. */
    private fun refresh(id: Long) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        synchronized(lock) {
            if (id !in running) return
            val s = UnpackManager.get(id) ?: return
            val lead = running.keys.first() == id
            nm.notify(if (lead) NOTIFICATION_ID else jobNotificationId(id), buildNotification(s, lead))
        }
    }

    /** Replace the ongoing notification with a dismissible terminal one (done / error / cancelled). */
    private fun postTerminalNotification(s: UnpackState) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val id = terminalIds.getAndIncrement()
        val tap = PendingIntent.getActivity(
            this, id,
            UnpackArchiveActivity.intent(this, s.archivePath.ifEmpty { s.archiveName }),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val (title, text) = when (s.phase) {
            UnpackPhase.DONE -> {
                // For a GOG DLC batch, say how many installers landed (and flag any DLC that failed).
                val dlcCount = (s.batchTotal - 1).coerceAtLeast(0)
                val doneTitle = if (dlcCount > 0) L("Unpacked %1\$s + %2\$s DLC", s.archiveName, dlcCount) else L("Unpacked %1\$s", s.archiveName)
                val doneText = buildString {
                    append(L("%1\$s files • %2\$s in %3\$s", s.filesExtracted, StringUtils.formatBytes(s.archiveSize), formatDuration(s.elapsedMs)))
                    if (s.batchFailed > 0) append(" • " + L("%1\$s DLC skipped (couldn't be read)", s.batchFailed))
                }
                doneTitle to doneText
            }
            UnpackPhase.CANCELLED -> L("Unpack cancelled") to s.archiveName
            else -> L("Unpack failed") to (s.errorTail?.lineSequence()?.lastOrNull { it.isNotBlank() } ?: s.archiveName)
        }
        val n = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(tap)
            .apply { if (s.phase == UnpackPhase.DONE && s.destPath.isNotEmpty()) addAction(openFolderAction(id, s.destPath)) }
            .build()
        nm.notify(id, n)
    }

    /** "Open folder": BFE's file manager on the extracted folder (SINGLE_TOP keeps a running BFE's panes). */
    private fun openFolderAction(id: Int, folder: String): Notification.Action {
        val open = Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_OPEN_PATH, folder)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pi = PendingIntent.getActivity(
            this, id or 0x10000, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(null, L("Open folder"), pi).build()
    }

    /** A dismissible one-off notice (a request that couldn't run); tapping opens the Unpack screen for [path]. */
    private fun postNotice(title: String, text: String, path: String?) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val id = terminalIds.getAndIncrement()
        val n = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .apply {
                if (path != null) setContentIntent(PendingIntent.getActivity(
                    this@UnpackService, id, UnpackArchiveActivity.intent(this@UnpackService, path),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ))
            }
            .build()
        nm.notify(id, n)
    }

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun formatDuration(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return when {
            h > 0 -> "${h}h ${m}m"
            m > 0 -> "${m}m ${s}s"
            else -> "${s}s"
        }
    }
}
