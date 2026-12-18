package com.chordfinder.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

enum class Theme(
    val hebrew: String, val light: Boolean,
    val bg: String, val surface: String, val surface2: String,
    val text: String, val muted: String, val amber: String, val teal: String
) {
    NIGHT("לילה (כחול כהה)", false, "#14213D", "#1D2D52", "#26396A", "#EDEFF5", "#9AA6C4", "#F2A541", "#4CC9B0"),
    CHARCOAL("פחם", false, "#121212", "#1E1E1E", "#2C2C2C", "#F2F2F2", "#A0A0A0", "#FFB74D", "#64D8CB"),
    FOREST("יער", false, "#10241C", "#173327", "#214636", "#EEF3EC", "#9DB5A6", "#E9C46A", "#7FD1AE"),
    PLUM("שזיף", false, "#241433", "#321C46", "#43275D", "#F4EEF8", "#B7A5C6", "#FF8A65", "#80CBC4"),
    LIGHT("בהיר", true, "#F6F3EC", "#FFFFFF", "#E7E2D6", "#1E2433", "#6B7080", "#C2660A", "#0E7C6B"),
    CONTRAST("ניגודיות גבוהה", false, "#000000", "#111111", "#333333", "#FFFFFF", "#CCCCCC", "#FFD400", "#00E5FF");
}

object Palette {
    var BG = 0; var SURFACE = 0; var SURFACE_2 = 0; var TEXT = 0; var MUTED = 0; var AMBER = 0; var TEAL = 0
    var light = false
    /** "My songs" has its own violet, so it is never mistaken for the analysis screens. */
    var SONG = 0; var SONG_BG = 0; var SONG_SURFACE = 0; var SONG_SURFACE_2 = 0; var ON_SONG = 0
    /** The songbook has its own green. */
    var BOOK = 0; var BOOK_BG = 0; var BOOK_SURFACE = 0; var BOOK_SURFACE_2 = 0; var ON_BOOK = 0
    val IVORY = Color.parseColor("#F6F3EA")
    val EBONY = Color.parseColor("#1A1A22")

    init { apply(Theme.NIGHT) }

    fun apply(t: Theme) {
        BG = Color.parseColor(t.bg)
        SURFACE = Color.parseColor(t.surface)
        SURFACE_2 = Color.parseColor(t.surface2)
        TEXT = Color.parseColor(t.text)
        MUTED = Color.parseColor(t.muted)
        AMBER = Color.parseColor(t.amber)
        TEAL = Color.parseColor(t.teal)
        light = t.light
        SONG = Color.parseColor(if (light) "#7C3AED" else "#B794F6")
        ON_SONG = if (light) Color.WHITE else Color.parseColor("#1B1035")
        SONG_BG = mix(BG, SONG, if (light) 0.07f else 0.10f)
        SONG_SURFACE = mix(SURFACE, SONG, if (light) 0.10f else 0.16f)
        SONG_SURFACE_2 = mix(SURFACE_2, SONG, if (light) 0.18f else 0.26f)
        BOOK = Color.parseColor(if (light) "#047857" else "#4ADE80")
        ON_BOOK = if (light) Color.WHITE else Color.parseColor("#06210F")
        BOOK_BG = mix(BG, BOOK, if (light) 0.06f else 0.08f)
        BOOK_SURFACE = mix(SURFACE, BOOK, if (light) 0.08f else 0.12f)
        BOOK_SURFACE_2 = mix(SURFACE_2, BOOK, if (light) 0.16f else 0.22f)
    }

    fun mix(a: Int, b: Int, t: Float): Int = Color.rgb(
        (Color.red(a) * (1 - t) + Color.red(b) * t).toInt(),
        (Color.green(a) * (1 - t) + Color.green(b) * t).toInt(),
        (Color.blue(a) * (1 - t) + Color.blue(b) * t).toInt())
}

private fun Context.dp(v: Float) = v * resources.displayMetrics.density

/** Two-octave keyboard (C to B). */
class PianoView(context: Context) : View(context) {
    /** Absolute semitones 0..23 to mark as chord tones. */
    var chordNotes: List<Int> = emptyList()
        set(v) { field = v; invalidate() }
    var rootPc: Int? = null
        set(v) { field = v; invalidate() }
    /** Pitch classes to tint softly (scale tones). */
    var scalePcs: Set<Int> = emptySet()
        set(v) { field = v; invalidate() }
    var spelling: Spelling = Spelling.NEUTRAL
        set(v) { field = v; invalidate() }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val whiteSteps = intArrayOf(0, 2, 4, 5, 7, 9, 11)
    private val blackAfterWhite = mapOf(0 to 1, 1 to 3, 3 to 6, 4 to 8, 5 to 10)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, (w * 0.34f).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val kw = w / 14f
        val r = context.dp(3f)
        text.textSize = kw * 0.38f

