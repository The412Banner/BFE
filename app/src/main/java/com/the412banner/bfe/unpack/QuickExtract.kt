package com.the412banner.bfe.unpack

import com.the412banner.bfe.storage.ArchivePasswords
import com.the412banner.bfe.i18n.L
import android.content.Context
import android.os.Build
import android.os.Environment
import java.io.File

/** A fully decided extraction: what to run, with which engine, into where. */
data class UnpackJob(
    /** The files the engine runs on; for a GOG DLC batch the base installer first, then the DLC setups. */
    val archives: List<String>,
    val dest: String,
    val mmt: Int,
    val bufferBytes: Int,
    val isInno: Boolean,
    val totalSize: Long,
    val engine: String,
    /** OTA payload.bin: the partitions to write out; null = every extractable one. */
    val parts: List<String>? = null,
    /** Space-saving unpack: delete as it goes even while there is room. */
    val spaceEager: Boolean = false,
)

/**
 * The background "Extract to ./<Archive name>/" path: makes the same choices the Unpack screen defaults
 * to (engine route, destination folder, Max power, 1 MB buffer) without showing it. Anything the screen
 * would stop on (not an archive, a plain program, a container-only repack, missing All-Files access)
 * comes back as [Plan.Refuse] with a one-line reason for the notification.
 */
object QuickExtract {
    sealed interface Plan {
        data class Run(val job: UnpackJob) : Plan
        data class Refuse(val reason: String) : Plan
    }

    /** Plans [file]. [destBase] overrides the folder the named output folder is created in. */
    fun plan(context: Context, file: File, destBase: File? = null): Plan {
        if (!file.isFile) return Plan.Refuse(L("%1\$s couldn't be read.", file.name))

        val installer = SevenZip.resolveInnoTarget(file)
        val plan = if (installer != null) planInno(context, installer, destBase) else planArchive(context, file, destBase)
        if (plan is Plan.Run && needsAllFilesAccess(context, plan.job.dest)) {
            return Plan.Refuse(L("BFE needs All files access to extract here. Tap to open BFE and allow it."))
        }
        return plan
    }

    private fun planInno(context: Context, installer: File, destBase: File?): Plan {
        val cls = SevenZip.classifyInno(context, installer)
        // As on the screen: a folder named for the repack, next to the repack folder.
        val name = installer.parentFile?.name?.takeIf { it.isNotBlank() } ?: "game"
        val base = destBase ?: installer.parentFile?.parentFile ?: installer.parentFile
        val dest = File(base, name).absolutePath
        val payload = installer.parentFile?.listFiles()
            ?.filter { it.isFile && (it.extension.equals("bin", true) || it == installer) }
            ?.sumOf { it.length() } ?: installer.length()
        return when (cls.route) {
            SevenZip.InnoRoute.INNOEXTRACT -> {
                if (!Innoextract.isAvailable(context)) return Plan.Refuse(L("The innoextract engine isn't available in this build."))
                // GOG DLC auto-batch, on by default like the screen's checkbox.
                val all = SevenZip.siblingInnoInstallers(installer)
                Plan.Run(UnpackJob(all.map { it.absolutePath }, dest, 1, ReadBuffer.MB1.bytes, true, payload, "inno"))
            }
            SevenZip.InnoRoute.FREEARC_NATIVE -> {
                if (!Unarc.isAvailable(context)) return Plan.Refuse(L("The unarc engine isn't available in this build."))
                val volume = cls.freeArcArchive ?: installer
                Plan.Run(UnpackJob(listOf(volume.absolutePath), dest, 1, ReadBuffer.MB1.bytes, true, payload, "unarc"))
            }
            SevenZip.InnoRoute.FREEARC_LAYERS -> {
                val volume = cls.freeArcArchive ?: installer
                Plan.Run(UnpackJob(listOf(volume.absolutePath), dest, 1, ReadBuffer.MB1.bytes, true, payload, Unarc.ENGINE_LAYERS))
            }
            SevenZip.InnoRoute.CONTAINER_ONLY -> {
                val why = cls.layers?.missing?.joinToString("; ") { "${it.name}: ${it.note}" }
                Plan.Refuse(L("%1\$s is a %2\$s repack that can't be unpacked in-app", installer.name, cls.compression ?: "FreeArc") +
                    (why?.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: "") + ". Run it in Bannerlator instead.")
            }
        }
    }

    private fun planArchive(context: Context, file: File, destBase: File?): Plan {
        // lzip / lzop / LZ4 / ECM / ALZ / EGG / ACE / Amiga LZX / OTA payload: not 7-Zip's, see ExtraFormats.
        // An OTA payload gets every partition it can extract.
        ExtraFormats.probe(context, file)?.let { probe ->
            probe.problem?.let { return Plan.Refuse(it) }
            val dest = File(destBase ?: file.parentFile, SevenZip.suggestedTargetName(file)).absolutePath
            return Plan.Run(UnpackJob(listOf(file.absolutePath), dest, 1, ReadBuffer.MB1.bytes, false, file.length(), ExtraFormats.ENGINE))
        }
        if (!SevenZip.isAvailable(context)) return Plan.Refuse(L("The 7-Zip engine isn't available in this build."))
        val info = SevenZip.list(context, file)
        val type = info?.type
            ?: return Plan.Refuse(L("%1\$s isn't a recognized archive or disc image.", file.name))
        if (info.encrypted && ArchivePasswords.get(file) == null) {
            return Plan.Refuse(L("%1\$s needs its password. Tap to open BFE and enter it.", file.name))
        }
        if (type in SevenZip.EXECUTABLE_TYPES) return Plan.Refuse(L("%1\$s is a program, not an installer or archive.", file.name))
        val base = destBase ?: file.parentFile
        val dest = File(base, SevenZip.suggestedTargetName(file)).absolutePath
        val mmt = UnpackManager.mmtFor(PowerMode.AUTO, Runtime.getRuntime().availableProcessors())
        return Plan.Run(UnpackJob(listOf(file.absolutePath), dest, mmt, ReadBuffer.MB1.bytes, false, file.length(), "7z"))
    }

    /** Same gate as the screen: native engines write shared storage directly, which needs All-Files access. */
    private fun needsAllFilesAccess(context: Context, dest: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()) return false
        return dest.startsWith("/storage/") && !dest.startsWith(context.filesDir.absolutePath)
    }
}
