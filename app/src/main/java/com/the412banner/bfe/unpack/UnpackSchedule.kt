package com.the412banner.bfe.unpack

/** What an unpack reads and writes: decides whether two may run side by side. Paths are absolute. */
data class Claim(
    val sources: List<String>,
    /** Null while it isn't decided yet (a file another app sent, before it has been looked at). */
    val dest: String?,
    /** Runs with nothing beside it: a space-saving unpack counts on the free space it measured. */
    val alone: Boolean = false,
)

/** The rules for running several unpacks at once. Plain Kotlin, no Android. */
object UnpackSchedule {
    const val MAX_LIMIT = 4
    const val DEFAULT_LIMIT = 2

    private fun within(path: String, dir: String) = path == dir || path.startsWith(dir.trimEnd('/') + "/")

    fun conflicts(a: Claim, b: Claim): Boolean {
        if (a.alone || b.alone) return true
        if (a.sources.any { it in b.sources }) return true
        val (x, y) = a.dest to b.dest
        if (x != null && y != null && (within(x, y) || within(y, x))) return true
        // One would read an archive the other may be overwriting.
        return (y != null && a.sources.any { within(it, y) }) || (x != null && b.sources.any { within(it, x) })
    }

    /**
     * Which of [waiting] (in order) may start next to [running]. A job that has to wait also holds
     * back later ones it conflicts with, so nobody is overtaken forever.
     */
    fun startable(running: List<Claim>, waiting: List<Claim>, limit: Int): List<Int> {
        val busy = running.toMutableList()
        val held = mutableListOf<Claim>()
        val out = mutableListOf<Int>()
        for ((i, c) in waiting.withIndex()) {
            if (busy.size >= limit) break
            if (busy.any { conflicts(it, c) } || held.any { conflicts(it, c) }) {
                held += c
            } else {
                busy += c
                out += i
            }
        }
        return out
    }
}