        for (i in 0 until 14) {
            val semi = (i / 7) * 12 + whiteSteps[i % 7]
            val rect = RectF(i * kw + 1, 0f, (i + 1) * kw - 1, h)
            paint.color = fillFor(semi, Palette.IVORY, true)
            canvas.drawRoundRect(rect, r, r, paint)
            label(canvas, semi, i * kw + kw / 2, h - kw * 0.35f, true)
        }
        val bw = kw * 0.62f
        val bh = h * 0.6f
        for (i in 0 until 14) {
            val step = blackAfterWhite[i % 7] ?: continue
            val semi = (i / 7) * 12 + step
            val cx = (i + 1) * kw
            val rect = RectF(cx - bw / 2, 0f, cx + bw / 2, bh)
            paint.color = fillFor(semi, Palette.EBONY, false)
            canvas.drawRoundRect(rect, r, r, paint)
            label(canvas, semi, cx, bh - bw * 0.35f, false)
        }
    }

    private fun fillFor(semi: Int, base: Int, white: Boolean): Int {
        val pc = semi % 12
        return when {
            semi in chordNotes && pc == rootPc -> Palette.AMBER
            semi in chordNotes -> Palette.TEAL
            pc in scalePcs -> if (white) Color.parseColor("#BFE9DF") else Color.parseColor("#2E7F70")
            else -> base
        }
    }

    private fun label(canvas: Canvas, semi: Int, x: Float, y: Float, white: Boolean) {
        val pc = semi % 12
        val marked = semi in chordNotes || (chordNotes.isEmpty() && pc in scalePcs)
        if (!marked) return
        val old = text.textSize
        if (!white) text.textSize = old * 0.8f
        text.color = if (semi in chordNotes || white) Palette.EBONY else Palette.TEXT
        canvas.drawText(spelling.name(pc), x, y, text)
        text.textSize = old
    }
}

/** Standard chord box: low E on the left, five frets. */
class GuitarView(context: Context) : View(context) {
    var voicing: GuitarVoicing? = null
        set(v) { field = v; invalidate() }
    var rootPc: Int? = null
        set(v) { field = v; invalidate() }
    var spelling: Spelling = Spelling.NEUTRAL
        set(v) { field = v; invalidate() }

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.MUTED; style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; color = Palette.TEXT }

    /** Called when two fingers touch the diagram (pinch): opens the zoom view. */
    var onPinch: (() -> Unit)? = null

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        if (e.actionMasked == android.view.MotionEvent.ACTION_POINTER_DOWN && onPinch != null) {
            parent?.requestDisallowInterceptTouchEvent(true)
            cancelLongPress()
            onPinch?.invoke()
            return true
        }
        return super.onTouchEvent(e)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        // In a tall frame (the zoom view) fit the height too
        val byW = (w * 1.28f).toInt()
        if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED && h > 0 && byW > h) setMeasuredDimension((h / 1.28f).toInt(), h)
        else setMeasuredDimension(w, byW)
    }

    override fun onDraw(canvas: Canvas) {
        val v = voicing ?: return
        val w = width.toFloat()
        // Room on the left for the fret-number tag
        val left = w * 0.25f
        val gridW = w * 0.62f
        val sx = gridW / 5f
        val fy = sx * 1.25f
        val gridH = fy * 5f
        val top = fy * 0.95f
        val fretted = v.frets.filter { it > 0 }
        val maxF = fretted.maxOrNull() ?: 0
        val start = if (maxF <= 5) 1 else fretted.min()

        line.strokeWidth = context.dp(1.5f)
        for (s in 0 until 6) canvas.drawLine(left + s * sx, top, left + s * sx, top + gridH, line)
        for (f in 0..5) canvas.drawLine(left, top + f * fy, left + gridW, top + f * fy, line)
        if (start == 1) {
            fill.color = Palette.TEXT
            canvas.drawRect(left - context.dp(1f), top - context.dp(5f), left + gridW + context.dp(1f), top, fill)
        } else {
            // Clear fret-number tag beside the first fret row: where the hand goes
            val tagR = RectF(context.dp(1f), top + fy * 0.08f, left - minOf(sx, fy) * 0.34f - context.dp(3f), top + fy * 0.92f)
            fill.color = Palette.AMBER
            canvas.drawRoundRect(tagR, context.dp(5f), context.dp(5f), fill)
            text.color = Palette.BG
            text.typeface = Typeface.DEFAULT_BOLD
            text.textSize = minOf(fy * 0.66f, tagR.width() * 0.62f).coerceAtLeast(context.dp(11f))
            val fm = text.fontMetrics
            canvas.drawText("$start", tagR.centerX(), tagR.centerY() - (fm.ascent + fm.descent) / 2, text)
            text.typeface = Typeface.DEFAULT
            text.color = Palette.TEXT
            // Thick line marks the first fret shown (not the nut)
            line.strokeWidth = context.dp(2.5f)
            line.color = Palette.AMBER
            canvas.drawLine(left, top, left + gridW, top, line)
            line.color = Palette.MUTED
            line.strokeWidth = context.dp(1.5f)
        }

        val dotR = minOf(sx, fy) * 0.34f
        if (v.barreFret >= start && v.barreFret > 0) {
            val y = top + (v.barreFret - start + 0.5f) * fy
            fill.color = Palette.TEAL
            canvas.drawRoundRect(
                RectF(left + v.barreFrom * sx - dotR, y - dotR * 0.8f, left + v.barreTo * sx + dotR, y + dotR * 0.8f),
                dotR, dotR, fill
            )
        }

        text.textSize = maxOf(fy * 0.4f, context.dp(8.5f))
        for (s in 0 until 6) {
            val x = left + s * sx
            val f = v.frets[s]
            val pc = if (f >= 0) (GuitarChords.OPEN[s] + f) % 12 else -1
            when {
                f < 0 -> { text.color = Palette.MUTED; canvas.drawText("✕", x, top - fy * 0.25f, text) }
                f == 0 -> {
                    line.color = if (pc == rootPc) Palette.AMBER else Palette.TEXT
                    canvas.drawCircle(x, top - fy * 0.42f, dotR * 0.55f, line)
                    line.color = Palette.MUTED
                }
                else -> {
                    val y = top + (f - start + 0.5f) * fy
                    fill.color = if (pc == rootPc) Palette.AMBER else Palette.TEAL
                    canvas.drawCircle(x, y, dotR, fill)
                }
            }
            if (pc >= 0) {
                text.color = if (pc == rootPc) Palette.AMBER else Palette.MUTED
                canvas.drawText(spelling.name(pc), x, top + gridH + fy * 0.62f, text)
            }
        }
        // Caption under the diagram
        if (start > 1) {
            text.color = Palette.AMBER
            text.typeface = Typeface.DEFAULT_BOLD
            text.textSize = maxOf(fy * 0.46f, context.dp(11f))
            canvas.drawText("שריג $start", left + gridW / 2, top + gridH + fy * 1.42f, text)
            text.typeface = Typeface.DEFAULT
        }
        text.color = Palette.TEXT
    }
}

