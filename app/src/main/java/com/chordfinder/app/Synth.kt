package com.chordfinder.app

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Sound generation: plain math, no Android, so it can be tested on its own. */
object SynthMath {
    const val SR = 44100

    fun freq(midi: Double) = 440.0 * 2.0.pow((midi - 69) / 12.0)

    /** Piano-like tone: decaying, slightly inharmonic partials plus a short hammer click. */
    fun piano(out: FloatArray, start: Int, midi: Double, seconds: Double, amp: Double) {
        val f = freq(midi)
        val n = (seconds * SR).toInt()
        val rnd = java.util.Random(midi.toLong() * 7919)
        val b = 0.0004
        for (h in 1..8) {
            val fh = f * h * sqrt(1 + b * h * h)
            if (fh > SR / 2.2) break
            val a = amp / h.toDouble().pow(1.3)
            val decay = 1.4 + 0.5 * h + f / 600.0
            val w = 2 * PI * fh / SR
            for (i in 0 until n) {
                val idx = start + i
                if (idx >= out.size) break
                val t = i.toDouble() / SR
                val att = if (i < 220) i / 220.0 else 1.0
                out[idx] += (a * att * exp(-decay * t) * sin(w * i)).toFloat()
            }
        }
        for (i in 0 until 400) {
            val idx = start + i
            if (idx >= out.size) break
            out[idx] += (amp * 0.15 * rnd.nextGaussian() * exp(-i / 60.0)).toFloat()
        }
    }

    /** Plucked string (Karplus-Strong) with an all-pass filter for exact tuning. */
    fun pluck(out: FloatArray, start: Int, midi: Double, seconds: Double, amp: Double) {
        val f = freq(midi)
        // The averaging filter reads one newer sample, so the loop is n - 0.5 + d long
        val period = SR / f + 0.5
        var n = floor(period).toInt()
        var d = period - n
        if (d < 0.1) { n -= 1; d += 1.0 }
        val c = (1 - d) / (1 + d)
        val rnd = java.util.Random(midi.toLong() * 104729)
        val buf = DoubleArray(n)
        var prev = 0.0
        for (i in 0 until n) {
            // Slightly smoothed noise: a softer, more natural attack
            val x = rnd.nextDouble() * 2 - 1
            prev = 0.6 * x + 0.4 * prev
            buf[i] = prev
        }
        val decay = 0.9965 - f / 200000.0
        var idx = 0
        var apX = 0.0
        var apY = 0.0
        val len = (seconds * SR).toInt()
        for (i in 0 until len) {
            val o = start + i
            if (o >= out.size) break
            val cur = buf[idx]
            val nxt = buf[(idx + 1) % n]
            val lp = decay * 0.5 * (cur + nxt)
            val ap = c * lp + apX - c * apY
            apX = lp
            apY = ap
            buf[idx] = ap
            idx = (idx + 1) % n
            val fade = if (len - i < 2000) (len - i) / 2000.0 else 1.0
            out[o] += (amp * cur * fade).toFloat()
        }
    }

    /** Scale up and back down, starting near middle C. Quarter-tone degrees are played as quarter tones. */
    fun scale(key: Key): FloatArray {
        val base = 60 + key.tonic - if (key.tonic >= 7) 12 else 0
        val notes = ArrayList<Double>()
        for (i in key.type.steps.indices) {
            notes.add(base + key.type.steps[i] - if (i in key.type.quarterFlat) 0.5 else 0.0)
        }
        notes.add(base + 12.0)
        val all = notes + notes.dropLast(1).reversed()
        val step = (0.36 * SR).toInt()
        val out = FloatArray(step * all.size + SR)
        all.forEachIndexed { i, m -> piano(out, i * step, m, 1.1, 0.30) }
        return normalize(out)
    }

    /** Strum from the bass string up, then let it ring (plain pluck; kept for tests). */
    fun strum(v: GuitarVoicing): FloatArray {
        val out = FloatArray((3.0 * SR).toInt())
        var t = 0
        for (s in 0 until 6) {
            val f = v.frets[s]
            if (f < 0) continue
            pluck(out, t, (OPEN_MIDI[s] + f).toDouble(), 2.9, 0.5)
            t += (0.035 * SR).toInt()
        }
        return normalize(out)
    }

