package com.chordfinder.app

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Tempo of a recording: beats per minute and where the beats fall (seconds). */
data class Tempo(val bpm: Double, val firstBeat: Double, val confidence: Double) {
    val beat: Double get() = 60.0 / bpm
}

/**
 * Builds an onset-strength envelope (how much new sound starts at each moment) from audio
 * fed in any block size: log-spectral flux over 1024-sample windows every 512 samples.
 */
class OnsetEnvelope(private val rate: Int) {
    private val n = 1024
    private val hop = 512
    private val win = DoubleArray(n) { 0.5 - 0.5 * cos(2 * PI * it / (n - 1)) }
    private val buf = FloatArray(n)
    private var filled = 0
    private var sinceHop = 0
    private val re = DoubleArray(n)
    private val im = DoubleArray(n)
    private val prev = DoubleArray(n / 2)
    private val lo = max(1, (30.0 * n / rate).toInt())
    private val hi = min(n / 2 - 1, (8000.0 * n / rate).toInt())
    val values = ArrayList<Double>()
    val fps: Double get() = rate.toDouble() / hop
    /** Time (s) of envelope value i: the centre of its window. */
    fun timeOf(i: Double) = (i * hop + n / 2.0) / rate

    private val pending = FloatArray(hop)

    fun feed(x: FloatArray, count: Int = x.size) {
        for (i in 0 until count) {
            pending[sinceHop++] = x[i]
            if (sinceHop == hop) {
                // Slide the window by one hop
                System.arraycopy(buf, hop, buf, 0, n - hop)
                System.arraycopy(pending, 0, buf, n - hop, hop)
                sinceHop = 0
                filled = min(n, filled + hop)
                if (filled == n) frame()
            }
        }
    }

    private fun frame() {
        for (i in 0 until n) { re[i] = buf[i] * win[i]; im[i] = 0.0 }
        fft(re, im)
        var flux = 0.0
        for (k in lo..hi) {
            val m = ln(1 + 1000 * sqrt(re[k] * re[k] + im[k] * im[k]))
            val d = m - prev[k]
            if (d > 0) flux += d
            prev[k] = m
        }
        values.add(flux)
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len
            val wr = cos(ang); val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until len / 2) {
                    val a = i + k; val b = a + len / 2
                    val xr = re[b] * cr - im[b] * ci
                    val xi = re[b] * ci + im[b] * cr
                    re[b] = re[a] - xr; im[b] = im[a] - xi
                    re[a] += xr; im[a] += xi
                    val nr = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = nr
                }
                i += len
            }
            len = len shl 1
        }
    }
}

object TempoDetector {
    /** Most songs a person writes sit around here; used only to choose between double and half. */
    @JvmField var PRIOR_BPM = 105.0
    @JvmField var PRIOR_WIDTH = 0.9
    @JvmField var PRIOR_W = 0.35
    @JvmField var ONSET_W2 = 0.5
    @JvmField var ONSET_W4 = 0.5

    fun fromSamples(x: FloatArray, rate: Int, chordStarts: List<Double> = emptyList()): Tempo? {
        val env = OnsetEnvelope(rate)
        env.feed(x)
        return fromEnvelope(env, chordStarts)
    }

    /** Mono 16-bit PCM after [header] bytes. */
    fun fromPcm(file: File, header: Int, rate: Int, chordStarts: List<Double> = emptyList()): Tempo? {
        val env = OnsetEnvelope(rate)
        DataInputStream(BufferedInputStream(FileInputStream(file), 1 shl 16)).use { input ->
            input.skipBytes(header)
            val block = ByteArray(8192)
            val f = FloatArray(4096)
            var carry = -1
            while (true) {
                val got = input.read(block)
                if (got <= 0) break
                var cnt = 0
                var i = 0
                if (carry >= 0 && got > 0) {
                    f[cnt++] = ((block[0].toInt() shl 8) or carry).toShort() / 32768f
                    i = 1; carry = -1
                }
                while (i + 1 < got) {
                    f[cnt++] = ((block[i + 1].toInt() shl 8) or (block[i].toInt() and 0xff)).toShort() / 32768f
                    i += 2
                }
                if (i < got) carry = block[i].toInt() and 0xff
                env.feed(f, cnt)
            }
        }
        return fromEnvelope(env, chordStarts)
    }

