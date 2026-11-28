package com.chordfinder.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Needle gauge from -50 to +50 cents. */
class TunerGauge(context: Context) : View(context) {
    private var target = 0f
    private var shown = 0f
    private var active = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; color = Palette.MUTED }

    fun set(cents: Double?) {
        active = cents != null
        if (cents != null) target = cents.toFloat().coerceIn(-50f, 50f)
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, (w * 0.55f).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2
        val cy = h * 0.92f
        val r = minOf(w * 0.45f, h * 0.85f)
        val d = resources.displayMetrics.density

        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = 10 * d
        paint.color = Palette.SURFACE_2
        val oval = RectF(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(oval, 180f, 180f, false, paint)
        // In-tune zone (±5 cents)
        paint.color = Palette.TEAL
        canvas.drawArc(oval, 270f - 9f, 18f, false, paint)

        text.textSize = 12 * d
        paint.strokeWidth = 2 * d
        for (c in -50..50 step 10) {
            val a = Math.toRadians(270.0 + c * 1.8)
            val x1 = cx + (r - 16 * d) * cos(a).toFloat()
            val y1 = cy + (r - 16 * d) * sin(a).toFloat()
            val x2 = cx + (r - 26 * d) * cos(a).toFloat()
            val y2 = cy + (r - 26 * d) * sin(a).toFloat()
            paint.color = Palette.MUTED
            canvas.drawLine(x1, y1, x2, y2, paint)
            if (c % 50 == 0) {
                val tx = cx + (r - 40 * d) * cos(a).toFloat()
                val ty = cy + (r - 40 * d) * sin(a).toFloat() + 4 * d
                canvas.drawText(if (c > 0) "+$c" else "$c", tx, ty, text)
            }
        }

        // Ease the needle toward the target
        shown += (target - shown) * 0.35f
        if (abs(target - shown) > 0.05f) postInvalidateOnAnimation()
        val a = Math.toRadians(270.0 + shown * 1.8)
        val inTune = active && abs(shown) <= 5f
        paint.color = when {
            !active -> Palette.SURFACE_2
            inTune -> Palette.TEAL
            else -> Palette.AMBER
        }
        paint.strokeWidth = 5 * d
        canvas.drawLine(cx, cy, cx + (r - 8 * d) * cos(a).toFloat(), cy + (r - 8 * d) * sin(a).toFloat(), paint)
        paint.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy, 9 * d, paint)
    }
}

/** The tuner screen. Reading updates arrive through [show]. */
class TunerPage(
    private val context: Context,
    private val playString: (Int) -> Unit
) {
    @Volatile var instrument = Instrument.GUITAR
        private set
    val view: LinearLayout
    private val noteText: TextView
    private val centsText: TextView
    private val hzText: TextView
    private val gauge: TunerGauge
    private val stringsRow: LinearLayout
    private val instButtons = HashMap<Instrument, Button>()
    private var stringButtons = ArrayList<TextView>()

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density + 0.5f).toInt()
    private fun rounded(color: Int, r: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }

    init {
        view = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        val instRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for (inst in Instrument.values()) {
            val b = Button(context).apply {
                text = inst.hebrew
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                stateListAnimator = null
                setPadding(dp(4), 0, dp(4), 0)
                setOnClickListener { setInstrument(inst) }
            }
            instButtons[inst] = b
            instRow.addView(b, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        view.addView(instRow)

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(18))
            background = rounded(Palette.SURFACE, 18)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        noteText = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 88f)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            setTextColor(Palette.TEXT)
            textDirection = View.TEXT_DIRECTION_LTR
            text = "—"
        }
        panel.addView(noteText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        centsText = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(Palette.MUTED)
            text = "נגן מיתר אחד"
        }
        panel.addView(centsText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        gauge = TunerGauge(context).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR }
        panel.addView(gauge, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        hzText = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Palette.MUTED)
            textDirection = View.TEXT_DIRECTION_LTR
        }
        panel.addView(hzText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        view.addView(panel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })

        val strPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            background = rounded(Palette.SURFACE, 18)
        }
        strPanel.addView(TextView(context).apply {
            text = "מיתרים · הקש על מיתר כדי לשמוע את הצליל הנכון"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Palette.MUTED)
        })
        stringsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        strPanel.addView(stringsRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        view.addView(strPanel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })

        view.addView(TextView(context).apply {
            text = "המחוג במרכז והצבע ירוק: המיתר מכוון. משמאל: נמוך מדי, הדק. מימין: גבוה מדי, שחרר."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Palette.MUTED)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })

        setInstrument(Instrument.GUITAR)
    }

    private fun setInstrument(inst: Instrument) {
        instrument = inst
        for ((i, b) in instButtons) {
            val on = i == inst
            b.background = rounded(if (on) Palette.TEAL else Palette.SURFACE_2, 28)
            b.setTextColor(if (on) Palette.BG else Palette.TEXT)
        }
        stringsRow.removeAllViews()
        stringButtons = ArrayList()
        inst.strings.forEachIndexed { idx, midi ->
            val tv = TextView(context).apply {
                gravity = Gravity.CENTER
                text = Notes.name(midi % 12, false) + "\n" + (midi / 12 - 1)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(10), 0, dp(10))
                setOnClickListener { playString(midi) }
            }
            stringButtons.add(tv)
            stringsRow.addView(tv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        show(null, null)
    }

    fun show(r: PitchReading?, stringIdx: Int?) {
        stringButtons.forEachIndexed { i, tv ->
            val on = i == stringIdx
            tv.background = rounded(if (on) Palette.AMBER else Palette.SURFACE_2, 12)
            tv.setTextColor(if (on) Palette.BG else Palette.TEXT)
        }
        if (r == null) {
            noteText.text = "—"
            noteText.setTextColor(Palette.TEXT)
            centsText.text = "נגן מיתר אחד"
            hzText.text = ""
            gauge.set(null)
            return
        }
        val inTune = abs(r.cents) <= 5
        noteText.text = Notes.name(r.midi % 12, false) + (r.midi / 12 - 1)
        noteText.setTextColor(if (inTune) Palette.TEAL else Palette.TEXT)
        val c = r.cents.toInt()
        centsText.text = when {
            inTune -> "מכוון ✓"
            c < 0 -> "נמוך ב-${-c} סנט · הדק"
            else -> "גבוה ב-$c סנט · שחרר"
        }
        centsText.setTextColor(if (inTune) Palette.TEAL else Palette.AMBER)
        hzText.text = "%.1f Hz".format(r.hz)
        gauge.set(r.cents)
    }
}