    /**
     * Acoustic-guitar string: Karplus-Strong with a shaped pick excitation, the pluck position
     * (which shapes the overtones like a real string), frequency-dependent sustain and exact tuning.
     * The guitar body is added afterwards by [body].
     */
    fun acoustic(out: FloatArray, start: Int, midi: Double, seconds: Double, amp: Double, seed: Long = 1) {
        val f = freq(midi)
        val bright = BRIGHT  // loop filter weight: lower = brighter (steel), higher = warmer (nylon)
        // The loop filter delays by 'bright' samples; the all-pass makes up the fraction
        val period = SR / f - bright
        var n = floor(period).toInt()
        var d = period - n
        if (d < 0.1) { n -= 1; d += 1.0 }
        val c = (1 - d) / (1 + d)
        val rnd = java.util.Random(seed * 7919 + midi.toLong() * 104729)

        // Pick: a short noise burst, softened (a pick on a steel/nylon string is not a click)
        val exc = DoubleArray(n)
        var lp = 0.0
        val soft = SOFT
        for (i in 0 until n) {
            lp += soft * ((rnd.nextDouble() * 2 - 1) - lp)
            exc[i] = lp
        }
        // Pluck position about 1/7 along the string: comb filter on the excitation
        val pos = maxOf(1, (n / PLUCK_POS).toInt())
        val buf = DoubleArray(n)
        for (i in 0 until n) buf[i] = exc[i] - (if (i >= pos) exc[i - pos] else 0.0)
        var mean = 0.0
        for (v in buf) mean += v
        mean /= n
        var peak = 1e-9
        for (i in 0 until n) { buf[i] -= mean; if (kotlin.math.abs(buf[i]) > peak) peak = kotlin.math.abs(buf[i]) }
        for (i in 0 until n) buf[i] /= peak

        // Sustain: low strings ring longer (T60 in seconds)
        val t60 = 5.0 * (82.0 / f).pow(0.45)
        val g = 10.0.pow(-3.0 / (t60 * f))
        var idx = 0
        var prev = 0.0
        var apX = 0.0
        var apY = 0.0
        val len = (seconds * SR).toInt()
        for (i in 0 until len) {
            val o = start + i
            if (o >= out.size) break
            val cur = buf[idx]
            val filt = g * ((1 - bright) * cur + bright * prev)
            prev = cur
            val ap = c * filt + apX - c * apY
            apX = filt
            apY = ap
            buf[idx] = ap
            idx = (idx + 1) % n
            val fade = if (len - i < 3000) (len - i) / 3000.0 else 1.0
            out[o] += (amp * cur * fade).toFloat()
        }
    }

    /** Guitar body: a few wooden resonances added to the strings, plus a little air. */
    fun body(x: FloatArray): FloatArray {
        // Broad, gentle resonances: they colour the sound like wood without adding a pitch of their own
        val modes = arrayOf(doubleArrayOf(105.0, 2.5, 0.35), doubleArrayOf(230.0, 2.5, 0.25),
            doubleArrayOf(450.0, 2.0, 0.15), doubleArrayOf(2800.0, 1.5, 0.10))
        val out = FloatArray(x.size)
        for (i in x.indices) out[i] = x[i]
        for (m in modes) {
            // Two-pole resonator (bandpass), unity peak gain
            val w = 2 * PI * m[0] / SR
            val r = 1 - w / (2 * m[1])
            val a1 = -2 * r * kotlin.math.cos(w)
            val a2 = r * r
            val gain = (1 - r * r) / 2 * m[2]
            var y1 = 0.0
            var y2 = 0.0
            var x2 = 0.0
            var x1 = 0.0
            for (i in x.indices) {
                val xi = x[i].toDouble()
                val y = gain * (xi - x2) - a1 * y1 - a2 * y2
                x2 = x1; x1 = xi
                y2 = y1; y1 = y
                out[i] += y.toFloat()
            }
        }
        return out
    }

    /**
     * How the app plays a guitar chord: each string on its own, low to high, so you can hear
     * every note, then the whole chord strummed.
     */
    fun guitarChord(v: GuitarVoicing): FloatArray {
        val strings = (0 until 6).filter { v.frets[it] >= 0 }
        val gap = (0.24 * SR).toInt()
        val strumAt = gap * strings.size + (0.25 * SR).toInt()
        val out = FloatArray(strumAt + (3.2 * SR).toInt())
        strings.forEachIndexed { k, s ->
            acoustic(out, k * gap, (OPEN_MIDI[s] + v.frets[s]).toDouble(), 1.4, 0.45, seed = k.toLong())
        }
        var t = strumAt
        strings.forEachIndexed { k, s ->
            val vel = 0.42 + 0.06 * ((k * 37) % 5) / 4.0
            acoustic(out, t, (OPEN_MIDI[s] + v.frets[s]).toDouble(), 3.0, vel, seed = 100L + k)
            t += (0.022 * SR).toInt()
        }
        return normalize(body(out))
    }

