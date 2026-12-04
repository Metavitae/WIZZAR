package com.metavitae.wizzar

import kotlin.math.max
import kotlin.math.sqrt

/** One hand point, 0..1 across the upright camera picture (z = rough depth). */
data class P(val x: Float, val y: Float, val z: Float = 0f)

/**
 * The hand signs WIZZAR reads. Finger rule copied read-only from Handloft (Gestures.classify, tuned on real hands
 * Oct-Nov 2026): a finger is straight when tip-to-wrist is 1.35x knuckle-to-wrist. Only signs that are clearly
 * different from each other are used, so a held pose is rarely mistaken (Finger Paint: held poses, not waves).
 */
enum class Sign(val wizardName: String, val how: String, val glyph: String) {
    ROCK("Rock", "closed fist", "✊"),
    BURST("Burst", "open hand, all fingers", "🖐"),
    WAND("Wand", "index finger up", "☝"),
    TWIN("Twin", "victory sign", "✌"),
    TRIDENT("Trident", "three fingers up", "Ψ"),
    GOAT("Goat", "index + little finger", "🤘"),
    WAVE("Wave", "thumb + little finger out", "🤙");
}

object Hand {
    const val EXTEND_RATIO = 1.35f
    const val THUMB_OUT = 0.8f
    private val FINGERS = listOf(5 to 8, 9 to 12, 13 to 16, 17 to 20) // index, middle, ring, little

    private fun d(a: P, b: P): Float {
        val dx = a.x - b.x; val dy = a.y - b.y; val dz = a.z - b.z
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    fun ratios(lm: List<P>): List<Float> = FINGERS.map { (k, t) -> d(lm[0], lm[t]) / max(1e-6f, d(lm[0], lm[k])) }
    fun thumbRatio(lm: List<P>): Float = d(lm[4], lm[9]) / max(1e-6f, d(lm[0], lm[9]))
    fun thumbOut(lm: List<P>): Boolean = thumbRatio(lm) >= THUMB_OUT

    /**
     * Thumb tip to little-finger tip, in palm lengths (wrist to middle knuckle). Wave spreads them wide (~1.5-2);
     * a fist keeps them close (~0.5). Added 0.1.1: the POCO read a sideways Wave as Rock 2 times in 10, because a
     * little finger and thumb pointing sideways look short to the camera; the spread stays big whichever way they point.
     */
    const val WAVE_SPREAD = 1.15f
    fun spread(lm: List<P>): Float = d(lm[4], lm[20]) / max(1e-6f, d(lm[0], lm[9]))

    /** The sign this hand shows, or null for anything else. */
    fun classify(lm: List<P>): Sign? {
        val e = ratios(lm).map { it > EXTEND_RATIO }
        return when {
            e[0] && !e[1] && !e[2] && !e[3] -> Sign.WAND
            e[0] && e[1] && !e[2] && !e[3] -> Sign.TWIN
            e[0] && e[1] && e[2] && !e[3] -> Sign.TRIDENT
            e[0] && !e[1] && !e[2] && e[3] -> Sign.GOAT
            !e[0] && !e[1] && !e[2] && e[3] && thumbOut(lm) -> Sign.WAVE
            !e[0] && !e[1] && !e[2] && spread(lm) >= WAVE_SPREAD -> Sign.WAVE
            e.all { it } -> Sign.BURST
            e.none { it } && !thumbOut(lm) -> Sign.ROCK
            else -> null
        }
    }
}

/**
 * A sign counts once it is HELD: seen in every reading for [holdMs]. A held sign is taken once; the same sign
 * counts again only after the hand shows something else (or nothing) in between.
 */
class Holder(private val holdMs: Long = HOLD_MS) {
    companion object { const val HOLD_MS = 450L }
    var current: Sign? = null; private set
    private var since = 0L
    private var taken = false

    /** How far the current sign is towards being held, 0..1 (for the ring on screen). */
    fun progress(now: Long): Float = if (current == null || taken) 0f else ((now - since).toFloat() / holdMs).coerceIn(0f, 1f)

    /** One reading in; returns the sign when it has just been held long enough. */
    fun feed(s: Sign?, now: Long): Sign? {
        if (s != current) { current = s; since = now; taken = false; return null }
        if (s == null || taken || now - since < holdMs) return null
        taken = true
        return s
    }

    fun reset() { current = null; taken = false }
}

/** Longer series = stronger spell (founder, Nov 30). Each spell starts with its own sign, so the start is never in doubt. */
enum class Spell(val title: String, val signs: List<Sign>, val power: Int, val blurb: String) {
    CLUCK("Cluck", listOf(Sign.WAND, Sign.BURST), 1, "turns the rival into a chicken"),
    BUBBLE("Bubble Bonk", listOf(Sign.ROCK, Sign.TWIN, Sign.BURST), 2, "traps the rival in a wobbly bubble"),
    BANANA("Banana Storm", listOf(Sign.GOAT, Sign.TRIDENT, Sign.WAVE, Sign.BURST), 3, "buries the rival in bananas");
}

/**
 * Follows the series being signed. A sign that starts a spell begins it; each next sign must be the spell's next one.
 * A wrong sign fizzles the series (or starts another spell, if it is a starting sign). Too long between signs = fizzle.
 */
class Spellbook(private val gapMs: Long = GAP_MS) {
    companion object { const val GAP_MS = 4000L }
    sealed class Ev {
        data class Step(val spell: Spell, val done: Int) : Ev()
        data class Cast(val spell: Spell) : Ev()
        data class Fizzle(val reason: String) : Ev()
    }

    var spell: Spell? = null; private set
    var done = 0; private set
    private var lastAt = 0L

    fun reset() { spell = null; done = 0 }

    /** Call often (every reading): a series left too long fizzles. */
    fun tick(now: Long): Ev? {
        if (spell != null && now - lastAt > gapMs) { reset(); return Ev.Fizzle("too slow") }
        return null
    }

    fun sign(s: Sign, now: Long): Ev? {
        lastAt = now
        val sp = spell
        if (sp != null && sp.signs[done] == s) {
            done++
            if (done == sp.signs.size) { reset(); return Ev.Cast(sp) }
            return Ev.Step(sp, done)
        }
        val start = Spell.values().firstOrNull { it.signs[0] == s }
        if (start != null) { spell = start; done = 1; return Ev.Step(start, 1) }
        if (sp != null) { reset(); return Ev.Fizzle("wrong sign: ${s.wizardName}") }
        return null
    }
}
