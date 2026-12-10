package com.chordfinder.app

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** One chord in the analysed song, from [start] to [end] seconds. */
data class ChordSpan(val start: Double, val end: Double, val chord: Chord)

/** A stretch of the song in one key. */
data class KeySpan(val start: Double, val end: Double, val key: Key)

class SongAnalysis(
    val duration: Double,
    val tuningCents: Int,
    val keys: List<KeySpan>,
    val chords: List<ChordSpan>,
    /** Key of the song as a whole. */
    val globalKey: Key? = null
) {
    /** The song's key: measured over the whole song, or else the key that covers most of it. */
    val mainKey: Key? get() = globalKey ?: keys.groupBy { it.key }.maxByOrNull { (_, v) -> v.sumOf { it.end - it.start } }?.key

    /** Parts of the song that seem to be in a different key from the main one. */
    val otherKeys: List<KeySpan> get() = keys.filter { it.key != mainKey }

    /** Chords used, most-used first. */
    fun chordSummary(): List<Pair<Chord, Double>> =
        chords.groupBy { it.chord }.map { (c, v) -> c to v.sumOf { it.end - it.start } }.sortedByDescending { it.second }

    fun chordAt(t: Double): Int = chords.indexOfFirst { t >= it.start && t < it.end }

    fun keyAt(t: Double): Key? = keys.firstOrNull { t >= it.start && t < it.end }?.key ?: keys.lastOrNull()?.key

    /** Compact text form, for saving a chord sheet (no audio). */
    fun serialize(): String = buildString {
        append("v1;").append("%.2f".format(java.util.Locale.US, duration)).append(';').append(tuningCents).append('\n')
        globalKey?.let { append("G;").append(it.tonic).append(';').append(it.type.name).append('\n') }
        for (k in keys) append("K;%.2f;%.2f;%d;%s\n".format(java.util.Locale.US, k.start, k.end, k.key.tonic, k.key.type.name))
        for (c in chords) append("C;%.2f;%.2f;%d;%s\n".format(java.util.Locale.US, c.start, c.end, c.chord.root, c.chord.quality.name))
    }

    companion object {
        fun parse(text: String): SongAnalysis? = try {
            val lines = text.trim().lines()
            val head = lines[0].split(';')
            val keys = ArrayList<KeySpan>()
            val chords = ArrayList<ChordSpan>()
            var global: Key? = null
            for (l in lines.drop(1)) {
                val p = l.split(';')
                when (p[0]) {
                    "G" -> global = Key(p[1].toInt(), ScaleType.valueOf(p[2]))
                    "K" -> keys.add(KeySpan(p[1].toDouble(), p[2].toDouble(), Key(p[3].toInt(), ScaleType.valueOf(p[4]))))
                    "C" -> chords.add(ChordSpan(p[1].toDouble(), p[2].toDouble(), Chord(p[3].toInt(), Quality.valueOf(p[4]))))
                }
            }
            SongAnalysis(head[1].toDouble(), head[2].toInt(), keys, chords, global)
        } catch (e: Exception) {
            null
        }
    }
}

/** Settings for whole-song analysis (tested on real phone recordings). */
object SongTuning {
    @JvmField var SMOOTH_S = 0.5
    @JvmField var PENALTY = 20.0
    @JvmField var BETA = 10.0
    @JvmField var KEY_PRIOR = 1.04
    @JvmField var MIN_CHORD_S = 0.5
    @JvmField var UNI_GAIN = 0.05
    @JvmField var TRANS_GAIN = 0.5
    @JvmField var KEY_WINDOW_S = 30.0
    @JvmField var KEY_MIN_S = 20.0
    @JvmField var KEY_MARGIN = 0.05
    /** How far (seconds) a chord change may be moved to where the sound really changes; 0 = off. */
    @JvmField var REFINE_S = 0.5
}

/**
 * Analyses a whole recording at once. Unlike live listening it can look both backward and
 * forward, so each chord is decided with the full context: the song's tuning, its keys, the
 * chords and moves it uses most, and where each chord really starts and ends.
 */
object SongAnalyzer {
    private val VOCAB = (0 until 12).flatMap { r -> listOf(Quality.MAJ, Quality.MIN, Quality.DOM7).map { Chord(r, it) } }

