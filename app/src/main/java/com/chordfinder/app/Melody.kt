package com.chordfinder.app

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** One sung note, in beats from the first "1" after the count-in. */
data class MNote(val start: Double, val len: Double, val midi: Int)

/** A sung or hummed melody, with where beat 0 falls in the recording. */
class Melody(val notes: List<MNote>, val offset: Double, val bpm: Double) {
    val bars: Int get() = if (notes.isEmpty()) 0 else ((notes.maxOf { it.start + it.len } - 0.25) / 4).toInt() + 1

    fun serialize(): String = notes.joinToString(";") {
        "%.2f:%.2f:%d".format(java.util.Locale.US, it.start, it.len, it.midi)
    }

    companion object {
        fun parse(notes: String, offset: Double, bpm: Double): Melody? = try {
            Melody(notes.split(';').filter { it.isNotBlank() }.map { n ->
                val p = n.split(':'); MNote(p[0].toDouble(), p[1].toDouble(), p[2].toInt())
            }, offset, bpm)
        } catch (e: Exception) { null }
    }
}

/**
 * Turns a recording of humming or singing into notes: pitch every ~12 ms (YIN), the singer's
 * own tuning taken out, steady stretches joined into notes, and the notes placed on the beat
 * grid of the song's tempo (the recording starts on "1" after the count-in; the exact start
 * is found from where the notes begin).
 */
object MelodyAnalyzer {
    const val WIN = 1024
    const val HOP = 256

    /** [pcm] mono samples at [rate]; [bpm] the song's tempo. */
    fun analyze(input: FloatArray, inputRate: Int, bpm: Double): Melody {
        // Half the sample rate is plenty for a voice, and makes the pitch search 4x faster
        val half2 = inputRate >= 32000
        val pcm = if (!half2) input else FloatArray(input.size / 2) { (input[2 * it] + input[2 * it + 1]) * 0.5f }
        val rate = if (half2) inputRate / 2 else inputRate
        val det = PitchDetector(rate, WIN)
        val n = max(0, (pcm.size - WIN) / HOP + 1)
        val pitch = DoubleArray(n) { Double.NaN }
        val rms = DoubleArray(n)
        val buf = FloatArray(WIN)
        for (i in 0 until n) {
            System.arraycopy(pcm, i * HOP, buf, 0, WIN)
            var e = 0.0
            for (v in buf) e += v * v
            rms[i] = sqrt(e / WIN)
            val r = det.detect(buf, 75.0, 1100.0) ?: continue
            if (r.clarity < 0.75) continue
            pitch[i] = 69 + 12 * ln(r.hz / 440.0) / ln(2.0)
        }
        val loud = rms.maxOrNull() ?: 0.0
        for (i in 0 until n) if (rms[i] < loud * 0.06) pitch[i] = Double.NaN
        // Median of 5 removes single wrong frames (octave jumps)
        val sm = DoubleArray(n) { Double.NaN }
        for (i in 0 until n) {
            if (pitch[i].isNaN()) continue
            val w = (max(0, i - 2)..min(n - 1, i + 2)).map { pitch[it] }.filter { !it.isNaN() }.sorted()
            sm[i] = w[w.size / 2]
        }
        // The singer's tuning: mean offset from the nearest semitone (circular)
        var cs = 0.0; var sn = 0.0
        for (v in sm) if (!v.isNaN()) { val a = 2 * PI * (v - v.roundToInt()); cs += cos(a); sn += sin(a) }
        val tune = if (cs == 0.0 && sn == 0.0) 0.0 else atan2(sn, cs) / (2 * PI)

        // Notes: steady stretches of pitch
        val hop = HOP.toDouble() / rate
        class Raw(val start: Double, val end: Double, val midi: Int)
        val raw = ArrayList<Raw>()
        var i = 0
        while (i < n) {
            if (sm[i].isNaN()) { i++; continue }
            val vals = ArrayList<Double>()
            var j = i
            var miss = 0
            while (j < n) {
                val v = sm[j]
                if (v.isNaN()) { if (++miss > 3) break; j++; continue }
                val cur = vals.sorted().let { if (it.isEmpty()) v else it[it.size / 2] }
                if (vals.size >= 3 && abs(v - cur) > 0.65) {
                    // A real change only if the next frames agree
                    val ahead = (j until min(n, j + 3)).map { sm[it] }.filter { !it.isNaN() }
                    if (ahead.size >= 2 && ahead.all { abs(it - cur) > 0.65 }) break
                }
                miss = 0
                vals.add(v); j++
            }
            val dur = vals.size * hop
            if (dur >= 0.09) {
                val med = vals.sorted()[vals.size / 2]
                raw.add(Raw(i * hop + WIN / 2.0 / rate - hop / 2, j * hop + WIN / 2.0 / rate - hop / 2, (med - tune).roundToInt()))
            }
            i = max(j, i + 1)
        }
        // Join repeated pitches with tiny gaps (a vibrato or a breath inside one note)
        val notesS = ArrayList<Raw>()
        for (r in raw) {
            val last = notesS.lastOrNull()
            if (last != null && last.midi == r.midi && r.start - last.end < 0.06) notesS[notesS.size - 1] = Raw(last.start, r.end, r.midi)
            else notesS.add(r)
        }

        // Beat grid: beat 0 near the start of the recording; fit the note starts to eighths
        val beat = 60.0 / bpm
        val half = beat / 2
        var bestO = 0.0
        var bestV = Double.NEGATIVE_INFINITY
        var o = -0.3
        while (o <= 0.45) {
            var v = 0.0
            // Notes start mostly on beats, then on eighths, and more often on the bar's first beat
            for (r in notesS) {
                val x = r.start - o
                v += min(1.0, r.end - r.start) * (cos(2 * PI * x / beat) + 0.3 * cos(2 * PI * x / half) + 0.15 * cos(2 * PI * x / (4 * beat)))
            }
            v -= 0.3 * abs(o - 0.05) * notesS.size
            if (v > bestV) { bestV = v; bestO = o }
            o += 0.01
        }
        // Times to beats, starts rounded to sixteenths
        val notes = notesS.mapNotNull { r ->
            val s = (((r.start - bestO) / beat) * 4).roundToInt() / 4.0
            val e = (((r.end - bestO) / beat) * 4).roundToInt() / 4.0
            if (e <= s || s < -0.5) null else MNote(max(0.0, s), e - max(0.0, s), r.midi)
        }
        return Melody(notes, bestO, bpm)
    }
}

