package com.the412banner.bfe.unpack

import com.the412banner.bfe.i18n.L
import android.content.Context
import androidx.preference.PreferenceManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Where the extraction is in its lifecycle. */
enum class UnpackPhase { IDLE, WAITING, LISTING, EXTRACTING, DONE, ERROR, CANCELLED }

/**
 * How many CPU threads to hand 7-Zip (`-mmt=`).
 *
 * Be honest in the UI: extraction is I/O-bound. Extra cores only help archives with many files
 * (7z / solid), and a single huge file won't parallelise at all — so more threads is not a speed
 * dial, it's a knob that occasionally helps.
 */
enum class PowerMode { AUTO, MAX, MANUAL }

/** The Read-buffer knob. Sizes the pipe drain in [SevenZip.extract]; a real FUSE-throughput lever. */
enum class ReadBuffer(val bytes: Int, val label: String) {
    KB256(256 * 1024, L("256 KB")),
    MB1(1024 * 1024, L("1 MB")),
    MB4(4 * 1024 * 1024, L("4 MB")),
}

/**
 * One unpack, waiting, running or ended. The foreground service writes it; the Unpack screen, the
 * progress pills and the notifications read it.
 */
data class UnpackState(
    /** The service's number for this job; 0 = no job. */
    val id: Long = 0L,
    val phase: UnpackPhase = UnpackPhase.IDLE,
    val archivePath: String = "",
    val archiveName: String = "",
    val destPath: String = "",
    val archiveType: String? = null,
    val archiveSize: Long = 0L,
    val percent: Int = 0,
    val currentFile: String? = null,
    val filesExtracted: Int = 0,
    val bytesProcessed: Long = 0L,
    val speedBps: Long = 0L,
    val etaSeconds: Long = -1L,
    val elapsedMs: Long = 0L,
    val errorTail: String? = null,
    /** True when the source is an InnoSetup installer/repack (not a plain archive). */
    val isInno: Boolean = false,
    /** Which engine ran: "7z" | "inno" | "unarc" | "unarc-layers" | "extra". Lets the error UI tailor its guidance. */
    val engine: String = "7z",
    /**
     * GOG multi-installer batch: how many InnoSetup installers this job runs (base game + any
     * sibling DLC setups auto-detected in the same folder). 1 = an ordinary single-file extract.
     */
    val batchTotal: Int = 1,
    /** Which installer of [batchTotal] is currently extracting (1-based); 0 before the first. */
    val batchIndex: Int = 0,
    /** How many DLC installers in the batch failed (base-game failure is fatal, not counted here). */
    val batchFailed: Int = 0,
    /** Space-saving unpack ([SpaceSaver]): bytes of the download already freed. */
    val freedBytes: Long = 0L,
    val paused: Boolean = false,
) {
    /** Waiting for its turn or running. */
    val isActive: Boolean get() = isRunning || phase == UnpackPhase.WAITING
    val isRunning: Boolean get() = phase == UnpackPhase.LISTING || phase == UnpackPhase.EXTRACTING
}

/** Process-static holder so the service and Compose share the live jobs without binding. */
object UnpackManager {
    /** Ended jobs kept so an open screen can show how they went. */
    private const val KEEP_ENDED = 12

    private val _jobs = MutableStateFlow<List<UnpackState>>(emptyList())
    /** Every job in the order it was asked for; ended ones stay until cleared. */
    val jobs: StateFlow<List<UnpackState>> = _jobs.asStateFlow()

    val active: List<UnpackState> get() = _jobs.value.filter { it.isActive }

    fun get(id: Long): UnpackState? = _jobs.value.firstOrNull { it.id == id }

    /** The latest job for [archivePath] in [list], or an idle state. */
    fun forArchive(list: List<UnpackState>, archivePath: String): UnpackState =
        list.lastOrNull { it.archivePath == archivePath } ?: UnpackState()

    /** Adds the job or replaces its state. */
    fun put(next: UnpackState) = _jobs.update { list ->
        val merged = if (list.any { it.id == next.id }) list.map { if (it.id == next.id) next else it } else list + next
        val drop = merged.filter { !it.isActive }.dropLast(KEEP_ENDED).map { it.id }.toSet()
        if (drop.isEmpty()) merged else merged.filter { it.id !in drop }
    }

    fun update(id: Long, block: (UnpackState) -> UnpackState) =
        _jobs.update { list -> list.map { if (it.id == id) block(it) else it } }

    /** Forgets ended jobs for [archivePath] (so starting again doesn't show the old result). */
    fun clearEnded(archivePath: String) =
        _jobs.update { list -> list.filter { it.isActive || it.archivePath != archivePath } }

    /** How many unpacks may run side by side (Settings). */
    fun limit(ctx: Context): Int = PreferenceManager.getDefaultSharedPreferences(ctx)
        .getInt(PREF_LIMIT, UnpackSchedule.DEFAULT_LIMIT).coerceIn(1, UnpackSchedule.MAX_LIMIT)

    fun setLimit(ctx: Context, n: Int) =
        PreferenceManager.getDefaultSharedPreferences(ctx).edit().putInt(PREF_LIMIT, n).apply()

    private const val PREF_LIMIT = "unpack_parallel"

    /** Thread count for a chosen [mode]; [manual] is used only in MANUAL. */
    fun mmtFor(mode: PowerMode, manual: Int): Int {
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        return when (mode) {
            PowerMode.AUTO -> (cores / 2).coerceAtLeast(1)
            PowerMode.MAX -> cores
            PowerMode.MANUAL -> manual.coerceIn(1, cores)
        }
    }
}