    /**
     * [frames] are analysis frames every [hopSeconds]; frame i covers the audio ending at (i + 1) * hop + window.
     * [windowSeconds] is the analysis window length, used to centre the times.
     */
    fun analyze(frames: List<Frame>, hopSeconds: Double, windowSeconds: Double, tuningCents: Int, allowOtherScales: Boolean = false): SongAnalysis {
        val n = frames.size
        val centre = DoubleArray(n) { i -> i * hopSeconds + windowSeconds / 2 }
        val duration = if (n == 0) 0.0 else centre.last() + windowSeconds / 2
        if (n < 10) return SongAnalysis(duration, tuningCents, emptyList(), emptyList())

        val keys = keySpans(frames, centre, hopSeconds, allowOtherScales)
        val total = DoubleArray(12)
        for (f in frames) for (k in 0 until 12) total[k] += f.chroma[k] + 0.5 * f.bass[k]
        val global = KeyDetector.rank(total, allowOtherScales).firstOrNull()?.key

        // Centred smoothing of the accompaniment and bass chroma
        val w = max(0, (SongTuning.SMOOTH_S / hopSeconds / 2).toInt())
        val acc = Array(n) { DoubleArray(12) }
        val bass = Array(n) { DoubleArray(12) }
        val silent = BooleanArray(n) { frames[it].silent }
        run {
            val sa = DoubleArray(12)
            val sb = DoubleArray(12)
            // prefix sums
            val pa = Array(n + 1) { DoubleArray(12) }
            val pb = Array(n + 1) { DoubleArray(12) }
            for (i in 0 until n) for (k in 0 until 12) {
                pa[i + 1][k] = pa[i][k] + frames[i].accomp[k]
                pb[i + 1][k] = pb[i][k] + frames[i].bass[k]
            }
            for (i in 0 until n) {
                val lo = max(0, i - w)
                val hi = min(n, i + w + 1)
                for (k in 0 until 12) {
                    sa[k] = pa[hi][k] - pa[lo][k]
                    sb[k] = pb[hi][k] - pb[lo][k]
                }
                acc[i] = sa.copyOf()
                bass[i] = sb.copyOf()
            }
        }

        // Emission scores
        val m = VOCAB.size
        val emis = Array(n) { DoubleArray(m) }
        for (i in 0 until n) {
            val key = keyAt(keys, centre[i])
            val dia = key?.diatonic()?.flatMap { listOf(it.second, it.third) }?.toSet() ?: emptySet()
            val norm = sqrt(acc[i].sumOf { it * it })
            if (norm < 1e-9) continue
            val bp = ChordDetector.bassPcOf(bass[i])
            for (j in 0 until m) emis[i][j] = ChordDetector.score(VOCAB[j], acc[i], norm, bp, dia, SongTuning.KEY_PRIOR)
        }

        // Pass 1: plain decoding. Pass 2: with what pass 1 learned about this song.
        var path = viterbi(emis, null, null)
        val uni = DoubleArray(m)
        val trans = Array(m) { DoubleArray(m) }
        for (i in 0 until n) uni[path[i]] += 1.0
        val us = uni.sum()
        if (us > 0) for (j in 0 until m) uni[j] /= us
        for (i in 1 until n) if (path[i] != path[i - 1]) trans[path[i - 1]][path[i]] += 1.0
        for (a in 0 until m) {
            val t = trans[a].sum()
            if (t > 0) for (b in 0 until m) trans[a][b] /= (t + 1.0)
        }
        path = viterbi(emis, uni, trans)

        // Spans, silence removed, too-short chords merged into a neighbour
        var spans = ArrayList<ChordSpan>()
        var i = 0
        while (i < n) {
            var j = i
            while (j < n && path[j] == path[i] && silent[j] == silent[i]) j++
            if (!silent[i]) spans.add(ChordSpan(centre[i] - hopSeconds / 2, centre[j - 1] + hopSeconds / 2, VOCAB[path[i]]))
            i = j
        }
        spans = mergeShort(spans)
        if (SongTuning.REFINE_S > 0) spans = refine(spans, frames, centre, hopSeconds, keys)
        return SongAnalysis(duration, tuningCents, keys, spans, global)
    }

