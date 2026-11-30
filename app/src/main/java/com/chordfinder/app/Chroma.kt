package com.chordfinder.app

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One analysed block: full chroma, low-register (bass) chroma, accompaniment chroma
 * (weighted toward the low and middle register, where chords live) and input level.
 */
class Frame(val chroma: DoubleArray, val bass: DoubleArray, val accomp: DoubleArray, val levelDb: Double) {
    val silent: Boolean get() = chroma.sum() <= 0.0
}

/**
 * Turns a block of audio into a 12-bin pitch-class profile (chroma).
 * Spectral peaks are interpolated, overtones of lower peaks are damped,
 * and notes below ~260 Hz are also collected separately as the bass line.
 */
class ChromaExtractor(private val sampleRate: Int, val size: Int) {
    private val window = DoubleArray(size) { 0.5 - 0.5 * cos(2 * PI * it / (size - 1)) }
    private val re = DoubleArray(size)
    private val im = DoubleArray(size)
    private val mag = DoubleArray(size / 2)
    private val cosT = DoubleArray(size / 2) { cos(-2 * PI * it / size) }
    private val sinT = DoubleArray(size / 2) { sin(-2 * PI * it / size) }

    private val minBin = (MIN_FREQ * size / sampleRate).toInt().coerceAtLeast(2)
    private val maxBin = (MAX_FREQ * size / sampleRate).toInt().coerceAtMost(size / 2 - 2)

    private val peakFreq = DoubleArray(512)
    private val peakMag = DoubleArray(512)

    var levelDb = -100.0
        private set

    fun process(samples: FloatArray): Frame {
        require(samples.size == size)
        var sumSq = 0.0
        for (i in 0 until size) {
            val s = samples[i].toDouble()
            sumSq += s * s
            re[i] = s * window[i]
            im[i] = 0.0
        }
        val rms = sqrt(sumSq / size)
        levelDb = if (rms > 1e-9) 20 * log10(rms) else -100.0
        val chroma = DoubleArray(12)
        val bass = DoubleArray(12)
        val accomp = DoubleArray(12)
        if (levelDb < SILENCE_DB) return Frame(chroma, bass, accomp, levelDb)

        fft()
        var peak = 0.0
        for (k in 0 until size / 2) {
            mag[k] = sqrt(re[k] * re[k] + im[k] * im[k])
            if (k in minBin..maxBin && mag[k] > peak) peak = mag[k]
        }
        val threshold = peak * 0.04
        var n = 0
        for (k in minBin..maxBin) {
            val b = mag[k]
            if (b < threshold || b <= mag[k - 1] || b < mag[k + 1]) continue
            val a = ln(mag[k - 1] + 1e-12)
            val bl = ln(b + 1e-12)
            val c = ln(mag[k + 1] + 1e-12)
            val denom = a - 2 * bl + c
            val delta = if (denom != 0.0) (0.5 * (a - c) / denom).coerceIn(-0.5, 0.5) else 0.0
            if (n < peakFreq.size) {
                peakFreq[n] = (k + delta) * sampleRate / size
                peakMag[n] = b
                n++
            }
        }
        for (p in 0 until n) {
            val f = peakFreq[p]
            // Lower partials are more likely to be the notes actually played
            var w = sqrt(peakMag[p]) / (1 + f / 700.0)
            // Damp a peak that is an overtone of a lower peak. Plucked strings often have
            // overtones louder than the fundamental, so even a weaker parent counts.
            for (q in 0 until p) {
                if (peakMag[q] < peakMag[p] * PARENT_RATIO) continue
                val ratio = f / peakFreq[q]
                val h = ratio.roundToInt()
                if (h in 2..8 && abs(ratio - h) < 0.03 * h) { w *= DAMP; break }
            }
            val midi = 69 + 12 * ln(f / 440.0) / ln(2.0)
            val pc = ((midi.roundToInt() % 12) + 12) % 12
            chroma[pc] += w
            if (f < 260) bass[pc] += w
            accomp[pc] += w * registerWeight(f)
        }
        val total = chroma.sum()
        if (total > 0) for (i in 0 until 12) chroma[i] /= total
        val bt = bass.sum()
        if (bt > 0) for (i in 0 until 12) bass[i] /= bt
        val at = accomp.sum()
        if (at > 0) for (i in 0 until 12) accomp[i] /= at
        return Frame(chroma, bass, accomp, levelDb)
    }

    /** Melody and solos sit high; the harmony lives in the bass and middle register. */
    private fun registerWeight(f: Double): Double = when {
        f < 260 -> 1.8
        f < 520 -> 1.0
        f < 900 -> 0.45
        else -> 0.15
    }

