package com.vis.expressivekeyboard.data

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableIntStateOf
import com.vis.expressivekeyboard.engine.Dictionary
import com.vis.expressivekeyboard.engine.Tap
import kotlin.math.abs

/**
 * Experimental adaptive layout: learns where the user's finger really lands when they mean a letter.
 *
 * Every letter tap is remembered with where the finger touched. When the user corrects a typo, right away or
 * later (see [com.vis.expressivekeyboard.engine.CorrectionTracker]), the wrong letter's touch point is a sample
 * of where they aim for the *right* letter. Each letter keeps a slowly moving offset (in fractions of the key size) toward
 * those samples; hit-testing and the drawn key caps both follow it, so the layout drifts to fit the user.
 */
object AdaptiveKeys {
    /** Max drift of a key's target, as a fraction of key width / row height. */
    const val MAX_DX = 0.35f
    const val MAX_DY = 0.25f
    private const val RATE = 0.12f

    class Offset(var dx: Float, var dy: Float, var n: Int)

    private lateinit var sp: SharedPreferences
    private val offsets = HashMap<String, Offset>()

    /** Bumped whenever offsets change so Compose redraws the key caps. */
    val version = mutableIntStateOf(0)

    fun init(ctx: Context) {
        sp = ctx.getSharedPreferences("adaptive_keys", Context.MODE_PRIVATE)
        offsets.clear()
        for ((k, v) in sp.all) {
            val p = (v as? String)?.split(',') ?: continue
            if (p.size == 3) offsets[k] = Offset(p[0].toFloat(), p[1].toFloat(), p[2].toInt())
        }
        version.intValue++
    }

    private fun id(label: String) = "${Prefs.layout.value}:${label.lowercase()}"

    fun enabled() = Prefs.adaptiveKeys.value

    /** Learned offset for a letter key (fractions of its size), or null. */
    fun offset(label: String): Offset? = if (enabled()) offsets[id(label)] else null

    fun learnedKeys() = offsets.size
    fun corrections() = offsets.values.sumOf { it.n }

    fun reset() {
        offsets.clear()
        if (::sp.isInitialized) sp.edit().clear().apply()
        version.intValue++
    }

    /** How far (fraction of key width) a learned target may move a border; keys never get narrower than this. */
    const val MIN_WIDTH = 0.6f

    /**
     * Re-tiles each row of letters: every key's centre moves toward its learned target and the border between
     * two neighbours sits halfway between their moved centres. Row ends and borders next to non-letter keys stay
     * put, borders are kept in order with a minimum key width, so keys grow and shrink but never overlap.
     * [lefts]/[widths] are edited in place; [letter] marks letter keys, [label] gives their labels, [row] their rows.
     */
    fun retile(
        row: IntArray, letter: BooleanArray, label: Array<String>,
        lefts: FloatArray, widths: FloatArray, tops: FloatArray, heights: FloatArray,
    ) {
        if (!enabled()) return
        retileRows(row, letter, label, tops, heights)
        var i = 0
        val n = row.size
        while (i < n) {
            if (!letter[i]) { i++; continue }
            var j = i
            while (j + 1 < n && letter[j + 1] && row[j + 1] == row[i]) j++
            if (j > i) retileRun(i, j, label, lefts, widths)
            i = j + 1
        }
    }

    /** Most a border between two letter rows may move, as a fraction of row height (so rows never get shorter than 70%). */
    private const val MAX_ROW_SHIFT = 0.3f

