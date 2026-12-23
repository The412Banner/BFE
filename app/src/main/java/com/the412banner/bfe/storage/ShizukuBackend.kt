package com.the412banner.bfe.storage

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.util.Log
import com.the412banner.bfe.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Whether Shizuku can be used, and the connection to BFE's helper in it ([ShizukuFiles]). */
object ShizukuAccess {
    private const val TAG = "BFE_SHIZUKU"
    const val PACKAGE = "moe.shizuku.privileged.api"

    enum class Status { NOT_INSTALLED, NOT_RUNNING, NOT_ALLOWED, READY }

    @Volatile private var service: IBinder? = null
    private val lock = Any()

    fun status(context: Context): Status = when {
        // Sui (a root module) answers without an app of its own.
        runCatching { Shizuku.pingBinder() }.getOrDefault(false) ->
            if (runCatching { !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)) Status.READY
            else Status.NOT_ALLOWED
        runCatching { context.packageManager.getPackageInfo(PACKAGE, 0) }.isSuccess -> Status.NOT_RUNNING
        else -> Status.NOT_INSTALLED
    }

    /** Shows Shizuku's own permission question. False when refused (or when it isn't asked any more). */
    suspend fun ask(): Boolean {
        val answer = CompletableDeferred<Boolean>()
        val code = 412
        val listener = Shizuku.OnRequestPermissionResultListener { c, r -> if (c == code) answer.complete(r == PackageManager.PERMISSION_GRANTED) }
        Shizuku.addRequestPermissionResultListener(listener)
        return try {
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) true
            else if (Shizuku.shouldShowRequestPermissionRationale()) false
            else { Shizuku.requestPermission(code); withTimeoutOrNull(120_000) { answer.await() } ?: false }
        } catch (e: Exception) {
            Log.w(TAG, "permission", e); false
        } finally {
            Shizuku.removeRequestPermissionResultListener(listener)
        }
    }

    /** The helper, started when needed. Blocking, off the main thread; null when it can't be had. */
    fun helper(context: Context): IBinder? = synchronized(lock) {
        service?.takeIf { it.isBinderAlive }?.let { return it }
        if (status(context) != Status.READY) return null
        val ready = CountDownLatch(1)
        val args = Shizuku.UserServiceArgs(ComponentName(context.packageName, ShizukuFiles::class.java.name))
            .daemon(false).processNameSuffix("files").version(BuildConfig.VERSION_CODE)
        runCatching {
            Shizuku.bindUserService(args, object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) { service = binder; ready.countDown() }
                override fun onServiceDisconnected(name: ComponentName) { service = null }
            })
        }.onFailure { Log.w(TAG, "bind", it); return null }
        ready.await(15, TimeUnit.SECONDS)
        service?.takeIf { it.isBinderAlive }
    }

    /** Root does this too, and better, where it was granted. */
    fun handles(path: String): Boolean = ShizukuFiles.allowed(path) && RootAccess.available != true
}

/** `Android/data` and `Android/obb` through [ShizukuFiles]. Uses [Loc.RootLoc]: the same kind of place, another way in. */
object ShizukuBackend : StorageBackend {
    private const val TAG = "BFE_SHIZUKU"

    private fun <T> call(context: Context, code: Int, fill: (Parcel) -> Unit, read: (Parcel) -> T): T {
        val b = ShizukuAccess.helper(context) ?: throw IOException("Shizuku isn't available")
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            fill(data)
            if (!b.transact(code, data, reply, 0)) throw IOException("the Shizuku helper didn't answer")
            reply.readException()
            return read(reply)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun parse(line: String): Loc.RootLoc? {
        val p = line.split("|", limit = 4)
        if (p.size < 4) return null
        return Loc.RootLoc(p[3], p[3].substringAfterLast('/'), p[0] == "d", p[1].toLongOrNull() ?: 0L, p[2].toLongOrNull() ?: 0L)
    }

    private fun yes(context: Context, code: Int, vararg paths: String): Boolean =
        runCatching { call(context, code, { d -> paths.forEach { d.writeString(it) } }) { it.readInt() == 1 } }
            .onFailure { Log.w(TAG, "call $code", it) }.getOrDefault(false)

    fun stat(context: Context, path: String): Loc.RootLoc? =
        runCatching { call(context, ShizukuFiles.STAT, { it.writeString(path) }) { it.readString() } }.getOrNull()?.let(::parse)

    fun size(context: Context, path: String): SizeTotal =
        runCatching { call(context, ShizukuFiles.SIZE, { it.writeString(path) }) { SizeTotal(it.readLong(), it.readInt(), it.readInt()) } }
            .getOrDefault(SizeTotal(partial = true))

    override fun listChildren(context: Context, dir: Loc): List<Loc> = runCatching {
        val pipe = call(context, ShizukuFiles.LIST, { it.writeString((dir as Loc.RootLoc).path) }) { ParcelFileDescriptor.CREATOR.createFromParcel(it) }
        ParcelFileDescriptor.AutoCloseInputStream(pipe).bufferedReader().use { it.readText() }.split('\u0000').mapNotNull(::parse)
    }.onFailure { Log.w(TAG, "list", it) }.getOrDefault(emptyList())

    override fun openInputStream(context: Context, loc: Loc): InputStream? = runCatching {
        ParcelFileDescriptor.AutoCloseInputStream(
            call(context, ShizukuFiles.READ, { it.writeString((loc as Loc.RootLoc).path) }) { ParcelFileDescriptor.CREATOR.createFromParcel(it) },
        )
    }.onFailure { Log.w(TAG, "read", it) }.getOrNull()

    override fun openOutputStream(context: Context, loc: Loc): OutputStream? = runCatching {
        val (id, pipe) = call(context, ShizukuFiles.WRITE, { it.writeString((loc as Loc.RootLoc).path) }) { it.readInt() to ParcelFileDescriptor.CREATOR.createFromParcel(it) }
        object : FilterOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(pipe)) {
            private var closed = false
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            // The file is complete only once the helper has written the last byte.
            override fun close() {
                if (closed) return
                closed = true
                super.close()
                if (!call(context, ShizukuFiles.FINISH_WRITE, { it.writeInt(id) }) { it.readInt() == 1 }) throw IOException("the file couldn't be written completely")
            }
        }
    }.onFailure { Log.w(TAG, "write", it) }.getOrNull()

    private fun child(parent: Loc, name: String) = (parent as Loc.RootLoc).path.trimEnd('/') + "/" + name

    override fun childNamed(context: Context, parent: Loc, name: String): Loc? = stat(context, child(parent, name))

    override fun createFolder(context: Context, parent: Loc, name: String): Loc? =
        child(parent, name).let { if (yes(context, ShizukuFiles.MKDIR, it)) stat(context, it) else null }

    override fun createFile(context: Context, parent: Loc, name: String, mime: String): Loc =
        Loc.RootLoc(child(parent, name), name, false, 0L, System.currentTimeMillis())

    override fun rename(context: Context, loc: Loc, newName: String): Loc? {
        val src = (loc as Loc.RootLoc).path
        val dst = File(src).parent?.let { "$it/$newName" } ?: return null
        return if (yes(context, ShizukuFiles.RENAME, src, dst)) stat(context, dst) else null
    }

    override fun delete(context: Context, loc: Loc): Boolean = yes(context, ShizukuFiles.DELETE, (loc as Loc.RootLoc).path)
}
