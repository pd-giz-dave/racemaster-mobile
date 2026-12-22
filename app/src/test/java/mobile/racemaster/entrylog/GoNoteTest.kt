package mobile.racemaster.entrylog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GoNoteTest {
    @Test
    fun `a GO row's note names the entry and reads back`() {
        val target = GoTarget("c0ffee-1234", 1343)
        assertEquals(target, parseGoNote(goNote(target)))
    }

    @Test
    fun `anything else is not a GO note`() {
        assertNull(parseGoNote(null))
        assertNull(parseGoNote(""))
        assertNull(parseGoNote("no-beacon"))
        assertNull(parseGoNote("go origin=abc line=x"))
        assertNull(parseGoNote("go origin= line=3"))
    }
}