    /**
     * Vertical scaling: if a row's letters are usually pressed low (or the row below is pressed high), the border
     * between the two rows moves, making one row taller and the other shorter. Rows stay edge to edge.
     */
    private fun retileRows(row: IntArray, letter: BooleanArray, label: Array<String>, tops: FloatArray, heights: FloatArray) {
        val rows = row.maxOrNull() ?: return
        // each row's vertical drift, weighted by how often its keys were corrected
        val dy = FloatArray(rows + 1)
        val hasLetters = BooleanArray(rows + 1)
        val weight = FloatArray(rows + 1)
        for (i in row.indices) {
            if (!letter[i]) continue
            hasLetters[row[i]] = true
            val o = offsets[id(label[i])] ?: continue
            dy[row[i]] += o.dy * o.n
            weight[row[i]] += o.n.toFloat()
        }
        for (r in 0..rows) if (weight[r] > 0f) dy[r] /= weight[r]
        val top = FloatArray(rows + 1) { r -> tops[row.indexOfFirst { it == r }] }
        val h = FloatArray(rows + 1) { r -> heights[row.indexOfFirst { it == r }] }
        val newTop = top.copyOf()
        val newBottom = FloatArray(rows + 1) { top[it] + h[it] }
        for (r in 0 until rows) {
            if (!hasLetters[r] || !hasLetters[r + 1]) continue
            // positive dy = pressed lower than the centre; the border follows the average of both rows
            val shift = ((dy[r] + dy[r + 1]) / 2f).coerceIn(-MAX_ROW_SHIFT, MAX_ROW_SHIFT) * minOf(h[r], h[r + 1])
            newBottom[r] += shift
            newTop[r + 1] += shift
        }
        for (i in row.indices) { tops[i] = newTop[row[i]]; heights[i] = newBottom[row[i]] - newTop[row[i]] }
    }

    private fun retileRun(a: Int, b: Int, label: Array<String>, lefts: FloatArray, widths: FloatArray) {
        val cnt = b - a + 1
        val c = FloatArray(cnt) { k ->
            val idx = a + k
            var dx = offsets[id(label[idx])]?.dx ?: 0f
            // a key at a fixed edge can't move past it: moving toward it would only shrink the key, so it doesn't
            if (k == 0 && dx < 0f) dx = 0f
            if (k == cnt - 1 && dx > 0f) dx = 0f
            lefts[idx] + widths[idx] / 2f + dx * widths[idx]
        }
        val start = lefts[a]
        val end = lefts[b] + widths[b]
        val bounds = FloatArray(cnt + 1)
        bounds[0] = start; bounds[cnt] = end
        for (k in 1 until cnt) bounds[k] = (c[k - 1] + c[k]) / 2f
        for (k in 1 until cnt) bounds[k] = maxOf(bounds[k], bounds[k - 1] + widths[a + k - 1] * MIN_WIDTH)
        for (k in cnt - 1 downTo 1) bounds[k] = minOf(bounds[k], bounds[k + 1] - widths[a + k] * MIN_WIDTH)
        for (k in 0 until cnt) { lefts[a + k] = bounds[k]; widths[a + k] = bounds[k + 1] - bounds[k] }
    }

    // ------------------------------------------------------------------ learning

    /** The user corrected a letter: [tap] was meant for the key [intended] (see CorrectionTracker). */
    fun learn(tap: Tap, intended: Char) {
        if (!enabled()) return
        val label = if (intended in tap.geometry.keys) intended else Dictionary.baseChar(intended)
        val key = tap.geometry.keys[label] ?: return
        val sx = (tap.x - key.cx) / key.w
        val sy = (tap.y - key.cy) / key.h
        // a slip lands close to the key it was meant for; anything further away was a different letter on purpose
        if (abs(sx) >= 1.6f || abs(sy) >= 1.4f) return
        // a single wild sample only nudges; the clamp keeps the layout recognisable
        val id = "${tap.geometry.layout}:$label"
        val o = offsets.getOrPut(id) { Offset(0f, 0f, 0) }
        val rate = RATE / (1f + o.n * 0.02f).coerceAtMost(2f)
        o.dx = (o.dx + (sx.coerceIn(-1f, 1f) * 0.6f - o.dx) * rate).coerceIn(-MAX_DX, MAX_DX)
        o.dy = (o.dy + (sy.coerceIn(-1f, 1f) * 0.6f - o.dy) * rate).coerceIn(-MAX_DY, MAX_DY)
        o.n++
        sp.edit().putString(id, "${o.dx},${o.dy},${o.n}").apply()
        version.intValue++
    }
}
