package com.vis.expressivekeyboard.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File

/** Learned words, learned word pairs, typo fixes and blocked suggestions. Persisted as JSON. */
object UserDictionary {
    private var file: File? = null
    private val words = HashMap<String, Pair<String, Int>>() // lower -> (display, count)
    private val bigrams = HashMap<String, HashMap<String, Int>>() // prevLower -> (word display -> count)
    private val blocked = HashSet<String>()
    private val fixes = FixMemory()
    private val handler = Handler(Looper.getMainLooper())
    private val saver = Runnable { save() }

    @Synchronized
    fun load(ctx: Context) {
        val f = File(ctx.filesDir, "user_dict.json")
        file = f
        if (!f.exists()) return
        runCatching {
            val o = JSONObject(f.readText())
            o.optJSONObject("w")?.let { w ->
                w.keys().forEach { k -> val e = w.getJSONArray(k); words[k] = e.getString(0) to e.getInt(1) }
            }
            o.optJSONObject("b")?.let { b ->
                b.keys().forEach { k ->
                    val inner = b.getJSONObject(k); val m = HashMap<String, Int>()
                    inner.keys().forEach { m[it] = inner.getInt(it) }
                    bigrams[k] = m
                }
            }
            o.optJSONObject("f")?.let { f0 ->
                f0.keys().forEach { k ->
                    val e = f0.getJSONObject(k)
                    fixes.entries[k] = FixMemory.Entry(counts(e.optJSONObject("m")), counts(e.optJSONObject("r")))
                }
            }
            o.optJSONArray("x")?.let { x -> for (i in 0 until x.length()) blocked += x.getString(i) }
        }
    }

    private fun counts(o: JSONObject?): HashMap<String, Int> {
        val m = HashMap<String, Int>()
        o?.keys()?.forEach { m[it] = o.getInt(it) }
        return m
    }

    @Synchronized
    private fun save() {
        val f = file ?: return
        val o = JSONObject()
        val w = JSONObject(); words.forEach { (k, v) -> w.put(k, org.json.JSONArray().put(v.first).put(v.second)) }
        val b = JSONObject(); bigrams.forEach { (k, m) -> b.put(k, JSONObject(m as Map<*, *>)) }
        val fx = JSONObject()
        fixes.entries.forEach { (k, e) ->
            fx.put(k, JSONObject().put("m", JSONObject(e.meant as Map<*, *>)).put("r", JSONObject(e.rejected as Map<*, *>)))
        }
        o.put("w", w).put("b", b).put("f", fx).put("x", org.json.JSONArray(blocked.toList()))
        runCatching { f.writeText(o.toString()) }
    }

    private fun scheduleSave() {
        handler.removeCallbacks(saver)
        handler.postDelayed(saver, 4000)
    }

    @Synchronized fun count(lower: String): Int = words[lower]?.second ?: 0
    @Synchronized fun display(lower: String): String? = words[lower]?.first
    @Synchronized fun isBlocked(lower: String) = lower in blocked
    @Synchronized fun bigram(prevLower: String, wordLower: String): Int =
        bigrams[prevLower]?.entries?.firstOrNull { it.key.lowercase() == wordLower }?.value ?: 0
    @Synchronized fun successors(prevLower: String): List<Pair<String, Int>> =
        bigrams[prevLower]?.map { it.key to it.value } ?: emptyList()
    @Synchronized fun snapshotWords(): List<Pair<String, Pair<String, Int>>> = words.map { it.key to it.value }
    @Synchronized fun learnedCount() = words.size

    /** Learn a word that is not in the main dictionary. */
    @Synchronized
    fun learnWord(word: String, weight: Int = 1) {
        if (word.length < 2 || word.length > 40 || !word.any { it.isLetter() } || word.any { it.isWhitespace() }) return
        val l = word.lowercase()
        blocked.remove(l)
        val cur = words[l]
        words[l] = (cur?.first ?: word) to ((cur?.second ?: 0) + weight)
        scheduleSave()
    }

    /** [word] was learned from the text but the user has corrected it: it was a typo, not a word. */
    @Synchronized
    fun unlearnWord(word: String) {
        val l = word.lowercase()
        val cur = words[l] ?: return
        if (cur.second > 1) words[l] = cur.first to cur.second - 1
        else {
            words.remove(l)
            bigrams.remove(l)
            bigrams.values.forEach { m -> m.keys.removeAll { it.lowercase() == l } }
        }
        scheduleSave()
    }

    /** The user turned [typed] into [meant] (equal: they want it left alone). */
    @Synchronized
    fun learnFix(typed: String, meant: String) { fixes.learn(typed, meant); scheduleSave() }

    /** The user undid the autocorrection of [typed] to [auto]. */
    @Synchronized
    fun rejectFix(typed: String, auto: String) { fixes.reject(typed, auto); scheduleSave() }

    @Synchronized fun fixFor(typed: String): FixMemory.Fix? = fixes.fixFor(typed)
    @Synchronized fun isFixRejected(typed: String, auto: String) = fixes.isRejected(typed, auto)

    @Synchronized
    fun learnBigram(prev: String, word: String) {
        if (word.isEmpty() || word.length > 40 || word.any { it.isWhitespace() }) return
        val m = bigrams.getOrPut(prev.lowercase()) { HashMap() }
        val key = m.keys.firstOrNull { it.lowercase() == word.lowercase() } ?: word
        m[key] = (m[key] ?: 0) + 1
        if (m.size > 60) {
            m.entries.minByOrNull { it.value }?.let { m.remove(it.key) }
        }
        if (bigrams.size > 20000) bigrams.keys.firstOrNull()?.let { bigrams.remove(it) }
        scheduleSave()
    }

    @Synchronized
    fun block(word: String) {
        val l = word.lowercase()
        blocked += l
        words.remove(l)
        fixes.forget(l)
        bigrams.values.forEach { m -> m.keys.filter { it.lowercase() == l }.forEach { m.remove(it) } }
        scheduleSave()
    }

    @Synchronized
    fun clear() {
        words.clear(); bigrams.clear(); blocked.clear(); fixes.entries.clear(); scheduleSave()
    }
}
