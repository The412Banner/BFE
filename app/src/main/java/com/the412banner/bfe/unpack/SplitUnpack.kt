package com.the412banner.bfe.unpack

/**
 * Splits one archive over several 7-Zip processes. 7-Zip unpacks a zip (and a rar) with a single core, but
 * where every file is packed on its own, each process can take some of the files: about four times faster
 * with eight cores. Plain Kotlin, no Android: [SevenZip.extractSplit] runs what is planned here.
 */
object SplitUnpack {
    private const val MIN_BYTES = 32L shl 20
    /** Making a small file costs about as much as writing this many bytes. */
    private const val FILE_COST = 200_000L
    private const val MIN_GAIN = 1.3

    /** [parts] = the files each process takes, [weights] = their sizes; [folders] = every folder needed, parents first. */
    class Plan(val parts: List<List<String>>, val weights: List<Long>, val folders: List<String>) {
        val files: Int get() = parts.sumOf { it.size }
    }

    /** True for an SD card or USB drive: writing several files at once makes those slower, not faster. */
    fun isRemovable(path: String): Boolean =
        path.startsWith("/mnt/media_rw/") ||
            (path.startsWith("/storage/") && !path.startsWith("/storage/emulated/") && !path.startsWith("/storage/self/"))

    /**
     * Reads `7zz l -slt` output and deals the files out over at most [workers] processes. Null when the
     * archive has to be unpacked in one go: solid, encrypted, another format, links or odd names in it,
     * too small, or mostly one big file. [freeRam] limits the processes for formats with big dictionaries.
     */
    fun plan(listing: Sequence<String>, workers: Int, freeRam: Long = Long.MAX_VALUE): Plan? {
        if (workers < 2) return null
        var type = ""
        var solid = "-"
        var inEntries = false
        val names = ArrayList<String>()
        val sizes = ArrayList<Long>()
        val folders = ArrayList<String>()
        val seen = HashSet<String>()
        var memory = 0L

        var path: String? = null
        var size = 0L
        var folder = false
        var usable = true
        fun endEntry() {
            val p = path ?: return
            path = null
            if (!plainName(p)) usable = false
            // Two entries of the same name (storage ignores upper / lower case) must be written in order.
            else if (!seen.add(p.trimEnd('/').lowercase())) usable = false
            else if (folder) folders += p.trimEnd('/')
            else { names += p; sizes += size }
        }
        for (line in listing) {
            if (!inEntries) {
                when {
                    line.startsWith("Type = ") -> type = line.substring(7).trim()
                    line.startsWith("Solid = ") -> solid = line.substring(8).trim()
                    line.startsWith("----------") -> {
                        inEntries = true
                        val ok = type == "zip" || ((type == "Rar" || type == "Rar5") && solid == "-")
                        if (!ok) return null
                    }
                }
                continue
            }
            when {
                line.startsWith("Path = ") -> { endEntry(); path = line.substring(7); size = 0L; folder = false }
                line.startsWith("Folder = +") -> folder = true
                line.startsWith("Size = ") -> size = line.substring(7).trim().toLongOrNull() ?: 0L
                line.startsWith("Encrypted = +") -> return null
                line.startsWith("Symbolic Link = ") || line.startsWith("Hard Link = ") || line.startsWith("Copy Link = ") ->
                    if (line.substringAfter(" = ").isNotBlank()) return null
                line.startsWith("Attributes = ") -> {
                    val a = line.substring(13).trim().split(' ')
                    if (a.any { it.length == 10 && it[0] == 'l' }) return null
                    if (a.any { it.startsWith("D") || (it.length == 10 && it[0] == 'd') }) folder = true
                }
                line.startsWith("Method = ") -> memory = maxOf(memory, dictionaryOf(line.substring(9)))
            }
            if (!usable) return null
        }
        endEntry()
        if (!usable || names.size < 2) return null
        val total = sizes.sum()
        if (total < MIN_BYTES) return null

        val each = memory + (32L shl 20)
        val count = minOf(workers.toLong(), names.size.toLong(), (freeRam / 2) / each).toInt()
        if (count < 2) return null
        // Biggest first, each to whoever has the least so far.
        val parts = List(count) { ArrayList<String>() }
        val load = LongArray(count)
        val bytes = LongArray(count)
        for (i in names.indices.sortedByDescending { sizes[it] }) {
            var to = 0
            for (k in 1 until count) if (load[k] < load[to]) to = k
            parts[to] += names[i]
            load[to] += sizes[i] + FILE_COST
            bytes[to] += sizes[i]
        }
        if (load.sum() < load.max() * MIN_GAIN) return null
        // Archives often leave folders out of their list; made up front, no two processes create the same one.
        val all = LinkedHashSet<String>()
        (folders + names.map { it.substringBeforeLast('/', "") }).filter { it.isNotEmpty() }.forEach { f ->
            var d = f
            while (d.isNotEmpty() && all.add(d)) d = d.substringBeforeLast('/', "")
        }
        return Plan(parts.filter { it.isNotEmpty() }, bytes.filterIndexed { k, _ -> parts[k].isNotEmpty() }, all.sorted())
    }

    /** A name a 7-Zip list file carries unchanged, and that can't leave the destination folder. */
    private fun plainName(p: String): Boolean =
        p.isNotEmpty() && p == p.trim() && !p.startsWith("/") && p.none { it == '"' || it == '\\' || it < ' ' } &&
            p.split('/').none { it == ".." || it == "." }

    /** What one process needs for the dictionary in a `Method = ` line ("v5:128M:m3", "LZMA:24", "Deflate"). */
    internal fun dictionaryOf(method: String): Long {
        if (method.startsWith("Store") || method.contains("Deflate")) return 0L
        val best = Regex("""(?<![a-zA-Z0-9])(\d+)([KMGkmg]?)b?(?![a-zA-Z0-9])""").findAll(method).mapNotNull { m ->
            val n = m.groupValues[1].toLongOrNull() ?: return@mapNotNull null
            when (m.groupValues[2].uppercase()) {
                "K" -> n shl 10
                "M" -> n shl 20
                "G" -> n shl 30
                else -> if (n in 12..40) 1L shl n.toInt() else null
            }
        }.maxOrNull()
        return best ?: (64L shl 20)
    }
}