    /**
     * Picks the beat from the rhythm of the attacks and, when known, from where the chords
     * change: chords change on bars or half bars, which rules out 'dotted' readings of a
     * syncopated strum. Half/double tempo remains a matter of taste; the app offers x2 and ÷2.
     */
    fun fromEnvelope(env: OnsetEnvelope, chordStarts: List<Double> = emptyList()): Tempo? {
        val raw = env.values
        val n = raw.size
        val fps = env.fps
        if (n < fps * 4) return null  // under ~4 seconds: not enough to tell
        val w = (fps * 0.25).toInt()
        val pre = DoubleArray(n + 1)
        for (i in 0 until n) pre[i + 1] = pre[i] + raw[i]
        val e = DoubleArray(n) { i ->
            val a = max(0, i - w); val b = min(n, i + w + 1)
            max(0.0, raw[i] - (pre[b] - pre[a]) / (b - a))
        }
        val mean = e.average()
        for (i in 0 until n) e[i] -= mean

        val maxLag = min(n - 2, (fps * 60 / 40 * 4).toInt() + 2)
        val ac = DoubleArray(maxLag + 2)
        for (lag in 0..maxLag + 1) {
            if (lag >= n) break
            var s = 0.0
            for (i in 0 until n - lag) s += e[i] * e[i + lag]
            ac[lag] = s / (n - lag)
        }
        fun acAt(l: Double): Double {
            val i = l.toInt()
            if (i < 0 || i + 1 > maxLag + 1) return 0.0
            val f = l - i
            return ac[i] * (1 - f) + ac[i + 1] * f
        }
        // Candidate beat lengths: local peaks of the rhythm, and their musical relatives
        val minLag = fps * 60 / 200
        val maxBeat = min(fps * 60 / 45, maxLag / 4.0)
        val peaks = ArrayList<Double>()
        var l = minLag.toInt().coerceAtLeast(2)
        // Look for repeating rhythm up to a whole bar at the slowest tempo (sparse parts like piano on 1 and 3)
        while (l < maxLag - 1) {
            if (ac[l] > ac[l - 1] && ac[l] >= ac[l + 1] && ac[l] > 0) peaks.add(l.toDouble())
            l++
        }
        val cands = LinkedHashSet<Double>()
        for (pk in peaks.sortedByDescending { acAt(it) }.take(8)) for (m in doubleArrayOf(1.0, 2.0, 0.5, 0.25, 1.5, 2.0 / 3.0, 3.0, 1.0 / 3.0)) {
            val c = pk * m
            if (c in minLag..maxBeat) cands.add(c)
        }
        if (cands.isEmpty()) return null
        val onset = cands.associateWith { acAt(it) + ONSET_W2 * acAt(2 * it) + ONSET_W4 * acAt(4 * it) }
        val topOnset = onset.values.maxOrNull()?.takeIf { it > 0 } ?: return null
        val changes = chordStarts.sorted().zipWithNext { a, b -> b - a }.filter { it > 0.6 }
        var best = cands.first()
        var bestScore = Double.NEGATIVE_INFINITY
        for (c in cands) {
            val beatS = c / fps
            val bpm = 60 / beatS
            val prior = exp(-0.5 * (ln(bpm / PRIOR_BPM) / ln(2.0) / PRIOR_WIDTH).let { it * it })
            var score = max(0.0, onset[c]!!) / topOnset + PRIOR_W * prior
            if (changes.size >= 2) {
                // Chord changes should fall on whole half-bars (2 beats)
                val half = 2 * beatS
                var fit = 0.0
                for (d in changes) {
                    val k = d / half
                    val r = max(1.0, Math.round(k).toDouble())
                    fit += 1 - 2 * min(0.5, abs(k - r))
                }
                score += 0.9 * fit / changes.size
            }
            if (score > bestScore) { bestScore = score; best = c }
        }
        // Fine-tune the chosen beat length over the whole recording
        var period = best
        var bestFit = Double.NEGATIVE_INFINITY
        var bestPhase = 0.0
        var p = best * 0.97
        while (p <= best * 1.03) {
            val (fit, phase) = phaseFit(e, p)
            if (fit > bestFit) { bestFit = fit; period = p; bestPhase = phase }
            p += best * 0.002
        }
        val bpm = 60 * fps / period
        val conf = (acAt(period) / (ac[0].takeIf { it > 0 } ?: 1.0)).coerceIn(0.0, 1.0)
        return Tempo(bpm, env.timeOf(bestPhase), conf)
    }

    /** How well beats every [period] frames line up with the attacks, and the best starting frame. */
    private fun phaseFit(e: DoubleArray, period: Double): Pair<Double, Double> {
        var best = Double.NEGATIVE_INFINITY
        var bestPh = 0.0
        val steps = max(8, period.toInt())
        for (k in 0 until steps) {
            val ph = period * k / steps
            var s = 0.0
            var t = ph
            var cnt = 0
            while (t < e.size - 1) {
                val i = t.toInt(); val f = t - i
                s += e[i] * (1 - f) + e[i + 1] * f
                t += period
                cnt++
            }
            if (cnt > 0) s /= cnt
            if (s > best) { best = s; bestPh = ph }
        }
        return best to bestPh
    }

    /**
     * Which beat starts a bar: chords usually change on the first beat, so pick the beat
     * (out of four) that most chord changes land on. Returns the time of the first downbeat.
     */
    fun firstDownbeat(t: Tempo, chordStarts: List<Double>): Double {
        val beat = t.beat
        if (chordStarts.isEmpty()) return t.firstBeat
        // Bars always start on a beat. Each chord change votes for the beat it belongs to:
        // a change slightly late (analysis lag) or half a beat early (a 'pushed' chord,
        // very common in pop) both belong to the next beat at or after it.
        val votes = DoubleArray(4)
        for (cs in chordStarts) {
            val k = Math.round((cs - t.firstBeat) / beat + 0.1).toInt()
            votes[((k % 4) + 4) % 4] += 1.0
        }
        val d = votes.indices.maxByOrNull { votes[it] } ?: 0
        return t.firstBeat + d * beat
    }



}
