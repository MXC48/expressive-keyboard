package com.vis.expressivekeyboard.engine

import java.text.Normalizer
import kotlin.math.min

/** Where a letter key sits when the layout is not adapted: centre and size in pixels. */
class KeyBox(val cx: Float, val cy: Float, val w: Float, val h: Float)

/** The unadapted letter keys a tap was made on (rotation or another layout gives a new one). */
class KeyGeometry(val layout: String, val keys: Map<Char, KeyBox>)

/** One letter tap: the key it hit and where the finger touched. [used] once something was learned from it. */
class Tap(val key: Char, val x: Float, val y: Float, val geometry: KeyGeometry) {
    var used = false
}

/** A finished word: the letters as [typed], what ended up in the text, and the taps behind each typed letter. */
class WordRecord(val typed: String, val committed: String, val taps: List<Tap?>, val gesture: Boolean = false) {
    val autocorrected get() = !typed.equals(committed, ignoreCase = true)
}

/** The text around the cursor. [live] is the word still being typed; [before] ends with it. */
class TextWindow(val before: String, val selected: String, val after: String, val live: WordRecord? = null) {
    val text get() = before + selected + after
}

/**
 * Finds out what the user corrects, whenever and however they do it.
 *
 * An *episode* starts when existing text is about to change (a delete, typing over a selection, typing inside a
 * word). The text is remembered as it was, once per run of deletes. Each time a word is finished, or the cursor
 * leaves, those versions are compared word by word with the current text, so it makes no difference whether the
 * user fixed a letter straight away, deleted the whole phrase and typed it again, or came back much later.
 *
 * Recent words are kept (in memory only) with their taps, which is what lets a late fix, or an edit of a message
 * that was already sent, still tell where the finger landed.
 */
class CorrectionTracker(private val sink: Sink) {
    interface Sink {
        /** A word in the dictionaries or learned from the user. */
        fun isWord(word: String): Boolean
        /** A word in the shipped dictionaries. */
        fun isDictionaryWord(word: String): Boolean
        /** [tap] was meant for [intended]. */
        fun onTapFix(tap: Tap, intended: Char)
        /** The user typed [typed] and turned it into [meant] (equal when they insist on their own spelling). */
        fun onWordFix(typed: String, meant: String)
        /** Autocorrect turned [typed] into [auto] and the user changed it. */
        fun onAutoRejected(typed: String, auto: String)
        /** [word] was in the text as typed but turned out to be a typo. */
        fun onTypoRemoved(word: String)
    }

    private class Token(val text: String, val live: Boolean, val record: WordRecord?) {
        val lower = text.lowercase()
    }

    private val history = ArrayDeque<WordRecord>()
    private val versions = ArrayList<List<Token>>()
    private var current: List<Token> = emptyList()
    private val done = HashSet<String>()
    private var wordsSinceEdit = 0

    /** True while text that was there before is being changed. */
    val isOpen get() = versions.isNotEmpty()

    /** Remembers a word that has just been finished. */
    fun remember(record: WordRecord) {
        if (record.typed.isEmpty() || record.committed.isEmpty()) return
        history.addLast(record)
        while (history.size > MAX_HISTORY) history.removeFirst()
    }

    /** The latest finished word that reads [committed]. */
    fun find(committed: String): WordRecord? {
        val c = normal(committed)
        return history.lastOrNull { it.committed.equals(c, ignoreCase = true) }
    }

    /** Call before existing text changes. */
    fun beforeEdit(w: TextWindow) {
        val tokens = tokenize(w)
        if (tokens.isEmpty()) return
        if (versions.size == MAX_VERSIONS) versions.removeAt(1) // keep the original text, it holds the first mistakes
        versions += tokens
        current = tokens
        wordsSinceEdit = 0
    }

    /** Call when the text changed during an episode. */
    fun update(w: TextWindow) {
        if (isOpen) current = tokenize(w)
    }

    /** A word was finished: learn from what is fixed so far. */
    fun wordFinished(w: TextWindow) {
        if (!isOpen) return
        update(w)
        learn()
        if (++wordsSinceEdit >= MAX_WORDS_SINCE_EDIT) drop()
    }

    /** The cursor left or the field closed. Uses the last text seen, because a sent message is already gone. */
    fun finish() {
        if (!isOpen) return
        learn()
        drop()
    }

    /** Forgets the episode (the text was changed by something other than typing). */
    fun drop() {
        versions.clear(); done.clear(); current = emptyList(); wordsSinceEdit = 0
    }

    /** The user tapped [picked] in the suggestion strip while [typed] was being typed. */
    fun picked(typed: WordRecord, picked: String) {
        if (typed.gesture || normal(picked).startsWith(typed.typed, ignoreCase = true)) return // a completion, not a fix
        compare(Token(typed.typed, false, typed), Token(normal(picked), false, null), inText = false)
    }

