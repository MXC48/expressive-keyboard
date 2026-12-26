package com.vis.expressivekeyboard.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CorrectionTrackerTest {
    private val dictionary = ("the quick brown fox and a lot of well will hate good food we went home then there hello " +
        "world i see you said it keyboard").split(' ').toSet()
    private val taps = ArrayList<String>()
    private val fixes = ArrayList<String>()
    private val rejected = ArrayList<String>()
    private val removed = ArrayList<String>()
    private val t = CorrectionTracker(object : CorrectionTracker.Sink {
        override fun isWord(word: String) = word.lowercase() in dictionary
        override fun isDictionaryWord(word: String) = isWord(word)
        override fun onTapFix(tap: Tap, intended: Char) { taps += "${tap.key}>$intended" }
        override fun onWordFix(typed: String, meant: String) { fixes += "$typed>$meant" }
        override fun onAutoRejected(typed: String, auto: String) { rejected += "$typed>$auto" }
        override fun onTypoRemoved(word: String) { removed += word }
    })
    private val geo = KeyGeometry("qwerty", emptyMap())

    private fun rec(typed: String, committed: String = typed) =
        WordRecord(typed, committed, typed.lowercase().map { Tap(it, 0f, 0f, geo) })
    private fun typed(text: String) = text.split(' ').forEach { t.remember(rec(it)) }
    private fun win(before: String, after: String = "", selected: String = "", live: WordRecord? = null) = TextWindow(before, selected, after, live)

    @Test fun fixWhileTyping() {
        t.beforeEdit(win("thw", live = rec("thw")))
        t.wordFinished(win("the "))
        assertEquals(listOf("w>e"), taps)
        assertTrue(fixes.isEmpty())
    }

    @Test fun unfinishedWordDeletedAndRetyped() {
        t.beforeEdit(win("so qn", live = rec("qn")))
        t.wordFinished(win("so and "))
        assertEquals(listOf("q>a"), taps)
    }

    @Test fun twoWrongTriesInARow() {
        t.beforeEdit(win("thw", live = rec("thw")))
        t.beforeEdit(win("thr", live = rec("thr")))
        t.wordFinished(win("the "))
        assertEquals(listOf("w>e", "r>e"), taps)
    }

    @Test fun cameBackLaterAndFixedOneLetter() {
        typed("thw quick brown fox")
        t.beforeEdit(win("thw", " quick brown fox"))
        t.update(win("th", " quick brown fox"))
        t.update(win("the", " quick brown fox"))
        t.finish() // cursor tapped elsewhere, no space typed
        assertEquals(listOf("w>e"), taps)
        assertEquals(listOf("thw>the"), fixes)
        assertEquals(listOf("thw"), removed)
    }

    @Test fun deletedThePhraseAndTypedItAgain() {
        typed("thw quick briwn fox")
        t.beforeEdit(win("thw quick briwn fox "))
        for (s in listOf("the ", "the quick ", "the quick brown ")) t.wordFinished(win(s))
        assertEquals(listOf("w>e", "i>o"), taps)
        assertEquals(listOf("thw>the", "briwn>brown"), fixes)
    }

    @Test fun selectedTheWordAndTypedOverIt() {
        typed("see thw fox")
        t.beforeEdit(win("see ", " fox", selected = "thw"))
        t.update(win("see the", " fox"))
        t.finish()
        assertEquals(listOf("w>e"), taps)
    }

    @Test fun cursorInTheMiddleOfAWord() {
        typed("keyviard")
        t.beforeEdit(win("keyvi", "ard"))
        t.update(win("keybo", "ard"))
        t.finish()
        assertEquals(listOf("v>b", "i>o"), taps)
    }

    @Test fun editedAnAlreadySentMessage() {
        typed("thw quick fox")
        typed("hello world")
        t.beforeEdit(win("thw", " quick fox"))
        t.wordFinished(win("the ", " quick fox"))
        assertEquals(listOf("w>e"), taps)
    }

    @Test fun autocorrectedWrongThenFixed() {
        t.remember(rec("hte", "hate"))
        t.beforeEdit(win("hate "))
        t.remember(rec("the"))
        t.wordFinished(win("the "))
        assertEquals(listOf("hte>hate"), rejected)
        assertEquals(listOf("hte>the"), fixes)
        assertTrue(taps.isEmpty()) // swapped letters are not missed keys
        assertTrue(removed.isEmpty())
    }

    @Test fun insistsOnTheirOwnSpelling() {
        t.remember(rec("hte", "hate"))
        t.beforeEdit(win("hate "))
        t.update(win(""))
        assertTrue(t.justRemoved("hte", "hate"))
        t.remember(rec("hte"))
        t.wordFinished(win("hte "))
        assertEquals(listOf("hte>hate"), rejected)
        assertEquals(listOf("hte>hte"), fixes)
        t.finish()
        assertFalse(t.justRemoved("hte", "hate"))
    }

    @Test fun autocorrectsOwnGuessIsNotAUserFix() {
        typed("thw")
        t.beforeEdit(win("thw "))
        t.remember(rec("thr", "the"))
        t.wordFinished(win("the "))
        assertTrue(fixes.isEmpty() && taps.isEmpty())
    }

    @Test fun changedTheirMind() {
        typed("good fox")
        t.beforeEdit(win("good", " fox"))
        t.wordFinished(win("food ", " fox"))
        assertTrue(taps.isEmpty())
        typed("we went home")
        t.beforeEdit(win("we went home"))
        t.wordFinished(win("we said "))
        assertTrue(taps.isEmpty())
    }

    @Test fun learnsEachTapOnce() {
        typed("thw")
        repeat(3) {
            t.beforeEdit(win("thw "))
            t.wordFinished(win("the "))
            t.finish()
        }
        assertEquals(listOf("w>e"), taps)
        assertEquals(3, fixes.size)
    }

    @Test fun missingSpace() {
        typed("alot")
        t.beforeEdit(win("a", "lot"))
        t.wordFinished(win("a ", "lot"))
        assertEquals(listOf("alot>a lot"), fixes)
    }

    @Test fun pickedFromTheStrip() {
        t.picked(rec("wprld"), "world")
        t.picked(rec("hel"), "hello") // completion
        assertEquals(listOf("p>o"), taps)
        assertEquals(listOf("wprld>world"), fixes)
    }

    @Test fun editorThatHidesItsText() {
        t.beforeEdit(win("", live = rec("thw")))
        t.update(win("", live = rec("the")))
        t.finish()
        assertEquals(listOf("w>e"), taps)
    }

    @Test fun capitalAtSentenceStartIsNotPartOfTheFix() {
        typed("Thw")
        t.beforeEdit(win("Thw "))
        t.wordFinished(win("The "))
        assertEquals(listOf("thw>the"), fixes)
    }

    @Test fun unfinishedOrUnknownReplacementTeachesNothing() {
        typed("thw quick")
        t.beforeEdit(win("thw", " quick"))
        t.update(win("thx", " quick"))
        t.finish()
        assertTrue(taps.isEmpty() && fixes.isEmpty())
    }
}

class FixMemoryTest {
    private val m = FixMemory()

    @Test fun secondTimeMakesItSure() {
        m.learn("hte", "the")
        assertFalse(m.fixFor("hte")!!.sure)
        m.learn("hte", "the")
        assertTrue(m.fixFor("HTE")!!.sure)
        assertEquals("the", m.fixFor("hte")!!.word)
    }

    @Test fun followsAChangeOfHabit() {
        repeat(3) { m.learn("ill", "I'll") }
        repeat(3) { m.learn("ill", "will") }
        assertEquals("will", m.fixFor("ill")!!.word)
    }

    @Test fun undoingAFixTurnsItOff() {
        repeat(2) { m.learn("mimi", "mini") }
        m.reject("mimi", "mini")
        assertEquals(null, m.fixFor("mimi"))
        assertFalse(m.isRejected("mimi", "mini"))
        m.reject("mimi", "Mini")
        assertTrue(m.isRejected("mimi", "mini"))
        m.learn("mimi", "mini")
        assertFalse(m.isRejected("mimi", "mini"))
    }
}
