package com.chordfinder.app

import android.app.Dialog
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * A frame whose content can be zoomed with two fingers (pinch), moved with one finger when
 * zoomed, and reset with a double tap. A single tap calls [onTap].
 */
class ZoomLayout(context: Context) : FrameLayout(context) {
    var onTap: (() -> Unit)? = null
    private var scale = 1f
    private var tx = 0f
    private var ty = 0f
    private val maxScale = 4f

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val old = scale
            scale = (scale * d.scaleFactor).coerceIn(1f, maxScale)
            // Keep the point between the fingers in place
            val f = scale / old
            tx = d.focusX - (d.focusX - tx) * f
            ty = d.focusY - (d.focusY - ty) * f
            apply()
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap?.invoke(); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (scale > 1.05f) { scale = 1f; tx = 0f; ty = 0f } else {
                scale = 2.5f; tx = e.x - e.x * scale; ty = e.y - e.y * scale
            }
            apply(); return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scale <= 1f) return false
            tx -= dx; ty -= dy; apply(); return true
        }
    })

    override fun onInterceptTouchEvent(ev: MotionEvent) = true

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        scaler.onTouchEvent(ev)
        if (!scaler.isInProgress) gestures.onTouchEvent(ev)
        return true
    }

    private fun apply() {
        val c = getChildAt(0) ?: return
        // Do not let the content leave the frame
        tx = tx.coerceIn(width - width * scale, 0f)
        ty = ty.coerceIn(height - height * scale, 0f)
        c.pivotX = 0f; c.pivotY = 0f
        c.scaleX = scale; c.scaleY = scale
        c.translationX = tx; c.translationY = ty
    }

    fun reset() { scale = 1f; tx = 0f; ty = 0f; apply() }
}

/** Full-screen view of guitar fingerings: pinch to zoom, swipe between fingerings with the buttons. */
object GuitarZoom {
    fun show(ctx: Context, chord: Chord, voicings: List<GuitarVoicing>, first: Int, sp: Spelling, play: (GuitarVoicing) -> Unit) {
        if (voicings.isEmpty()) return
        val d = ctx.resources.displayMetrics.density
        fun dp(x: Int) = (x * d).toInt()
        val dialog = Dialog(ctx, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.BG)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        var index = first.coerceIn(0, voicings.size - 1)
        val title = TextView(ctx).apply {
            setTextColor(Palette.AMBER); setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            textDirection = View.TEXT_DIRECTION_LTR; gravity = Gravity.CENTER
        }
        root.addView(title)
        root.addView(TextView(ctx).apply {
            text = "שתי אצבעות להגדלה · אצבע אחת להזזה · הקשה כפולה לאיפוס · הקשה לשמיעה"
            setTextColor(Palette.MUTED); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        val zoom = ZoomLayout(ctx).apply { clipChildren = true }
        val g = GuitarView(ctx).apply { spelling = sp; rootPc = chord.root }
        zoom.addView(g, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(zoom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val buttons = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; layoutDirection = View.LAYOUT_DIRECTION_LTR }
        val pick = ArrayList<Button>()
        fun pill(on: Boolean) = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(if (on) Palette.AMBER else Palette.SURFACE_2) }
        fun showIndex(i: Int) {
            index = i
            g.voicing = voicings[i]
            title.text = chord.name(sp) + if (voicings.size > 1) "  ·  ${i + 1}/${voicings.size}" else ""
            zoom.reset()
            pick.forEachIndexed { k, b -> b.background = pill(k == i); b.setTextColor(if (k == i) Palette.BG else Palette.TEXT) }
        }
        if (voicings.size > 1) for (i in voicings.indices) {
            val b = Button(ctx).apply { text = "${i + 1}"; isAllCaps = false; setOnClickListener { showIndex(i); play(voicings[i]) } }
            pick.add(b)
            buttons.addView(b, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        root.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        val bottom = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val playB = Button(ctx).apply { text = "▶  שמע"; isAllCaps = false; background = pill(true); setTextColor(Palette.BG); setOnClickListener { play(voicings[index]) } }
        val close = Button(ctx).apply { text = "סגור"; isAllCaps = false; background = pill(false); setTextColor(Palette.TEXT); setOnClickListener { dialog.dismiss() } }
        bottom.addView(playB, LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginEnd = dp(8) })
        bottom.addView(close, LinearLayout.LayoutParams(0, dp(50), 1f))
        root.addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        zoom.onTap = { play(voicings[index]) }
        showIndex(index)
        dialog.setContentView(root)
        dialog.show()
    }
}