/**
 * Chords for a melody. Each bar (or half bar) gets the chord whose notes the melody leans on
 * most (long notes and notes on the strong beats count more), chosen together with its
 * neighbours so the progression moves well (Viterbi over the bars).
 */
object Harmonizer {
    enum class Variant(val title: String, val why: String) {
        SIMPLE("פשוט: אקורד לכל תיבה", "רק אקורדים מהסולם, אחד בכל תיבה: הבסיס הבטוח למנגינה"),
        MOVING("תנועה: עד שניים בתיבה", "כשהמנגינה משנה כיוון באמצע התיבה, גם האקורד מתחלף"),
        COLOR("צבעוני", "גם דומיננטות משניות, אקורדים שאולים וספטימות: אותה מנגינה, הרמוניה עשירה"),
        EASTERN("מזרחי", "אקורדים מחיג'אז וכורד הקרובים לסולם, היכן שהמנגינה מתאימה להם")
    }

    private class Cand(val chord: Chord, val penalty: Double, val eastern: Boolean = false)

    fun harmonize(m: Melody, key: Key, v: Variant): Idea? {
        if (v != Variant.EASTERN) return harmonize(m, key, v, 0.0)
        // Eastern: lean a little more on the Eastern chords until at least one fits
        for (bonus in listOf(0.0, 0.1, 0.2)) harmonize(m, key, v, bonus)?.let { return it }
        return null
    }