    private fun fft() {
        val n = size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val half = len / 2
            val step = n / len
            var i = 0
            while (i < n) {
                for (k in 0 until half) {
                    val wr = cosT[k * step]
                    val wi = sinT[k * step]
                    val xr = re[i + k + half] * wr - im[i + k + half] * wi
                    val xi = re[i + k + half] * wi + im[i + k + half] * wr
                    re[i + k + half] = re[i + k] - xr
                    im[i + k + half] = im[i + k] - xi
                    re[i + k] += xr
                    im[i + k] += xi
                }
                i += len
            }
            len = len shl 1
        }
    }

    companion object {
        const val SILENCE_DB = -55.0
        var MIN_FREQ = 55.0
        var MAX_FREQ = 1500.0
        var PARENT_RATIO = 0.15
        var DAMP = 0.3
    }
}

/** How readily the shown chord may change. */
enum class Stability(
    val hebrew: String,
    /** Evidence needed to switch chord (Viterbi switching penalty). */
    val penalty: Double,
    val alpha: Double,
    val keyPrior: Double,
    /** Simple vocabulary: major, minor, 7, m7. */
    val simple: Boolean,
    /** Decide each moment this many seconds later, after seeing what follows. */
    val lag: Double,
    /** Accompaniment mode: weight low register, only chords of the key, minimum chord length. */
    val accompaniment: Boolean,
    val minHold: Double
) {
    FAST("נגינה לבד", 3.0, 0.5, 1.04, false, 0.1, false, 0.0),
    NORMAL("רגיל", 5.0, 0.5, 1.05, false, 0.15, false, 0.0),
    SONG("ליווי לשיר", 12.0, 0.5, 1.0, true, 0.25, true, 0.6)
}

/**
 * Tracks key and chord over time.
 * Key: needs a warm-up of real music before it is shown, then changes only when another
 * key leads steadily. Chord: online Viterbi decoding with a short look-ahead, so a clear
 * change switches fast while a passing melody note never builds up enough evidence.
 * In accompaniment mode only the chords of the key are candidates and a chord stays on
 * screen for a minimum time, so the result is a chord you can play along with.
 */
class HarmonyTracker(private val frameSeconds: Double = 2048.0 / 44100.0) {
    val keyChroma = DoubleArray(12)
    val chordChroma = DoubleArray(12)
    val bassChroma = DoubleArray(12)

    var stability = Stability.NORMAL
        set(v) {
            if (field != v) { field = v; buildStates() }
        }
    var lockedKey: Key? = null
        set(v) { field = v; buildStates() }
    var keyRanking: List<KeyResult> = emptyList()
        private set
    var confirmedKey: Key? = null
        private set
    var currentChord: ChordResult? = null
        private set
    val history = ArrayList<Chord>()

    var heardSeconds = 0.0
        private set
    val keyProgress: Double get() = (heardSeconds / KEY_WARMUP_S).coerceIn(0.0, 1.0)
    val tentativeKey: Key? get() = keyRanking.firstOrNull()?.key

    private var challenger: Key? = null
    private var challengerSeconds = 0.0
    private var silentFrames = 0
    private var shownSeconds = 0.0

    private var states: List<Chord> = emptyList()
    private var statesKey: Key? = null
    private var delta = DoubleArray(0)
    private var lagFrames = 1
    private var back: Array<IntArray> = emptyArray()
    private var backPos = 0
    private var backCount = 0
    private val keyDecay = Math.pow(0.5, frameSeconds / KEY_HALF_LIFE_S)

    val key: Key?
        get() = lockedKey ?: confirmedKey

    init { buildStates() }

    private fun buildStates() {
        val k = key
        statesKey = k
        states = if (stability.accompaniment && k != null) {
            // Chords of the key (triads), plus the dominant seventh
            val list = LinkedHashSet<Chord>()
            for ((_, triad, seventh) in k.diatonic()) {
                list.add(triad)
                if (seventh.quality == Quality.DOM7) list.add(seventh)
            }
            list.toList()
        } else {
            val qs = when {
                stability.accompaniment -> listOf(Quality.MAJ, Quality.MIN)
                stability.simple -> listOf(Quality.MAJ, Quality.MIN, Quality.DOM7, Quality.MIN7)
                else -> Quality.values().filter { it.detect }
            }
            (0 until 12).flatMap { r -> qs.map { Chord(r, it) } }
        }
        delta = DoubleArray(states.size)
        currentChord?.let { c ->
            val i = states.indexOf(c.chord)
            if (i >= 0) delta[i] = stability.penalty
        }
        lagFrames = maxOf(1, Math.round(stability.lag / frameSeconds).toInt())
        back = Array(lagFrames) { IntArray(states.size) }
        backPos = 0
        backCount = 0
    }

