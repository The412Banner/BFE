package com.the412banner.bfe.storage

import android.os.Binder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import androidx.annotation.Keep
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

/**
 * The part of BFE that Shizuku runs for it, in a process of its own with adb's rights (or root's): it
 * works on the folders Android closes to apps, `Android/data` and `Android/obb`. Nothing else is
 * reachable through it ([allowed]). Data goes through pipes made here, so listings and files of any size fit.
 * Its counterpart in the app is [ShizukuBackend].
 */
@Keep
class ShizukuFiles : Binder() {
    companion object {
        const val LIST = 1
        const val STAT = 2
        const val READ = 3
        const val WRITE = 4
        const val FINISH_WRITE = 5
        const val MKDIR = 6
        const val RENAME = 7
        const val DELETE = 8
        const val SIZE = 9
        /** Shizuku sends this when the service is to end. */
        const val DESTROY = 16777115

        private val PLACE = Regex("^/storage/(?:emulated/\\d+|[^/]+)/Android/(?:data|obb)(?:/.*)?$")

        /** Whether [path] lies in a folder this service may work on. */
        fun allowed(path: String): Boolean = PLACE.matches(path) && path.split('/').none { it == ".." || it == "." }

        /** `Android/data` or `Android/obb` itself: never renamed or deleted. */
        fun isTop(path: String): Boolean = path.trimEnd('/').let { it.endsWith("/Android/data") || it.endsWith("/Android/obb") }
    }

    private val writes = ConcurrentHashMap<Int, Write>()
    private val ids = AtomicInteger()

    private class Write(val done: CountDownLatch = CountDownLatch(1)) { @Volatile var ok = false }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == DESTROY) exitProcess(0)
        if (code !in LIST..SIZE || reply == null) return super.onTransact(code, data, reply, flags)
        try {
            if (code == FINISH_WRITE) {
                val w = writes.remove(data.readInt())
                val ok = w != null && w.done.await(60, TimeUnit.SECONDS) && w.ok
                reply.writeNoException()
                reply.writeInt(if (ok) 1 else 0)
                return true
            }
            val path = data.readString() ?: throw IllegalArgumentException("no path")
            if (!allowed(path)) throw SecurityException("not a folder BFE works on through Shizuku")
            val f = File(path)
            when (code) {
                LIST -> {
                    val names = f.listFiles() ?: throw IllegalStateException("can't list")
                    val pipe = send { out -> out.bufferedWriter().use { w -> names.forEach { w.write(line(it)); w.write("\u0000") } } }
                    reply.writeNoException()
                    pipe.writeToParcel(reply, android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
                }
                STAT -> { val s = if (f.exists()) line(f) else null; reply.writeNoException(); reply.writeString(s) }
                READ -> {
                    val src = FileInputStream(f)
                    val pipe = send { out -> src.use { it.copyTo(out, 1 shl 17) } }
                    reply.writeNoException()
                    pipe.writeToParcel(reply, android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
                }
                WRITE -> {
                    val dst = FileOutputStream(f)
                    val (read, write) = ParcelFileDescriptor.createPipe().let { it[0] to it[1] }
                    val w = Write()
                    val id = ids.incrementAndGet()
                    writes[id] = w
                    Thread {
                        w.ok = runCatching {
                            dst.use { d -> ParcelFileDescriptor.AutoCloseInputStream(read).use { it.copyTo(d, 1 shl 17) }; d.fd.sync() }
                        }.isSuccess
                        w.done.countDown()
                    }.start()
                    reply.writeNoException()
                    reply.writeInt(id)
                    write.writeToParcel(reply, android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
                }
                MKDIR -> answer(reply, f.isDirectory || f.mkdirs())
                RENAME -> {
                    val to = data.readString() ?: ""
                    answer(reply, allowed(to) && !isTop(path) && !isTop(to) && !File(to).exists() && f.renameTo(File(to)))
                }
                DELETE -> answer(reply, !isTop(path) && remove(f))
                SIZE -> {
                    var bytes = 0L; var files = 0; var folders = 0
                    f.walkTopDown().forEach { if (it == f) return@forEach; if (it.isDirectory) folders++ else { files++; bytes += it.length() } }
                    reply.writeNoException()
                    reply.writeLong(bytes); reply.writeInt(files); reply.writeInt(folders)
                }
            }
        } catch (e: Exception) {
            reply.setDataPosition(0)
            reply.writeException(if (e is SecurityException || e is IllegalArgumentException) e else IllegalStateException(e.message ?: e.javaClass.simpleName))
        }
        return true
    }

    private fun answer(reply: Parcel, ok: Boolean) { reply.writeNoException(); reply.writeInt(if (ok) 1 else 0) }

    /** type|size|time|path; the path comes last because it may hold the separator. */
    private fun line(f: File): String {
        val dir = f.isDirectory
        return "${if (dir) "d" else "f"}|${if (dir) 0 else f.length()}|${f.lastModified()}|${f.path}"
    }

    private fun send(fill: (java.io.OutputStream) -> Unit): ParcelFileDescriptor {
        val (read, write) = ParcelFileDescriptor.createReliablePipe().let { it[0] to it[1] }
        Thread {
            // An error reaches the reader as such, not as an early end.
            val e = runCatching { FileOutputStream(write.fileDescriptor).let { fill(it) } }.exceptionOrNull()
            runCatching { if (e == null) write.close() else write.closeWithError(e.message ?: "read error") }
        }.start()
        return read
    }

    /** Links are removed, never followed. */
    private fun remove(f: File): Boolean {
        val link = runCatching { java.nio.file.Files.isSymbolicLink(f.toPath()) }.getOrDefault(false)
        if (!link && f.isDirectory) f.listFiles()?.forEach { if (!remove(it)) return false }
        return f.delete()
    }
}
