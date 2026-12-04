package com.metavitae.wizzar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpellsTest {
    /** A flat test hand: wrist at the bottom, each finger either straight up or curled back to its knuckle. */
    private fun hand(index: Boolean, middle: Boolean, ring: Boolean, little: Boolean, thumbOut: Boolean = false): List<P> {
        val pts = MutableList(21) { P(0.5f, 0.9f) }
        pts[0] = P(0.5f, 0.9f)
        val xs = listOf(0.44f, 0.5f, 0.56f, 0.62f)
        val up = listOf(index, middle, ring, little)
        for (f in 0..3) {
            val k = 5 + f * 4
            pts[k] = P(xs[f], 0.6f)
            for (j in 1..3) pts[k + j] = if (up[f]) P(xs[f], 0.6f - 0.08f * j) else P(xs[f], 0.65f)
        }
        pts[2] = P(0.42f, 0.75f); pts[3] = P(0.4f, 0.72f)
        pts[4] = if (thumbOut) P(0.2f, 0.65f) else P(0.48f, 0.62f)
        return pts
    }

    @Test fun signsAreRead() {
        assertEquals(Sign.ROCK, Hand.classify(hand(false, false, false, false)))
        assertEquals(Sign.BURST, Hand.classify(hand(true, true, true, true)))
        assertEquals(Sign.WAND, Hand.classify(hand(true, false, false, false)))
        assertEquals(Sign.TWIN, Hand.classify(hand(true, true, false, false)))
        assertEquals(Sign.TRIDENT, Hand.classify(hand(true, true, true, false)))
        assertEquals(Sign.GOAT, Hand.classify(hand(true, false, false, true)))
        assertEquals(Sign.WAVE, Hand.classify(hand(false, false, false, true, thumbOut = true)))
        assertNull(Hand.classify(hand(false, false, false, true)))
    }

    /** 0.1.1: a sideways Wave (little finger and thumb short to the camera, but spread wide) is Wave, not Rock. */
    @Test fun sidewaysWaveIsNotRock() {
        val h = hand(false, false, false, false).toMutableList()
        h[20] = P(0.80f, 0.62f); h[19] = P(0.74f, 0.62f)   // little finger pointing sideways, tip near knuckle height
        h[4] = P(0.22f, 0.70f)                              // thumb out the other side
        assertEquals(Sign.WAVE, Hand.classify(h))
        assertEquals(Sign.ROCK, Hand.classify(hand(false, false, false, false)))  // a real fist stays Rock
    }

    @Test fun signMustBeHeld() {
        val h = Holder(450)
        assertNull(h.feed(Sign.WAND, 0))
        assertNull(h.feed(Sign.WAND, 300))
        assertEquals(Sign.WAND, h.feed(Sign.WAND, 460))
        assertNull(h.feed(Sign.WAND, 900))          // taken once only
        assertNull(h.feed(null, 1000))
        assertNull(h.feed(Sign.WAND, 1100))
        assertEquals(Sign.WAND, h.feed(Sign.WAND, 1600))
        assertNull(h.feed(Sign.ROCK, 1700))         // a flicker resets the hold
        assertNull(h.feed(Sign.BURST, 1800))
        assertNull(h.feed(Sign.BURST, 2000))
    }

    @Test fun everySpellCasts() {
        for (sp in Spell.values()) {
            val b = Spellbook()
            var last: Spellbook.Ev? = null
            sp.signs.forEachIndexed { i, s -> last = b.sign(s, i * 1000L) }
            assertEquals(Spellbook.Ev.Cast(sp), last)
        }
    }

    @Test fun wrongSignFizzlesOrRestarts() {
        val b = Spellbook()
        b.sign(Sign.GOAT, 0)
        assertTrue(b.sign(Sign.TWIN, 500) is Spellbook.Ev.Fizzle)
        b.sign(Sign.GOAT, 1000)
        assertEquals(Spellbook.Ev.Step(Spell.CLUCK, 1), b.sign(Sign.WAND, 1500))   // a starting sign begins its own spell
        assertTrue(b.tick(6000) is Spellbook.Ev.Fizzle)                           // too slow
        assertNull(b.spell)
    }

    @Test fun startsAreUniqueAndLongerIsStronger() {
        assertEquals(Spell.values().size, Spell.values().map { it.signs[0] }.toSet().size)
        Spell.values().forEach { assertEquals(it.signs.size - 1, it.power) }
    }
}