    fun reset() {
        keyChroma.fill(0.0)
        chordChroma.fill(0.0)
        bassChroma.fill(0.0)
        keyRanking = emptyList()
        confirmedKey = null
        challenger = null
        challengerSeconds = 0.0
        heardSeconds = 0.0
        currentChord = null
        history.clear()
        buildStates()
    }

    fun add(frame: Frame) {
        if (frame.silent) {
            silentFrames++
            for (i in 0 until 12) { chordChroma[i] *= 0.7; bassChroma[i] *= 0.7 }
            if (silentFrames * frameSeconds > 0.6) {
                currentChord = null
                delta.fill(0.0)
                backCount = 0
            }
            return
        }
        silentFrames = 0
        heardSeconds += frameSeconds
        shownSeconds += frameSeconds
        val a = stability.alpha
        val src = if (stability.accompaniment) frame.accomp else frame.chroma
        for (i in 0 until 12) {
            keyChroma[i] = keyChroma[i] * keyDecay + frame.chroma[i] + BASS_KEY_WEIGHT * frame.bass[i]
            chordChroma[i] = chordChroma[i] * (1 - a) + src[i] * a
            bassChroma[i] = bassChroma[i] * (1 - a) + frame.bass[i] * a
        }
        updateKey()
        if (key != statesKey) buildStates()
        updateChord()
    }

    private fun updateKey() {
        keyRanking = KeyDetector.rank(keyChroma)
        val top = keyRanking.firstOrNull()?.key ?: return
        if (heardSeconds < KEY_WARMUP_S) return
        val shown = confirmedKey
        if (shown == null) {
            confirmedKey = top
            return
        }
        if (top == shown) {
            challenger = null
            challengerSeconds = 0.0
            return
        }
        if (top == challenger) challengerSeconds += frameSeconds else {
            challenger = top
            challengerSeconds = frameSeconds
        }
        if (challengerSeconds >= KEY_SWITCH_S) {
            confirmedKey = top
            challenger = null
            challengerSeconds = 0.0
        }
    }

    private fun updateChord() {
        val norm = Math.sqrt(chordChroma.sumOf { it * it })
        if (norm < 1e-9) return
        val k = key
        val diatonic = k?.diatonic()?.flatMap { listOf(it.second, it.third) }?.toSet() ?: emptySet()
        val bassPc = ChordDetector.bassPcOf(bassChroma)
        var prevBest = Double.NEGATIVE_INFINITY
        var prevArg = 0
        for (i in delta.indices) if (delta[i] > prevBest) { prevBest = delta[i]; prevArg = i }
        val stay = prevBest - stability.penalty
        val bp = back[backPos]
        val scores = DoubleArray(states.size)
        for (i in states.indices) {
            val sc = ChordDetector.score(states[i], chordChroma, norm, bassPc, diatonic, stability.keyPrior)
            scores[i] = sc
            if (delta[i] >= stay) { bp[i] = i } else { delta[i] = stay; bp[i] = prevArg }
            delta[i] += BETA * sc
        }
        var mx = Double.NEGATIVE_INFINITY
        var best = 0
        for (i in delta.indices) if (delta[i] > mx) { mx = delta[i]; best = i }
        for (i in delta.indices) delta[i] -= mx
        backPos = (backPos + 1) % lagFrames
        if (backCount < lagFrames) backCount++

        // Follow the best path back lagFrames steps: brief detours that did not last are dropped
        var state = best
        var pos = backPos
        for (k in 0 until backCount - 1) {
            pos = (pos - 1 + lagFrames) % lagFrames
            state = back[pos][state]
        }
        if (backCount < lagFrames) return
        val sc = scores[state]
        if (sc < MIN_CHORD_SCORE && currentChord == null) return

        val chord = states[state]
        val cur = currentChord
        if (cur != null && cur.chord != chord && shownSeconds < stability.minHold) return
        if (cur?.chord != chord) {
            shownSeconds = 0.0
            if (history.lastOrNull() != chord) {
                history.add(chord)
                if (history.size > 16) history.removeAt(0)
            }
        }
        currentChord = ChordResult(chord, sc)
    }

    companion object {
        const val KEY_HALF_LIFE_S = 25.0
        const val BASS_KEY_WEIGHT = 0.5
        const val KEY_WARMUP_S = 12.0
        const val KEY_SWITCH_S = 8.0
        const val BETA = 10.0
        const val MIN_CHORD_SCORE = 0.70
    }
}
