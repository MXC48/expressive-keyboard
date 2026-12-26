package com.vis.expressivekeyboard.engine

/**
 * What the user turns their typos into, and which autocorrections they keep undoing.
 *
 * One correction only makes the word show up as a suggestion. The second one the same way makes it the
 * autocorrection. Correcting it differently, or undoing it, weakens it again, so it follows the user's habits.
 */
class FixMemory {
    class Entry(val meant: HashMap<String, Int> = HashMap(), val rejected: HashMap<String, Int> = HashMap())

    /** [word] is what the user means; equal to what was typed if they want it left alone. */
    class Fix(val word: String, val sure: Boolean)

    val entries = HashMap<String, Entry>()

    fun learn(typed: String, meant: String) {
        val e = entry(typed)
        val key = e.meant.keys.firstOrNull { it.equals(meant, ignoreCase = true) } ?: meant
        for (k in e.meant.keys.toList()) if (k != key) lower(e.meant, k, 1)
        e.meant[key] = ((e.meant[key] ?: 0) + 1).coerceAtMost(MAX)
        lower(e.rejected, meant.lowercase(), 1)
    }

    fun reject(typed: String, auto: String) {
        val e = entry(typed)
        val a = auto.lowercase()
        e.rejected[a] = ((e.rejected[a] ?: 0) + 1).coerceAtMost(MAX)
        e.meant.keys.firstOrNull { it.equals(auto, ignoreCase = true) }?.let { lower(e.meant, it, 2) }
    }

    fun fixFor(typed: String): Fix? {
        val best = entries[typed.lowercase()]?.meant?.maxByOrNull { it.value } ?: return null
        val tied = entries[typed.lowercase()]!!.meant.count { it.value == best.value } > 1
        return Fix(best.key, best.value >= SURE && !tied)
    }

    /** The user has undone this autocorrection more than once. */
    fun isRejected(typed: String, auto: String): Boolean =
        (entries[typed.lowercase()]?.rejected?.get(auto.lowercase()) ?: 0) >= SURE

    /** The user doesn't want to see [word] any more. */
    fun forget(word: String) {
        entries.values.forEach { e -> e.meant.keys.removeAll { it.equals(word, ignoreCase = true) } }
        entries.values.removeAll { it.meant.isEmpty() && it.rejected.isEmpty() }
    }

    private fun entry(typed: String): Entry {
        val k = typed.lowercase()
        if (k !in entries && entries.size >= MAX_ENTRIES) {
            entries.minByOrNull { (_, e) -> e.meant.values.sum() + e.rejected.values.sum() }?.let { entries.remove(it.key) }
        }
        return entries.getOrPut(k) { Entry() }
    }

    private fun lower(m: HashMap<String, Int>, k: String, by: Int) {
        val v = (m[k] ?: return) - by
        if (v > 0) m[k] = v else m.remove(k)
    }

    private companion object {
        const val SURE = 2
        const val MAX = 8
        const val MAX_ENTRIES = 2000
    }
}