    /**
     * Moves each chord change to the exact moment the sound changes. The decoding above works on
     * smoothed sound, which blurs the edges; here each edge is placed where the frames before it
     * fit the old chord and the frames after it fit the new one best (unsmoothed, frame by frame).
     */
    private fun refine(spans: ArrayList<ChordSpan>, frames: List<Frame>, centre: DoubleArray, hop: Double, keys: List<KeySpan>): ArrayList<ChordSpan> {
        if (spans.size < 2) return spans
        val n = frames.size
        val reach = SongTuning.REFINE_S
        // Frame index nearest to a time
        fun idx(t: Double): Int = ((t - centre[0]) / hop).toInt().coerceIn(0, n - 1)
        // Lightly smoothed (3 frames) score of a chord at frame i
        val cache = HashMap<Long, Double>()
        fun fit(c: Chord, i: Int): Double = cache.getOrPut(i.toLong() * 64 + VOCAB.indexOf(c).coerceAtLeast(0)) {
            val a = DoubleArray(12)
            val b = DoubleArray(12)
            for (j in max(0, i - 1)..min(n - 1, i + 1)) for (k in 0 until 12) { a[k] += frames[j].accomp[k]; b[k] += frames[j].bass[k] }
            val norm = sqrt(a.sumOf { it * it })
            if (norm < 1e-9) 0.0 else ChordDetector.score(c, a, norm, ChordDetector.bassPcOf(b), emptySet(), 1.0)
        }
        val out = ArrayList(spans)
        for (k in 1 until out.size) {
            val prev = out[k - 1]
            val cur = out[k]
            if (cur.start - prev.end > 0.05) continue  // a silence between them: keep as is
            // Stay well inside both chords
            val lo = max(cur.start - reach, prev.start + (prev.end - prev.start) / 2)
            val hi = min(cur.start + reach, cur.start + (cur.end - cur.start) / 2)
            val i0 = idx(lo)
            val i1 = idx(hi)
            if (i1 - i0 < 2) continue
            // Best split: frames [i0, s) old chord, [s, i1] new chord
            var best = idx(cur.start)
            var bestV = Double.NEGATIVE_INFINITY
            var left = 0.0
            var right = 0.0
            for (i in i0..i1) right += fit(cur.chord, i)
            for (s in i0..i1) {
                // Small pull toward the decoded position, so flat stretches keep it
                val v = left + right - 0.02 * abs(s - idx(cur.start))
                if (v > bestV) { bestV = v; best = s }
                left += fit(prev.chord, s)
                right -= fit(cur.chord, s)
            }
            val t = centre[best] - hop / 2
            if (t > prev.start + 0.1 && t < cur.end - 0.1) {
                out[k - 1] = prev.copy(end = t)
                out[k] = cur.copy(start = t)
            }
        }
        return out
    }

    private fun viterbi(emis: Array<DoubleArray>, uni: DoubleArray?, trans: Array<DoubleArray>?): IntArray {
        val n = emis.size
        val m = emis[0].size
        val pen = SongTuning.PENALTY
        val beta = SongTuning.BETA
        val back = Array(n) { IntArray(m) }
        var delta = DoubleArray(m) { beta * emis[0][it] }
        for (i in 1 until n) {
            val nd = DoubleArray(m)
            var bestPrev = 0
            for (a in 1 until m) if (delta[a] > delta[bestPrev]) bestPrev = a
            for (b in 0 until m) {
                var from = b
                var v = delta[b]
                if (trans == null) {
                    val sw = delta[bestPrev] - pen
                    if (sw > v) { v = sw; from = bestPrev }
                } else {
                    for (a in 0 until m) {
                        if (a == b) continue
                        val sw = delta[a] - pen * (1 - SongTuning.TRANS_GAIN * trans[a][b])
                        if (sw > v) { v = sw; from = a }
                    }
                }
                var e = beta * emis[i][b]
                if (uni != null) e += beta * SongTuning.UNI_GAIN * uni[b]
                nd[b] = v + e
                back[i][b] = from
            }
            val mx = nd.maxOrNull() ?: 0.0
            for (b in 0 until m) nd[b] -= mx
            delta = nd
        }
        val path = IntArray(n)
        var s = 0
        for (b in 1 until m) if (delta[b] > delta[s]) s = b
        for (i in n - 1 downTo 0) {
            path[i] = s
            s = back[i][s]
        }
        return path
    }

