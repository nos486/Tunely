package app.tunely

import app.tunely.service.ProbeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeRuleTest {
    private val rule = ProbeRule()
    private var now = 1_000L
    private var sent = 0L
    private var received = 0L

    /** Half a minute later, after [out] and [back] more bytes. */
    private fun look(out: Int = 0, back: Int = 0, must: Boolean = false, screenOn: Boolean = false): Boolean {
        now += 30_000
        sent += out
        received += back
        return rule.due(now, sent, received, must, screenOn)
    }

    @Test fun answersToProgramsAreProofEnough() {
        repeat(100) { assertFalse(look(out = 500, back = 900, screenOn = it % 2 == 0)) }
    }

    @Test fun asksWhenNothingComesBack() {
        assertFalse(look(out = 500, back = 900))
        assertTrue(look(out = 500))
        assertTrue(look(out = 1))
        assertFalse(look(back = 1))
    }

    @Test fun asksSeldomInAPocket() {
        val asked = (1..120).count { look() }
        assertTrue("$asked in an hour", asked in 10..12)
        // In use, nothing at all may mean that programs can't connect.
        assertTrue(look(screenOn = true))
    }

    @Test fun asksAlwaysForSomeoneWhoLooksOrAfterAFailure() {
        assertEquals(10, (1..10).count { look(out = 500, back = 900, must = true) })
    }
}
