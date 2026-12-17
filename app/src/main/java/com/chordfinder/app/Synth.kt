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

    /** Accompaniment patterns for loops. */
    enum class Style(val hebrew: String) {
        STRUM("פריטה רגילה"),
        FINGER("ארפג'ו (פריטה באצבעות)"),
        BALLAD("בלדה (פריטה אחת לתיבה)"),
        REGGAE("אוף-ביט (רגאיי)"),
        MAQSUM("מקסום (מזרחי)")
    }

    /** Drum patterns for loops. */
    enum class Drums(val hebrew: String) {
        NONE("בלי תופים"),
        ROCK("רוק / פופ"),
        BALLAD("בלדה"),
        MAQSUM("מקסום (דום-תק)"),
        DANCE("דאנס (בס בכל פעמה)")
    }

    // What sounds on each eighth of a bar, per style
    private const val FULL = 0      // full strum down / full chord
    private const val UP = 1        // up-strum on the high strings / lighter chord
    private const val SHORT = 2     // short, muted chop on the high strings
    private const val ARP = 3       // one note of a broken chord (index in [arg])
    private const val BASS = 4      // bass note (arg 0 = root, 1 = fifth)

    private class Hit(val eighth: Int, val kind: Int, val vel: Double, val arg: Int = 0)

    private fun pattern(style: Style): List<Hit> = when (style) {
        Style.STRUM -> listOf(Hit(0, BASS, 1.0), Hit(0, FULL, 0.42), Hit(2, FULL, 0.34), Hit(3, UP, 0.22), Hit(5, UP, 0.22),
            Hit(6, FULL, 0.34), Hit(7, UP, 0.22))
        Style.FINGER -> listOf(Hit(0, BASS, 1.0), Hit(1, ARP, 0.30, 0), Hit(2, ARP, 0.30, 1), Hit(3, ARP, 0.32, 2),
            Hit(4, BASS, 0.85, 1), Hit(5, ARP, 0.30, 1), Hit(6, ARP, 0.32, 2), Hit(7, ARP, 0.28, 0))
        Style.BALLAD -> listOf(Hit(0, BASS, 1.0), Hit(0, FULL, 0.40), Hit(4, BASS, 0.7, 1), Hit(4, UP, 0.20))
        Style.REGGAE -> listOf(Hit(0, BASS, 1.0), Hit(2, SHORT, 0.42), Hit(3, SHORT, 0.22), Hit(4, BASS, 0.6), Hit(6, SHORT, 0.42), Hit(7, SHORT, 0.22))
        Style.MAQSUM -> listOf(Hit(0, BASS, 1.0), Hit(0, FULL, 0.44), Hit(1, UP, 0.26), Hit(3, FULL, 0.32),
            Hit(4, BASS, 0.8), Hit(4, FULL, 0.40), Hit(6, FULL, 0.32), Hit(7, UP, 0.18))
    }

    /**
     * A progression as a seamless loop at [bpm]. Each chord lasts [beats] beats (default: one bar
     * of 4), played in the accompaniment [style], with optional [drums]. A chord that starts in the
     * middle of a bar always starts with a full strum (or its bass note when picking). The ringing
     * tail is folded back onto the start so the loop has no gap.
     */
    fun progressionLoop(chords: List<Chord>, bpm: Double, piano: Boolean, beats: List<Int>? = null,
                        style: Style = Style.STRUM, drums: Drums = Drums.NONE): FloatArray {
        val beat = 60.0 / bpm.coerceIn(40.0, 220.0)
        val lens = chords.indices.map { beats?.getOrNull(it)?.coerceIn(1, 16) ?: 4 }
        val totalBeats = lens.sum().coerceAtLeast(1)
        val len = (totalBeats * beat * SR).toInt()
        val tail = (2.0 * SR).toInt()
        val out = FloatArray(len + tail)
        val eighth = beat / 2
        // Events start a few ms in, so the loop point falls in ringing sound, not on an attack
        val lead = (0.012 * SR).toInt()
        fun at(eighths: Int) = lead + (eighths * eighth * SR).toInt()
        val pat = pattern(style)
        var pos = 0
        chords.forEachIndexed { ci, ch ->
            val nb = lens[ci]
            val e0 = pos * 2
            val e1 = (pos + nb) * 2
            // The hits inside this chord; a chord that starts off the bar gets a hit at its start
            val hits = ArrayList<Pair<Int, Hit>>()
            for (e in e0 until e1) for (h in pat) if (h.eighth == e % 8) {
                // A chord's first bass note is always its root
                hits.add(e to if (e == e0 && h.kind == BASS && h.arg != 0) Hit(h.eighth, BASS, h.vel) else h)
            }
            if (hits.none { it.first == e0 && it.second.kind == BASS }) hits.add(e0 to Hit(e0 % 8, BASS, 0.9))
            if (style != Style.FINGER && style != Style.REGGAE && hits.none { it.first == e0 && it.second.kind == FULL })
                hits.add(e0 to Hit(e0 % 8, FULL, 0.40))
            if (style == Style.REGGAE && hits.none { it.first == e0 && it.second.kind == SHORT }) hits.add(e0 to Hit(e0 % 8, SHORT, 0.30))
            hits.sortBy { it.first }
            val bassMidi = 40 + ((ch.root - 4 + 12) % 12)  // root on the low E-string range
            val rootLow = (bassMidi - 12 + if (bassMidi - 12 < 28) 12 else 0).toDouble()
            val fifthLow = rootLow + 7 - if (rootLow + 7 > 47) 12 else 0
            // How long a hit may ring: to the next hit of the same kind, at most to the chord's end
            fun ringOf(i: Int, kind: Int, minE: Double): Double {
                val e = hits[i].first
                val next = hits.drop(i + 1).firstOrNull { it.second.kind == kind || (kind != BASS && it.second.kind == FULL) }?.first ?: e1
                return maxOf(minE, (minOf(next, e1) - e) * 1.05) * eighth
            }
            if (piano) {
                val base = 48 + ch.root
                val tones = ch.quality.intervals.map { base + it }
                val arp = listOf(base + 12, base + ch.quality.intervals.getOrElse(2) { 7 }, base + ch.quality.intervals[1] + 12, base + ch.quality.intervals.getOrElse(2) { 7 } + 12)
                hits.forEachIndexed { i, (e, h) ->
                    val t = at(e)
                    when (h.kind) {
                        BASS -> piano(out, t, if (h.arg == 1) fifthLow else rootLow, ringOf(i, BASS, 2.0) + 0.2, 0.27 * h.vel)
                        FULL -> for (n in tones) piano(out, t, n.toDouble(), ringOf(i, FULL, 2.0), h.vel * 0.52)
                        UP -> for (n in tones.drop(1)) piano(out, t, (n + 12).toDouble(), eighth * 1.5, h.vel * 0.40)
                        SHORT -> for (n in tones) piano(out, t, n.toDouble(), 0.22, h.vel * 0.6)
                        ARP -> piano(out, t, arp[h.arg % arp.size].toDouble(), eighth * 3.0, h.vel * 0.75)
                    }
                }
            } else {
                val v = GuitarChords.voicings(ch, 1).firstOrNull()
                if (v != null) {
                    val strings = (0 until 6).filter { v.frets[it] >= 0 }
                    val high = strings.filter { it >= 2 }
                    val upper = strings.drop(1).takeLast(3)
                    fun note(s: Int) = (OPEN_MIDI[s] + v.frets[s]).toDouble()
                    fun strum(t: Int, order: List<Int>, ring: Double, amp: Double, seed: Long) {
                        var off = 0
                        for ((j, s) in order.withIndex()) {
                            acoustic(out, t + off, note(s), ring, amp, seed = seed + j)
                            off += (0.012 * SR).toInt()
                        }
                    }
                    hits.forEachIndexed { i, (e, h) ->
                        val t = at(e)
                        val seed = (ci * 1000 + e * 10).toLong()
                        when (h.kind) {
                            BASS -> acoustic(out, t, if (h.arg == 1) fifthLow else rootLow, ringOf(i, BASS, 2.0), 0.35 * h.vel, seed = 999L + seed)
                            FULL -> strum(t, strings, ringOf(i, FULL, 2.2), h.vel, seed)
                            UP -> strum(t, high.reversed(), eighth * 2.2, h.vel, seed)
                            SHORT -> strum(t, high.takeLast(4), 0.2, h.vel, seed)
                            ARP -> { val s = upper.getOrElse(h.arg % maxOf(1, upper.size)) { strings.last() }; acoustic(out, t, note(s), eighth * 4, h.vel, seed = seed) }
                        }
                    }
                }
            }
            pos += nb
        }
        val shaped = if (piano) out else body(out)
        val loop = FloatArray(len)
        for (i in 0 until len) loop[i] = shaped[i]
        for (i in 0 until tail) if (i < len) loop[i] += shaped[len + i]
        normalize(loop)
        if (drums != Drums.NONE) {
            val bars = (totalBeats + 3) / 4
            val d = FloatArray(len + tail)
            val bar = drumBar(bpm, drums)
            for (k in 0 until bars) {
                val st = lead + (k * 4 * beat * SR).toInt()
                for (i in bar.indices) if (st + i < d.size) d[st + i] += bar[i]
            }
            for (i in 0 until tail) if (i < len) d[i] += d[len + i]
            var peak = 0f
            for (i in 0 until len) peak = maxOf(peak, kotlin.math.abs(d[i]))
            if (peak > 0) for (i in 0 until len) loop[i] = loop[i] * 0.8f + d[i] / peak * 0.55f
        }
        return normalize(loop)
    }

    // ---------- Drums ----------

    private fun kick(out: FloatArray, at: Int, amp: Double) {
        var ph = 0.0
        for (i in 0 until (0.35 * SR).toInt()) {
            if (at + i >= out.size) break
            val t = i.toDouble() / SR
            val f = 48 + 90 * exp(-t * 28)
            ph += 2 * PI * f / SR
            out[at + i] += (amp * sin(ph) * exp(-t * 9)).toFloat()
        }
    }

    private fun snare(out: FloatArray, at: Int, amp: Double, seed: Long) {
        val rnd = java.util.Random(seed)
        var prev = 0.0
        for (i in 0 until (0.22 * SR).toInt()) {
            if (at + i >= out.size) break
            val t = i.toDouble() / SR
            val w = rnd.nextGaussian()
            val hp = w - prev; prev = w
            val tone = sin(2 * PI * 185 * t) * exp(-t * 30)
            out[at + i] += (amp * (0.45 * hp * exp(-t * 18) + 0.5 * tone)).toFloat()
        }
    }

    private fun hat(out: FloatArray, at: Int, amp: Double, seed: Long, open: Boolean = false) {
        val rnd = java.util.Random(seed)
        var p1 = 0.0; var p2 = 0.0
        val dec = if (open) 14.0 else 60.0
        for (i in 0 until ((if (open) 0.25 else 0.06) * SR).toInt()) {
            if (at + i >= out.size) break
            val w = rnd.nextGaussian()
            val hp = w - 2 * p1 + p2; p2 = p1; p1 = w
            out[at + i] += (amp * 0.25 * hp * exp(-i.toDouble() / SR * dec)).toFloat()
        }
    }

    /** Darbuka-like strokes: doum (deep) and tek (sharp rim). */
    private fun doum(out: FloatArray, at: Int, amp: Double) {
        var ph = 0.0
        for (i in 0 until (0.4 * SR).toInt()) {
            if (at + i >= out.size) break
            val t = i.toDouble() / SR
            val f = 95 + 40 * exp(-t * 40)
            ph += 2 * PI * f / SR
            out[at + i] += (amp * (sin(ph) + 0.3 * sin(2.7 * ph)) * exp(-t * 7)).toFloat()
        }
    }

    private fun tek(out: FloatArray, at: Int, amp: Double, seed: Long) {
        val rnd = java.util.Random(seed)
        var prev = 0.0
        for (i in 0 until (0.08 * SR).toInt()) {
            if (at + i >= out.size) break
            val t = i.toDouble() / SR
            val w = rnd.nextGaussian(); val hp = w - prev; prev = w
            out[at + i] += (amp * (0.5 * hp + 0.6 * sin(2 * PI * 620 * t) * exp(-t * 50)) * exp(-t * 45)).toFloat()
        }
    }

    /** One bar (4 beats) of a drum pattern at [bpm]. */
    fun drumBar(bpm: Double, style: Drums): FloatArray {
        val beat = 60.0 / bpm.coerceIn(40.0, 220.0)
        val six = beat / 4
        val out = FloatArray((4 * beat * SR).toInt() + (0.4 * SR).toInt())
        fun at(sixteenth: Int) = (sixteenth * six * SR).toInt()
        when (style) {
            Drums.NONE -> {}
            Drums.ROCK -> {
                for (k in listOf(0, 8, 10)) kick(out, at(k), if (k == 10) 0.7 else 1.0)
                for (k in listOf(4, 12)) snare(out, at(k), 0.8, k.toLong())
                for (k in 0 until 16 step 2) hat(out, at(k), if (k % 4 == 0) 0.6 else 0.4, k.toLong())
            }
            Drums.BALLAD -> {
                for (k in listOf(0, 10)) kick(out, at(k), if (k == 0) 0.9 else 0.6)
                snare(out, at(12), 0.55, 12)
                for (k in 0 until 16 step 4) hat(out, at(k), 0.35, k.toLong())
            }
            Drums.MAQSUM -> {
                // D T . T D . T . (in eighths), with light ka strokes between
                for (k in listOf(0, 8)) doum(out, at(k), 1.0)
                for (k in listOf(2, 6, 12)) tek(out, at(k), 0.75, k.toLong())
                for (k in listOf(4, 10, 14)) tek(out, at(k), 0.3, 100L + k)
            }
            Drums.DANCE -> {
                for (k in 0 until 16 step 4) kick(out, at(k), 1.0)
                for (k in listOf(4, 12)) snare(out, at(k), 0.7, k.toLong())
                for (k in 2 until 16 step 4) hat(out, at(k), 0.55, k.toLong(), open = true)
            }
        }
        return out
    }

    /** Drum loop of one bar, for the metronome during recording. */
    fun drumLoop(bpm: Double, style: Drums): FloatArray {
        val bar = drumBar(bpm, if (style == Drums.NONE) Drums.ROCK else style)
        val len = (4 * 60.0 / bpm.coerceIn(40.0, 220.0) * SR).toInt()
        val loop = FloatArray(len)
        for (i in bar.indices) loop[i % len] += bar[i]
        return normalize(loop)
    }

    /**
     * One bar of metronome clicks at [bpm] (a higher click on beat 1), for looping. Short and
     * bright so it is easy to hear over a guitar in headphones.
     */
    fun clickBar(bpm: Double, beatsPerBar: Int = 4): FloatArray {
        // A short noise tick (no pitch, so it does not look like a chord note if the mic hears it)
        val beat = 60.0 / bpm.coerceIn(40.0, 220.0)
        val len = (beatsPerBar * beat * SR).toInt()
        val out = FloatArray(len)
        val rnd = java.util.Random(7)
        for (b in 0 until beatsPerBar) {
            val start = (b * beat * SR).toInt()
            val amp = if (b == 0) 0.95 else 0.55
            val decay = if (b == 0) 140.0 else 180.0
            val n = (0.03 * SR).toInt()
            var prev = 0.0
            for (i in 0 until n) {
                if (start + i >= len) break
                val w = rnd.nextGaussian()
                val hp = w - prev  // brighter tick
                prev = w
                out[start + i] += (amp * 0.5 * hp * kotlin.math.exp(-i.toDouble() / SR * decay)).toFloat()
            }
        }
        return out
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