    /** One open string for the tuner, with the same guitar sound. */
    fun guitarNote(midi: Int, seconds: Double = 3.0): FloatArray {
        val out = FloatArray((seconds * SR).toInt())
        acoustic(out, 0, midi.toDouble(), seconds, 0.6)
        return normalize(body(out))
    }

    /** Chord on piano: notes together, root position. */
    fun pianoChord(chord: Chord): FloatArray {
        val out = FloatArray((2.2 * SR).toInt())
        val base = 48 + chord.root
        piano(out, 0, (base - 12).toDouble(), 2.0, 0.25)
        for (iv in chord.quality.intervals) piano(out, 0, (base + iv).toDouble(), 2.0, 0.22)
        return normalize(out)
    }

    /**
     * A progression as a seamless loop, one bar (4 beats) per chord at [bpm].
     * Guitar: strum pattern D . D U . U D U with a bass note on beat 1. Piano: chord on 1 and 3.
     * The ringing tail of the last bar is folded back onto the start so the loop has no gap.
     */
    fun progressionLoop(chords: List<Chord>, bpm: Double, piano: Boolean): FloatArray {
        val beat = 60.0 / bpm.coerceIn(40.0, 220.0)
        val bar = (4 * beat * SR).toInt()
        val len = bar * chords.size
        val tail = (2.0 * SR).toInt()
        val out = FloatArray(len + tail)
        val eighth = beat / 2
        val pattern = intArrayOf(1, 0, 1, -1, 0, -1, 1, -1)  // 1 = down, -1 = up, 0 = rest
        // Events start a few ms in, so the loop point falls in ringing sound, not on an attack
        val lead = (0.012 * SR).toInt()
        chords.forEachIndexed { ci, ch ->
            val t0 = ci * bar + lead
            val bassMidi = 40 + ((ch.root - 4 + 12) % 12)  // root on the low E-string range
            if (piano) {
                val base = 48 + ch.root
                for (b in listOf(0, 2)) {
                    val at = t0 + (b * beat * SR).toInt()
                    val vel = if (b == 0) 0.22 else 0.15
                    piano(out, at, (bassMidi - 12 + if (bassMidi - 12 < 28) 12 else 0).toDouble(), beat * 2.2, vel + 0.05)
                    for (iv in ch.quality.intervals) piano(out, at, (base + iv).toDouble(), beat * 2.1, vel)
                }
            } else {
                val v = GuitarChords.voicings(ch, 1).firstOrNull() ?: return@forEachIndexed
                val strings = (0 until 6).filter { v.frets[it] >= 0 }
                acoustic(out, t0, (bassMidi - 12 + if (bassMidi - 12 < 28) 12 else 0).toDouble(), 4 * beat, 0.35, seed = 999L + ci)
                for ((k, dir) in pattern.withIndex()) {
                    if (dir == 0) continue
                    val at = t0 + (k * eighth * SR).toInt()
                    val ring = eighth * 2.2
                    val accent = when (k) { 0 -> 0.42; 2, 6 -> 0.34; else -> 0.22 }
                    val order = if (dir > 0) strings else strings.filter { it >= 2 }.reversed()
                    var off = 0
                    for ((j, s) in order.withIndex()) {
                        acoustic(out, at + off, (OPEN_MIDI[s] + v.frets[s]).toDouble(), ring, accent, seed = (ci * 100 + k * 10 + j).toLong())
                        off += (0.012 * SR).toInt()
                    }
                }
            }
        }
        val shaped = if (piano) out else body(out)
        val loop = FloatArray(len)
        for (i in 0 until len) loop[i] = shaped[i]
        for (i in 0 until tail) if (i < len) loop[i] += shaped[len + i]
        return normalize(loop)
    }

    val OPEN_MIDI = intArrayOf(40, 45, 50, 55, 59, 64)

    /** Guitar tone settings (tested for clarity: the chord notes stand out over the overtones). */
    @JvmField var BRIGHT = 0.5
    @JvmField var SOFT = 0.3
    @JvmField var PLUCK_POS = 5.0

    private fun normalize(x: FloatArray): FloatArray {
        var peak = 0f
        for (v in x) if (kotlin.math.abs(v) > peak) peak = kotlin.math.abs(v)
        if (peak > 0) { val g = 0.85f / peak; for (i in x.indices) x[i] *= g }
        return x
    }
}

