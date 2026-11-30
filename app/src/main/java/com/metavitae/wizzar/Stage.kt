package com.metavitae.wizzar

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * Everything drawn over the camera picture. No camera picture is kept or sent: the hat and spells are drawn live
 * on this phone only ("own face", founder Nov 30).
 */
class Stage(c: Context) : View(c) {
    companion object {
        val INK = Color.rgb(27, 20, 64)
        val GOLD = Color.rgb(255, 201, 74)
        val PINK = Color.rgb(255, 95, 162)
        val MINT = Color.rgb(92, 242, 194)
        const val FLY_MS = 480L
        const val BURST_MS = 1700L
    }

    private val dp = resources.displayMetrics.density
    private fun p(color: Int, size: Float = 16f, bold: Boolean = false) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color; textSize = size * dp
        typeface = Typeface.create(Typeface.DEFAULT, if (bold) Typeface.BOLD else Typeface.NORMAL)
    }
    private val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(215, 27, 20, 64) }
    private val white = p(Color.WHITE, 15f)
    private val dim = p(Color.argb(190, 255, 255, 255), 12f)
    private val gold = p(GOLD, 17f, true)
    private val title = p(GOLD, 20f, true).apply { letterSpacing = 0.18f }
    private val big = p(Color.WHITE, 56f).apply { textAlign = Paint.Align.CENTER }
    private val center = p(Color.WHITE, 17f, true).apply { textAlign = Paint.Align.CENTER }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 6 * dp; strokeCap = Paint.Cap.ROUND; color = MINT }
    private val ringBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 6 * dp; color = Color.argb(70, 255, 255, 255) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val emoji = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    // ---- what the activity tells us ----
    @Volatile var back = false
    @Volatile var sign: Sign? = null
    @Volatile var hold = 0f
    @Volatile var spell: Spell? = null
    @Volatile var done = 0
    @Volatile var stats = ""
    @Volatile var note = ""            // a short line under the spell track (fizzles, hints)
    @Volatile var noteAt = 0L
    @Volatile var big1 = ""            // test screens: big centre text (countdown, the sign to make, results)
    @Volatile var big2 = ""
    /** Faces seen by the back camera, 0..1 of this view. */
    @Volatile var faces: List<RectF> = emptyList()
    @Volatile var lockedFace = 0L      // when a sign was just taken (a quick pop on the ring)

    // ---- the spell in flight ----
    private var castSpell: Spell? = null
    private var castAt = 0L
    private var target = floatArrayOf(0.5f, 0.45f)
    var onCastEnd: (() -> Unit)? = null

    fun cast(sp: Spell, at: FloatArray) {
        castSpell = sp; castAt = SystemClock.uptimeMillis(); target = at
        postInvalidateOnAnimation()
    }
    val casting get() = castSpell != null

    fun say(text: String) { note = text; noteAt = SystemClock.uptimeMillis(); postInvalidate() }

    private fun easeOut(t: Float) = 1f - (1f - t).pow(3)

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val m = 16 * dp
        val now = SystemClock.uptimeMillis()

        // top bar: name + the measuring line (test build)
        cv.drawText("WIZZAR", m, m + 34 * dp, title)
        cv.drawText(stats, m, m + 54 * dp, dim)

        if (back) drawBack(cv, w, h, now) else drawFront(cv, w, h, m, now)

        if (big1.isNotEmpty()) {
            val r = RectF(m, h * 0.30f, w - m, h * 0.30f + 150 * dp)
            cv.drawRoundRect(r, 22 * dp, 22 * dp, panel)
            cv.drawText(big1, w / 2, r.top + 72 * dp, big)
            cv.drawText(big2, w / 2, r.top + 116 * dp, center)
        }

        if (castSpell != null) drawCast(cv, w, h, now)
    }

    private fun drawFront(cv: Canvas, w: Float, h: Float, m: Float, now: Long) {
        // the sign being read, with its hold ring
        val cx = w / 2; val cy = h * 0.22f; val r = 44 * dp
        val s = sign
        val pop = (now - lockedFace).let { if (it < 160) 1f + 0.08f * (1f - it / 160f) else 1f }
        cv.drawCircle(cx, cy, r * pop, panel)
        cv.drawCircle(cx, cy, r * pop, ringBg)
        if (hold > 0f) cv.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), -90f, 360f * hold, false, ring)
        emoji.textSize = 44 * dp
        cv.drawText(s?.glyph ?: "·", cx, cy + 15 * dp, emoji)
        cv.drawText(s?.wizardName ?: "show a sign", cx, cy + r + 26 * dp, center)
        if (lockedFace > 0 && now - lockedFace < 160) postInvalidateOnAnimation()

        // bottom: the spell being signed, or the spellbook
        val bottom = h - 112 * dp
        val sp = spell
        if (sp != null) {
            val box = RectF(m, bottom - 120 * dp, w - m, bottom)
            cv.drawRoundRect(box, 22 * dp, 22 * dp, panel)
            cv.drawText(sp.title.uppercase(), m + 18 * dp, box.top + 32 * dp, gold)
            val n = sp.signs.size; val gap = 10 * dp
            val cw = (box.width() - 36 * dp - gap * (n - 1)) / n
            sp.signs.forEachIndexed { i, sg ->
                val x = box.left + 18 * dp + i * (cw + gap)
                val chip = RectF(x, box.top + 46 * dp, x + cw, box.bottom - 16 * dp)
                fill.color = if (i < done) MINT else Color.argb(50, 255, 255, 255)
                cv.drawRoundRect(chip, 14 * dp, 14 * dp, fill)
                emoji.textSize = 26 * dp
                cv.drawText(sg.glyph, chip.centerX(), chip.centerY() + 9 * dp, emoji)
            }
        } else {
            val rows = Spell.values()
            val box = RectF(m, bottom - (42 + rows.size * 40) * dp, w - m, bottom)
            cv.drawRoundRect(box, 22 * dp, 22 * dp, panel)
            cv.drawText("SPELLBOOK", m + 18 * dp, box.top + 30 * dp, gold)
            rows.forEachIndexed { i, sp2 ->
                val y = box.top + (64 + i * 40) * dp
                cv.drawText(sp2.title, m + 18 * dp, y, white)
                emoji.textSize = 20 * dp
                sp2.signs.forEachIndexed { j, sg -> cv.drawText(sg.glyph, w - m - 18 * dp - (sp2.signs.size - 1 - j) * 30 * dp - 12 * dp, y, emoji) }
            }
        }
        if (note.isNotEmpty() && now - noteAt < 2000) cv.drawText(note, w / 2, bottom + 26 * dp, center)
    }

    private fun drawBack(cv: Canvas, w: Float, h: Float, now: Long) {
        // a silly wizard hat on every face the back camera finds (drawn here only)
        for (f in faces) {
            val l = f.left * w; val r = f.right * w; val t = f.top * h
            val fw = r - l
            val hat = Path().apply {
                moveTo(l - fw * 0.1f, t + fw * 0.05f)
                lineTo(r + fw * 0.1f, t + fw * 0.05f)
                lineTo((l + r) / 2 + fw * 0.25f, t - fw * 1.1f)
                close()
            }
            fill.color = Color.rgb(84, 52, 200); cv.drawPath(hat, fill)
            fill.color = GOLD
            cv.drawRoundRect(RectF(l - fw * 0.15f, t - fw * 0.05f, r + fw * 0.15f, t + fw * 0.12f), fw * 0.06f, fw * 0.06f, fill)
            emoji.textSize = fw * 0.3f
            cv.drawText("★", (l + r) / 2 + fw * 0.05f, t - fw * 0.35f, emoji.apply { color = GOLD })
            emoji.color = Color.BLACK
        }
        if (castSpell == null && big1.isEmpty()) cv.drawText(if (faces.isEmpty()) "aim at your rival" else "", w / 2, h - 150 * dp, center)
    }

    private fun drawCast(cv: Canvas, w: Float, h: Float, now: Long) {
        val sp = castSpell ?: return
        val t = now - castAt
        val tx = target[0] * w; val ty = target[1] * h
        if (t < FLY_MS) {
            // the orb leaves the bottom of the phone and slows into the target (strong ease-out)
            val k = easeOut(t / FLY_MS.toFloat())
            val sx = w / 2; val sy = h + 40 * dp
            val x = sx + (tx - sx) * k; val y = sy + (ty - sy) * k
            val rad = (18 + 10 * sp.power) * dp * (1.2f - 0.4f * k)
            fill.shader = RadialGradient(x, y, rad, intArrayOf(Color.WHITE, PINK, Color.TRANSPARENT), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
            cv.drawCircle(x, y, rad, fill); fill.shader = null
        } else if (t < FLY_MS + BURST_MS) {
            val b = (t - FLY_MS) / BURST_MS.toFloat()
            val pop = easeOut((b * 4f).coerceAtMost(1f))
            val fade = if (b > 0.75f) 1f - (b - 0.75f) / 0.25f else 1f
            // sparks
            fill.color = GOLD; fill.alpha = (255 * fade).toInt()
            for (i in 0 until 10 + 6 * sp.power) {
                val a = i * 2.4f
                val d = (40 + 140 * pop) * dp * (0.6f + (i % 3) * 0.2f)
                cv.drawCircle(tx + cos(a) * d, ty + sin(a) * d, (5 - 3 * b) * dp, fill)
            }
            fill.alpha = 255
            // what the spell does
            emoji.alpha = (255 * fade).toInt()
            when (sp) {
                Spell.CLUCK -> { emoji.textSize = 150 * dp * (0.9f + 0.1f * pop); cv.drawText("🐔", tx, ty + 50 * dp, emoji) }
                Spell.BUBBLE -> {
                    val r = 120 * dp * (0.9f + 0.1f * pop) * (1f + 0.04f * sin(b * 25f))
                    fill.shader = RadialGradient(tx - r / 3, ty - r / 3, r * 1.4f, intArrayOf(Color.argb(40, 255, 255, 255), Color.argb(90, 92, 242, 194), Color.argb(200, 255, 95, 162)),
                        floatArrayOf(0f, 0.7f, 1f), Shader.TileMode.CLAMP)
                    fill.alpha = (255 * fade).toInt(); cv.drawCircle(tx, ty, r, fill); fill.shader = null; fill.alpha = 255
                }
                Spell.BANANA -> {
                    emoji.textSize = 54 * dp
                    for (i in 0 until 14) {
                        val col = (i % 5 - 2) * 46 * dp; val start = (i / 5) * 0.12f
                        val fall = ((b - start) * 2.2f).coerceIn(0f, 1f)
                        cv.drawText("🍌", tx + col, ty - 220 * dp + fall * (220 * dp + (i / 5) * 40 * dp), emoji)
                    }
                }
            }
            emoji.alpha = 255
            cv.drawText(sp.title.uppercase() + "!", tx, ty - 150 * dp, center)
        } else {
            castSpell = null
            onCastEnd?.invoke()
            return
        }
        postInvalidateOnAnimation()
    }
}