    private fun mergeShort(input: List<ChordSpan>): ArrayList<ChordSpan> {
        val out = ArrayList(input)
        val minLen = SongTuning.MIN_CHORD_S
        var changed = true
        while (changed) {
            changed = false
            var idx = -1
            var shortest = minLen
            for (k in out.indices) {
                val len = out[k].end - out[k].start
                if (len < shortest) { shortest = len; idx = k }
            }
            if (idx >= 0 && out.size > 1) {
                val s = out[idx]
                val prev = out.getOrNull(idx - 1)
                val next = out.getOrNull(idx + 1)
                val prevNear = prev != null && s.start - prev.end < 0.3
                val nextNear = next != null && next.start - s.end < 0.3
                when {
                    prevNear && (!nextNear || prev!!.end - prev.start >= next!!.end - next.start) ->
                        out[idx - 1] = prev!!.copy(end = s.end)
                    nextNear -> out[idx + 1] = next!!.copy(start = s.start)
                    else -> { /* isolated short chord between silences: keep it */ }
                }
                if (prevNear || nextNear) {
                    out.removeAt(idx)
                    changed = true
                }
            }
            // Join neighbours that became the same chord
            var k = 1
            while (k < out.size) {
                if (out[k].chord == out[k - 1].chord && out[k].start - out[k - 1].end < 0.3) {
                    out[k - 1] = out[k - 1].copy(end = out[k].end)
                    out.removeAt(k)
                    changed = true
                } else k++
            }
            if (!changed) break
            // Stop once nothing short and joinable remains
            if (out.none { it.end - it.start < minLen }) break
        }
        return out
    }

    /** Key over a sliding window; a new key must last a while to count as a change. */
    private fun keySpans(frames: List<Frame>, centre: DoubleArray, hop: Double, allowOther: Boolean): List<KeySpan> {
        val n = frames.size
        val half = max(1, (SongTuning.KEY_WINDOW_S / hop / 2).toInt())
        val total = DoubleArray(12)
        for (f in frames) for (k in 0 until 12) total[k] += f.chroma[k] + 0.5 * f.bass[k]
        val global = KeyDetector.rank(total, allowOther).firstOrNull()?.key ?: return emptyList()
        // Prefix sums for the window
        val pre = Array(n + 1) { DoubleArray(12) }
        for (i in 0 until n) for (k in 0 until 12) pre[i + 1][k] = pre[i][k] + frames[i].chroma[k] + 0.5 * frames[i].bass[k]
        val step = max(1, (2.0 / hop).toInt())
        val local = ArrayList<Pair<Double, Key>>()
        var i = 0
        while (i < n) {
            val lo = max(0, i - half)
            val hi = min(n, i + half + 1)
            val c = DoubleArray(12) { pre[hi][it] - pre[lo][it] }
            val r = KeyDetector.rank(c, allowOther)
            // Keep the song's main key unless another key is clearly better here
            val top = r.firstOrNull()
            val g = r.firstOrNull { it.key == global }
            val k = if (top != null && g != null && top.score - g.score > SongTuning.KEY_MARGIN) top.key else global
            local.add(centre[i] to k)
            i += step
        }
        // Group, then drop key stretches that are too short
        val spans = ArrayList<KeySpan>()
        var s = 0
        while (s < local.size) {
            var e = s
            while (e < local.size && local[e].second == local[s].second) e++
            val start = if (spans.isEmpty()) 0.0 else local[s].first
            val end = if (e < local.size) local[e].first else centre.last() + hop
            spans.add(KeySpan(start, end, local[s].second))
            s = e
        }
        val merged = ArrayList<KeySpan>()
        for (sp in spans) {
            if (sp.end - sp.start < SongTuning.KEY_MIN_S && merged.isNotEmpty()) {
                merged[merged.size - 1] = merged.last().copy(end = sp.end)
            } else if (merged.isNotEmpty() && merged.last().key == sp.key) {
                merged[merged.size - 1] = merged.last().copy(end = sp.end)
            } else merged.add(sp)
        }
        if (merged.size > 1 && merged[0].end - merged[0].start < SongTuning.KEY_MIN_S) {
            merged[1] = merged[1].copy(start = 0.0)
            merged.removeAt(0)
        }
        return merged
    }

    private fun keyAt(keys: List<KeySpan>, t: Double): Key? =
        keys.firstOrNull { t >= it.start && t < it.end }?.key ?: keys.lastOrNull()?.key
}