    /** True if the user has just removed [auto], which autocorrect had made of [typed]: don't do it to them again. */
    fun justRemoved(typed: String, auto: String): Boolean {
        val a = auto.lowercase()
        return versions.any { v ->
            v.any { it.lower == a && it.record?.typed.equals(typed, ignoreCase = true) } &&
                v.count { it.lower == a } > current.count { it.lower == a }
        }
    }

    // ------------------------------------------------------------------ comparing texts

    private fun tokenize(w: TextWindow): List<Token> {
        val live = w.live
        val text = normal(w.text)
        // some editors don't show us their text: the word being typed is all there is
        if (text.isBlank()) return if (live != null) listOf(Token(live.typed, true, live)) else emptyList()
        val found = WORD.findAll(text).toMutableList()
        // the window can start or end inside a word
        if (w.before.length >= WINDOW_BEFORE && found.firstOrNull()?.range?.first == 0) found.removeAt(0)
        if (w.after.length >= WINDOW_AFTER && found.lastOrNull()?.range?.last == text.length - 1) found.removeAt(found.size - 1)
        return found.map { m ->
            val word = m.value
            val isLive = live != null && w.selected.isEmpty() && m.range.last + 1 == w.before.length && word.equals(live.typed, ignoreCase = true)
            Token(word, isLive, if (isLive) live else find(word))
        }
    }

    private fun learn() {
        for (v in versions) for ((old, new) in pair(v, current)) {
            if (new.size == 2) splitFixed(old, new[0].text + " " + new[1].text)
            else compare(old, new[0], inText = !old.live)
        }
    }

    /** Lines two texts up word by word; returns the words that were changed into something similar. */
    private fun pair(old: List<Token>, new: List<Token>): List<Pair<Token, List<Token>>> {
        val n = old.size; val m = new.size
        val cost = Array(n + 1) { FloatArray(m + 1) }
        val step = Array(n + 1) { IntArray(m + 1) }
        for (i in 0..n) for (j in 0..m) {
            if (i == 0 && j == 0) continue
            var best = Float.MAX_VALUE; var how = 0
            fun offer(c: Float, s: Int) { if (c < best) { best = c; how = s } }
            if (i > 0 && j > 0) {
                val a = old[i - 1]; val b = new[j - 1]
                if (a.lower == b.lower) offer(cost[i - 1][j - 1], SAME)
                else likeness(a, b)?.let { offer(cost[i - 1][j - 1] + 0.5f + 0.1f * it, CHANGED) }
                if (j > 1 && !a.live && a.lower.length >= 3 && a.lower == new[j - 2].lower + b.lower) offer(cost[i - 1][j - 2] + 0.6f, SPLIT)
            }
            if (i > 0) offer(cost[i - 1][j] + 1f, REMOVED)
            if (j > 0) offer(cost[i][j - 1] + 1f, ADDED)
            cost[i][j] = best; step[i][j] = how
        }
        val out = ArrayList<Pair<Token, List<Token>>>()
        var i = n; var j = m
        while (i > 0 || j > 0) when (step[i][j]) {
            SAME -> { i--; j-- }
            CHANGED -> { out += old[i - 1] to listOf(new[j - 1]); i--; j-- }
            SPLIT -> { out += old[i - 1] to listOf(new[j - 2], new[j - 1]); i--; j -= 2 }
            REMOVED -> i--
            else -> j--
        }
        return out.asReversed()
    }

    /** Number of edits between two words, or null if they are too different to be a correction. */
    private fun likeness(old: Token, new: Token): Int? {
        val typed = old.record?.typed ?: old.text
        return listOfNotNull(edits(old.text, new.text, old.live), edits(typed, new.text, old.live)).minOrNull()
    }

    private fun edits(a: String, b: String, open: Boolean): Int? {
        val limit = when (if (open) a.length else min(a.length, b.length)) { in 0..3 -> 1; in 4..6 -> 2; else -> 3 }
        return align(a, b, open).edits.takeIf { it <= limit }
    }

    private fun compare(old: Token, new: Token, inText: Boolean) {
        val rec = old.record
        if (rec?.gesture == true) return // a glide has no taps, and its word was a guess rather than a spelling
        val typed = (rec?.typed ?: old.text).lowercase()
        val insists = typed == new.lower
        if (insists && rec?.autocorrected != true) return // only the capitals changed
        if (!insists && !sink.isWord(new.text)) return // still wrong, or not finished
        // the replacement itself came from autocorrect: that is our guess, not the user's
        if (inText && find(new.text)?.let { it.autocorrected && it !== rec } == true) return

        if (!insists && rec != null) learnTaps(rec, typed, new.lower, old.live)
        if (old.live || typed.length < 2 || typed.any { it.isDigit() }) return
        if (!done.add(typed + ">" + new.lower) && inText) return
        if (rec?.autocorrected == true && old.lower != new.lower) sink.onAutoRejected(typed, old.lower)
        if (!insists) {
            if (edits(typed, new.lower, false) == null) return
            if (rec == null && sink.isDictionaryWord(typed)) return // not known to be typed here, and not a typo
        }
        sink.onWordFix(typed, if (old.text[0].isUpperCase()) decapitalize(new.text) else new.text)
        if (!insists && inText && rec?.autocorrected != true) sink.onTypoRemoved(old.lower)
    }