/** Live bars for the 12 pitch classes plus an input level line. */
class ChromaView(context: Context) : View(context) {
    private var values = DoubleArray(12)
    private var level = 0f
    var spelling: Spelling = Spelling.NEUTRAL
    var scalePcs: Set<Int> = emptySet()

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; color = Palette.MUTED }

    fun update(chroma: DoubleArray, levelDb: Double) {
        values = chroma.copyOf()
        level = ((levelDb + 70) / 60).toFloat().coerceIn(0f, 1f)
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), context.dp(120f).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val labelH = context.dp(20f)
        val barArea = h - labelH - context.dp(8f)
        val bw = w / 12f
        val max = values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        text.textSize = context.dp(12f)
        for (i in 0 until 12) {
            val bh = (values[i] / max * barArea).toFloat()
            fill.color = if (i in scalePcs) Palette.TEAL else Palette.SURFACE_2
            val x = i * bw
            canvas.drawRoundRect(RectF(x + bw * 0.15f, barArea - bh, x + bw * 0.85f, barArea), 6f, 6f, fill)
            canvas.drawText(spelling.name(i), x + bw / 2, h - context.dp(4f), text)
        }
        fill.color = Palette.SURFACE_2
        canvas.drawRect(0f, barArea + context.dp(3f), w, barArea + context.dp(5f), fill)
        fill.color = Palette.AMBER
        canvas.drawRect(0f, barArea + context.dp(3f), w * level, barArea + context.dp(5f), fill)
    }
}

/**
 * Scrolls the page (the nearest scrolling parent) just enough that [v] is on screen, so a chord
 * highlighted during playback never moves out of sight. Does nothing while the user is scrolling.
 */
fun keepOnScreen(v: View) {
    var p = v.parent
    var top = v.top
    var child: View = v
    while (p != null && p !is android.widget.ScrollView) {
        val pv = p as? View ?: return
        top += pv.top
        child = pv
        p = pv.parent
    }
    val sc = p as? android.widget.ScrollView ?: return
    if (sc.isPressed) return
    val margin = (v.height * 0.6).toInt()
    val viewTop = sc.scrollY
    val viewBottom = sc.scrollY + sc.height
    when {
        top - margin < viewTop -> sc.smoothScrollTo(0, (top - margin).coerceAtLeast(0))
        top + v.height + margin > viewBottom -> sc.smoothScrollTo(0, top + v.height + margin - sc.height)
    }
}
