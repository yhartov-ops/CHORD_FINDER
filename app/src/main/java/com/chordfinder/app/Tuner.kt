package com.chordfinder.app

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/** Instruments and their open strings (MIDI note numbers, low to high). */
enum class Instrument(val hebrew: String, val strings: IntArray, val minHz: Double, val maxHz: Double) {
    GUITAR("גיטרה", intArrayOf(40, 45, 50, 55, 59, 64), 60.0, 1000.0),
    BASS4("בס 4 מיתרים", intArrayOf(28, 33, 38, 43), 28.0, 400.0),
    BASS5("בס 5 מיתרים", intArrayOf(23, 28, 33, 38, 43), 28.0, 400.0)
}

data class PitchReading(val hz: Double, val midi: Int, val cents: Double, val clarity: Double)

/**
 * YIN pitch detector (de Cheveigné & Kawahara), accurate to a fraction of a cent on clean tones.
 */
class PitchDetector(private val sampleRate: Int, private val size: Int) {
    private val diff = DoubleArray(size / 2)
    var a4 = 440.0

    fun detect(x: FloatArray, minHz: Double, maxHz: Double): PitchReading? {
        val w = size / 2
        val maxTau = minOf(w - 1, (sampleRate / minHz).toInt() + 2)
        val minTau = maxOf(2, (sampleRate / maxHz).toInt())
        var energy = 0.0
        for (i in 0 until size) energy += x[i] * x[i]
        if (energy / size < 1e-7) return null

        // Difference function
        for (tau in 1..maxTau) {
            var s = 0.0
            for (i in 0 until w) {
                val d = x[i] - x[i + tau]
                s += d * d
            }
            diff[tau] = s
        }
        // Cumulative mean normalised difference
        diff[0] = 1.0
        var running = 0.0
        for (tau in 1..maxTau) {
            running += diff[tau]
            diff[tau] = if (running > 0) diff[tau] * tau / running else 1.0
        }
        // First dip under the threshold, then its local minimum
        var tau = -1
        var t = minTau
        while (t < maxTau) {
            if (diff[t] < THRESHOLD) {
                while (t + 1 < maxTau && diff[t + 1] < diff[t]) t++
                tau = t
                break
            }
            t++
        }
        if (tau < 0) return null
        val clarity = 1 - diff[tau]
        // Parabolic interpolation for sub-sample accuracy
        val better = if (tau in 1 until maxTau) {
            val a = diff[tau - 1]
            val b = diff[tau]
            val c = diff[tau + 1]
            val den = a - 2 * b + c
            if (den != 0.0) tau + 0.5 * (a - c) / den else tau.toDouble()
        } else tau.toDouble()
        val hz = sampleRate / better
        if (hz < minHz || hz > maxHz) return null
        val m = 69 + 12 * ln(hz / a4) / ln(2.0)
        val nearest = m.roundToInt()
        return PitchReading(hz, nearest, (m - nearest) * 100, clarity)
    }

    companion object {
        const val THRESHOLD = 0.15
    }
}

/** Steadies the reading: median of recent values, reset when the note changes. */
class TunerState {
    private val recent = ArrayDeque<Double>()
    var reading: PitchReading? = null
        private set
    var lastHeard = 0L
        private set

    fun add(r: PitchReading?, now: Long, a4: Double) {
        if (r == null || r.clarity < 0.75) {
            if (now - lastHeard > 1500) reading = null
            return
        }
        val m = 69 + 12 * ln(r.hz / a4) / ln(2.0)
        if (recent.isNotEmpty() && abs(recent.last() - m) > 0.7) recent.clear()
        recent.addLast(m)
        while (recent.size > 5) recent.removeFirst()
        val med = recent.sorted()[recent.size / 2]
        val nearest = med.roundToInt()
        reading = PitchReading(a4 * Math.pow(2.0, (med - 69) / 12), nearest, (med - nearest) * 100, r.clarity)
        lastHeard = now
    }

    /** The string the player is most likely tuning: the nearest one in semitones. */
    fun nearestString(inst: Instrument): Int? {
        val r = reading ?: return null
        val m = r.midi + r.cents / 100
        return inst.strings.indices.minByOrNull { abs(inst.strings[it] - m) }
    }
}