    private fun harmonize(m: Melody, key: Key, v: Variant, easternBonus: Double): Idea? {
        if (m.notes.isEmpty()) return null
        val bars = m.bars.coerceIn(1, 16)
        val seg = if (v == Variant.MOVING || v == Variant.COLOR) 2 else 4
        val nSeg = bars * 4 / seg
        // Pitch-class weights per segment
        val w = Array(nSeg) { DoubleArray(12) }
        val down = IntArray(nSeg) { -1 }
        for (note in m.notes) {
            for (s in 0 until nSeg) {
                val a = s * seg.toDouble(); val b = a + seg
                val ov = min(b, note.start + note.len) - max(a, note.start)
                if (ov <= 0) continue
                val strong = abs(note.start - a) < 0.3 || (seg == 4 && abs(note.start - (a + 2)) < 0.3)
                w[s][((note.midi % 12) + 12) % 12] += ov * (if (strong) 1.5 else 1.0)
                if (abs(note.start - a) < 0.3) down[s] = ((note.midi % 12) + 12) % 12
            }
        }
        val cands = candidates(key, v)
        val m2 = cands.size
        fun emis(s: Int, c: Cand): Double {
            val ws = w[s]
            val tot = ws.sum()
            if (tot <= 0) return -c.penalty * 0.5
            val tones = c.chord.quality.intervals.map { (c.chord.root + it) % 12 }
            val triad = tones.take(3).toSet()
            val sev = tones.drop(3).toSet()
            var f = 0.0
            for (pc in 0 until 12) {
                val x = ws[pc]
                if (x == 0.0) continue
                f += x * when {
                    pc in triad -> 1.0
                    pc in sev -> 0.7
                    tones.any { (pc - it + 12) % 12 == 1 } -> -0.7  // half a step above a chord note: clashes
                    else -> -0.2
                }
            }
            var e = f / tot
            if (down[s] == c.chord.root) e += 0.15
            if (down[s] >= 0 && down[s] in triad) e += 0.1
            return e - c.penalty + if (c.eastern) easternBonus else 0.0
        }
        fun trans(a: Cand, b: Cand, s: Int): Double {
            if (a.chord == b.chord) return if (seg == 2) 0.12 else 0.02
            var t = 0.0
            val up = (b.chord.root - a.chord.root + 12) % 12
            if (up == 5) t += 0.15            // up a fourth (V -> I)
            if (up == 2 || up == 10) t += 0.04
            // A secondary dominant should go where it points
            if (a.chord.quality == Quality.DOM7 && a.chord.root != (key.tonic + 7) % 12) t += if (up == 5) 0.3 else -0.25
            // In half-bar mode, change mostly on the bar line
            if (seg == 2 && s % 2 == 1) t -= 0.08
            return t
        }
        val tonicIdx = cands.indexOfFirst { it.chord.root == key.tonic && it.chord.quality.intervals.take(3) == triadOf(key).quality.intervals.take(3) }
        // Viterbi
        val score = Array(nSeg) { DoubleArray(m2) }
        val back = Array(nSeg) { IntArray(m2) }
        for (j in 0 until m2) score[0][j] = emis(0, cands[j]) + if (j == tonicIdx) 0.25 else 0.0
        for (s in 1 until nSeg) for (j in 0 until m2) {
            var bv = Double.NEGATIVE_INFINITY; var bi = 0
            for (k in 0 until m2) { val x = score[s - 1][k] + trans(cands[k], cands[j], s); if (x > bv) { bv = x; bi = k } }
            score[s][j] = bv + emis(s, cands[j])
            back[s][j] = bi
        }
        // End on the tonic or the dominant if it fits nearly as well
        var last = 0
        for (j in 0 until m2) {
            val endBonus = { x: Int -> if (x == tonicIdx) 0.2 else if (cands[x].chord.root == (key.tonic + 7) % 12) 0.1 else 0.0 }
            if (score[nSeg - 1][j] + endBonus(j) > score[nSeg - 1][last] + endBonus(last)) last = j
        }
        val path = IntArray(nSeg)
        path[nSeg - 1] = last
        for (s in nSeg - 1 downTo 1) path[s - 1] = back[s][path[s]]
        val chords = ArrayList<Chord>(); val beats = ArrayList<Int>()
        for (s in 0 until nSeg) {
            val c = cands[path[s]].chord
            if (chords.lastOrNull() == c) beats[beats.size - 1] += seg else { chords.add(c); beats.add(seg) }
        }
        val east = path.any { cands[it].eastern }
        if (v == Variant.EASTERN && !east) return null
        return Idea(chords, v.title, v.why + " · ${bars} תיבות", v == Variant.EASTERN, null, beats)
    }

    private fun triadOf(key: Key): Chord = key.diatonic().first().second

    private fun candidates(key: Key, v: Variant): List<Cand> {
        val t = key.tonic
        val out = LinkedHashMap<Chord, Cand>()
        fun add(c: Chord, pen: Double, eastern: Boolean = false) { if (c !in out) out[c] = Cand(c, pen, eastern) }
        val dia = key.diatonic()
        for ((i, d) in dia.withIndex()) if (d.second.quality != Quality.DIM) add(d.second, if (i == 0) 0.0 else 0.02)
        val minor = (key.type.steps.getOrNull(2) ?: 4) == 3
        if (minor && key.type != ScaleType.HIJAZ) add(Chord((t + 7) % 12, Quality.MAJ), 0.03)  // V major (harmonic minor)
        when (v) {
            Variant.SIMPLE -> {}
            Variant.MOVING -> for (d in dia) if (d.third.quality != Quality.DIM7 && d.third.quality != Quality.M7B5) add(d.third, 0.06)
            Variant.COLOR -> {
                for (d in dia) add(d.third, 0.06)
                // Secondary dominants of the chords in the key
                for (d in dia.drop(1)) if (d.second.quality != Quality.DIM) add(Chord((d.second.root + 7) % 12, Quality.DOM7), 0.1)
                // Borrowed chords
                if (!minor) { add(Chord((t + 5) % 12, Quality.MIN), 0.1); add(Chord((t + 10) % 12, Quality.MAJ), 0.1); add(Chord((t + 8) % 12, Quality.MAJ), 0.12) }
                else { add(Chord((t + 5) % 12, Quality.MAJ), 0.1); add(Chord((t + 7) % 12, Quality.DOM7), 0.04) }
            }
            Variant.EASTERN -> {
                val eastKeys = if (minor) listOf(Key((t + 7) % 12, ScaleType.HIJAZ), Key(t, ScaleType.KURD))
                    else listOf(Key(t, ScaleType.HIJAZ), Key((t + 9) % 12, ScaleType.KURD), Key((t + 4) % 12, ScaleType.HIJAZ))
                for (ek in eastKeys) for (d in ek.diatonic()) {
                    val c = d.second
                    if (c.quality == Quality.DIM || c.quality == Quality.AUG) continue
                    if (c !in out) add(c, -0.02, eastern = true)
                }
            }
        }
        return out.values.toList()
    }
}