    /** "alot" -> "a lot" */
    private fun splitFixed(old: Token, meant: String) {
        val rec = old.record
        if (rec?.gesture == true || rec?.autocorrected == true || meant.split(' ').any { !sink.isWord(it) }) return
        if (!done.add(old.lower + ">" + meant.lowercase())) return
        sink.onWordFix(old.lower, if (old.text[0].isUpperCase()) decapitalize(meant) else meant)
        sink.onTypoRemoved(old.lower)
    }

    private fun learnTaps(rec: WordRecord, typed: String, meant: String, open: Boolean) {
        if (rec.taps.size != typed.length || edits(typed, meant, open) == null) return
        for ((i, j) in align(typed, meant, open).swaps) {
            val tap = rec.taps[i] ?: continue
            if (tap.used) continue
            // if the word also exists with the "wrong" letter, the user may simply have changed their mind
            val other = meant.substring(0, j) + typed[i] + meant.substring(j + 1)
            if (if (other == typed) sink.isDictionaryWord(other) else sink.isWord(other)) continue
            tap.used = true
            sink.onTapFix(tap, meant[j])
        }
    }

    /** [swaps]: (index typed, index meant) of letters typed instead of another one. */
    class Alignment(val edits: Int, val swaps: List<Pair<Int, Int>>)

    companion object {
        /** How much text around the cursor a [TextWindow] should hold. */
        const val WINDOW_BEFORE = 240
        const val WINDOW_AFTER = 120
        private const val MAX_HISTORY = 400
        private const val MAX_VERSIONS = 6
        private const val MAX_WORDS_SINCE_EDIT = 12
        private const val SAME = 1
        private const val CHANGED = 2
        private const val SPLIT = 3
        private const val REMOVED = 4
        private const val ADDED = 5
        private val WORD = Regex("[\\p{L}\\p{N}]+(?:'[\\p{L}\\p{N}]+)*")

        private fun normal(s: String) = s.replace('\u2019', '\'')

        private fun decapitalize(s: String) =
            if (s.length > 1 && s[1].isUpperCase()) s else s.replaceFirstChar { it.lowercaseChar() }

        private fun fold(c: Char): Char =
            if (c.code < 128) c.lowercaseChar() else Normalizer.normalize(c.lowercase(), Normalizer.Form.NFD)[0]

        /**
         * Letter by letter comparison that knows swapped neighbours ("hte"), so those aren't mistaken for two missed
         * keys. With [open] the typed word was unfinished: letters added at its end are not edits.
         */
        fun align(typed: String, meant: String, open: Boolean): Alignment {
            val n = typed.length; val m = meant.length
            val a = CharArray(n) { fold(typed[it]) }; val b = CharArray(m) { fold(meant[it]) }
            val d = Array(n + 1) { i -> IntArray(m + 1) { j -> if (i == 0) j else if (j == 0) i else 0 } }
            for (i in 1..n) for (j in 1..m) {
                var v = d[i - 1][j - 1] + (if (a[i - 1] == b[j - 1]) 0 else 1)
                v = min(v, min(d[i - 1][j], d[i][j - 1]) + 1)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) v = min(v, d[i - 2][j - 2] + 1)
                d[i][j] = v
            }
            // for an unfinished word prefer the end nearest to its own length
            var j = if (open) (0..m).minWith(compareBy({ d[n][it] }, { kotlin.math.abs(it - n) })) else m
            var i = n
            val edits = d[i][j]
            val swaps = ArrayList<Pair<Int, Int>>()
            while (i > 0 && j > 0) {
                val same = a[i - 1] == b[j - 1]
                when {
                    same && d[i][j] == d[i - 1][j - 1] -> { i--; j-- }
                    i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1] && d[i][j] == d[i - 2][j - 2] + 1 -> { i -= 2; j -= 2 }
                    !same && d[i][j] == d[i - 1][j - 1] + 1 -> { swaps += (i - 1) to (j - 1); i--; j-- }
                    d[i][j] == d[i - 1][j] + 1 -> i--
                    else -> j--
                }
            }
            return Alignment(edits, swaps.asReversed())
        }
    }
}
