package com.chordfinder.app

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream

/** The two ways to analyse a whole song: ChordFinder's own, or the detector from TuneBox. */
object Engines {
    const val CHORDFINDER = "cf"
    const val TUNEBOX = "tb"

    fun analyze(engine: String, pcm: File, header: Int, rate: Int, allowOtherScales: Boolean, progress: (Double) -> Unit): SongAnalysis =
        if (engine == TUNEBOX) tuneBox(pcm, header, rate, progress)
        else SongRecorder.analyzePcm(pcm, header, rate, allowOtherScales, progress)

    /** TuneBox's detector on mono 16-bit PCM, turned into the same kind of result. */
    private fun tuneBox(pcm: File, header: Int, rate: Int, progress: (Double) -> Unit): SongAnalysis {
        val det = TuneBoxChords(rate)
        val total = ((pcm.length() - header) / 2).coerceAtLeast(1)
        val n = 4096
        val bytes = ByteArray(n * 2)
        val st = FloatArray(n * 2)
        var done = 0L
        BufferedInputStream(FileInputStream(pcm), 1 shl 16).use { input ->
            input.skip(header.toLong())
            while (true) {
                var got = 0
                while (got < bytes.size) { val r = input.read(bytes, got, bytes.size - got); if (r < 0) break; got += r }
                val frames = got / 2
                if (frames == 0) break
                for (i in 0 until frames) {
                    val v = ((bytes[2 * i].toInt() and 0xff) or (bytes[2 * i + 1].toInt() shl 8)).toShort() / 32768f
                    st[2 * i] = v; st[2 * i + 1] = v
                }
                det.add(st, frames)
                done += frames
                progress(0.85 * done / total)
                if (got < bytes.size) break
            }
        }
        val r = det.find()
        progress(1.0)
        val duration = total.toDouble() / rate
        val types = arrayOf(Quality.MAJ, Quality.MIN, Quality.DOM7, Quality.MIN7, Quality.MAJ7, Quality.SUS4, Quality.DIM)
        val spans = ArrayList<ChordSpan>()
        for (i in r.chords.indices) {
            val c = r.chords[i]
            if (c[1] < 0) continue  // no chord here
            val start = c[0] / 1000.0
            val end = if (i + 1 < r.chords.size) r.chords[i + 1][0] / 1000.0 else duration
            if (end > start) spans.add(ChordSpan(start, end, Chord(c[1], types[c[2].coerceIn(0, types.size - 1)])))
        }
        val key = Key(r.key, if (r.minor) ScaleType.MINOR else ScaleType.MAJOR)
        return SongAnalysis(duration, Math.round(r.cents).toInt(), listOf(KeySpan(0.0, duration, key)), spans, key)
    }
}
