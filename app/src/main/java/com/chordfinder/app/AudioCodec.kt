package com.chordfinder.app

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Records a take straight to compressed audio: HE-AAC, mono, 48 kbps in an .m4a file
 * (about 0.35 MB per minute). Falls back to plain AAC on phones without an HE-AAC encoder.
 */
class TakeRecorder(
    private val file: File,
    private val onTick: (seconds: Double, level: Float) -> Unit
) {
    private var rec: MediaRecorder? = null
    private val ui = Handler(Looper.getMainLooper())
    private var startedAt = 0L
    val isRecording: Boolean get() = rec != null
    val seconds: Double get() = if (startedAt == 0L) 0.0 else (System.currentTimeMillis() - startedAt) / 1000.0

    private val poll = object : Runnable {
        override fun run() {
            val r = rec ?: return
            val amp = try { r.maxAmplitude } catch (e: Exception) { 0 }
            val level = if (amp <= 0) 0f else ((20 * Math.log10(amp / 32767.0) + 50) / 50).toFloat().coerceIn(0f, 1f)
            onTick(seconds, level)
            if (seconds < MAX_SECONDS) ui.postDelayed(this, 100)
        }
    }

    /** Returns an error message, or null when recording started. */
    fun start(): String? {
        for (he in listOf(true, false)) {
            @Suppress("DEPRECATION")
            val r = MediaRecorder()
            try {
                r.setAudioSource(MediaRecorder.AudioSource.MIC)
                r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                r.setAudioEncoder(if (he) MediaRecorder.AudioEncoder.HE_AAC else MediaRecorder.AudioEncoder.AAC)
                r.setAudioChannels(1)
                r.setAudioSamplingRate(44100)
                r.setAudioEncodingBitRate(if (he) 48000 else 64000)
                r.setOutputFile(file.path)
                r.prepare()
                r.start()
                rec = r
                startedAt = System.currentTimeMillis()
                ui.post(poll)
                return null
            } catch (e: Exception) {
                try { r.release() } catch (_: Exception) {}
                file.delete()
            }
        }
        return "לא ניתן להתחיל הקלטה. ייתכן שהמיקרופון בשימוש."
    }

    /** Stops and returns the length in seconds (0 if nothing usable was recorded). */
    fun stop(): Double {
        val r = rec ?: return 0.0
        ui.removeCallbacks(poll)
        val secs = seconds
        rec = null
        var ok = true
        try { r.stop() } catch (e: Exception) { ok = false }
        r.release()
        startedAt = 0
        if (!ok || secs < 0.5) { file.delete(); return 0.0 }
        return secs
    }

    companion object {
        const val MAX_SECONDS = 900.0
    }
}

/** Decodes a compressed take to mono 16-bit PCM in a temporary file, for analysis. */
object TakeDecoder {
    class Pcm(val file: File, val rate: Int)

    fun decode(input: File, out: File, progress: (Double) -> Unit): Pcm {
        val ex = MediaExtractor()
        ex.setDataSource(input.path)
        var track = -1
        for (i in 0 until ex.trackCount) {
            val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) { track = i; break }
        }
        require(track >= 0) { "no audio" }
        ex.selectTrack(track)
        val fmt = ex.getTrackFormat(track)
        val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
        var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(fmt, null, null, 0)
        codec.start()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        BufferedOutputStream(FileOutputStream(out), 1 shl 16).use { os ->
            var tmp = ByteArray(0)
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, n, ex.sampleTime, 0)
                            if (durUs > 0) progress((ex.sampleTime.toDouble() / durUs).coerceIn(0.0, 1.0))
                            ex.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    outIdx >= 0 -> {
                        val buf = codec.getOutputBuffer(outIdx)!!
                        if (info.size > 0) {
                            if (tmp.size < info.size) tmp = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.get(tmp, 0, info.size)
                            // Down-mix to mono, 16-bit little-endian
                            val frames = info.size / (2 * channels)
                            val mono = ByteArray(frames * 2)
                            for (f in 0 until frames) {
                                var sum = 0
                                for (c in 0 until channels) {
                                    val i = (f * channels + c) * 2
                                    sum += ((tmp[i + 1].toInt() shl 8) or (tmp[i].toInt() and 0xff)).toShort().toInt()
                                }
                                val v = sum / channels
                                mono[2 * f] = (v and 0xff).toByte()
                                mono[2 * f + 1] = ((v shr 8) and 0xff).toByte()
                            }
                            os.write(mono)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
        }
        codec.stop()
        codec.release()
        ex.release()
        return Pcm(out, rate)
    }
}

object Progressions {
    /**
     * Turns a whole-recording analysis into a short progression for a section: the chords in
     * order, and if the take repeats a pattern (a riff or a loop), just one round of it.
     */
    fun fromAnalysis(a: SongAnalysis, max: Int = 8): List<Chord> {
        val seq = ArrayList<Chord>()
        for (c in a.chords) if (c.end - c.start >= 0.6 && seq.lastOrNull() != c.chord) seq.add(c.chord)
        if (seq.size <= 2) return seq
        for (p in 2..minOf(max, seq.size / 2)) {
            var same = 0
            var n = 0
            for (i in p until seq.size) { n++; if (seq[i] == seq[i - p]) same++ }
            if (n > 0 && same.toDouble() / n >= 0.75) return seq.take(p)
        }
        return seq.take(max)
    }

    /**
     * Like [fromAnalysis], with how long each chord was played, in beats at [bpm]
     * (rounded to 1, 2, 3, 4, 6 or 8). Without a tempo every chord is one bar.
     */
    fun fromAnalysisTimed(a: SongAnalysis, bpm: Double, max: Int = 12): Pair<List<Chord>, List<Int>> {
        val beat = if (bpm > 0) 60.0 / bpm else 0.0
        val minLen = if (beat > 0) minOf(0.6, beat * 0.75) else 0.6
        val chords = ArrayList<Chord>()
        val secs = ArrayList<Double>()
        for (c in a.chords) {
            val d = c.end - c.start
            if (d < minLen) { if (secs.isNotEmpty()) secs[secs.size - 1] += d; continue }
            if (chords.lastOrNull() == c.chord) secs[secs.size - 1] += d else { chords.add(c.chord); secs.add(d) }
        }
        if (chords.isEmpty()) return chords to emptyList()
        fun quant(d: Double): Int {
            if (beat <= 0) return 4
            val b = d / beat
            return intArrayOf(1, 2, 3, 4, 6, 8).minByOrNull { kotlin.math.abs(kotlin.math.ln(b / it)) } ?: 4
        }
        var n = minOf(max, chords.size)
        if (chords.size > 2) {
            for (p in 2..minOf(max, chords.size / 2)) {
                var same = 0
                var cnt = 0
                for (i in p until chords.size) { cnt++; if (chords[i] == chords[i - p]) same++ }
                if (cnt > 0 && same.toDouble() / cnt >= 0.75) { n = p; break }
            }
        }
        // Average each chord's length over the repeats of the pattern (the first round may be cut)
        val beats = (0 until n).map { i ->
            val reps = (i until chords.size step n).filter { chords[it] == chords[i] }.map { secs[it] }
            val inner = if (reps.size > 2) reps.drop(1).dropLast(1) else reps
            quant(inner.average())
        }
        return chords.take(n) to beats
    }
}

/** Everything the app learns from a take: chords as played, and tempo with the beat grid. */
class TakeResult(val analysis: SongAnalysis, val tempo: Tempo?)

/**
 * Work on recorded takes: analyse them, and cut bar-aligned clips for "continue from here".
 * The decoded audio of the last few takes used is kept in the cache folder (not with the songs).
 */
object TakeAudio {
    private val rates = HashMap<String, Int>()

    private fun decoded(take: File, cacheDir: File, progress: (Double) -> Unit): TakeDecoder.Pcm {
        val key = take.parentFile?.name + "_" + take.name
        val f = File(cacheDir, "dec_$key.pcm")
        val r = rates[key]
        if (f.exists() && r != null && f.lastModified() >= take.lastModified()) return TakeDecoder.Pcm(f, r)
        // Keep at most a few decoded takes around
        (cacheDir.listFiles() ?: emptyArray()).filter { it.name.startsWith("dec_") }.sortedBy { it.lastModified() }
            .dropLast(2).forEach { it.delete() }
        val pcm = TakeDecoder.decode(take, f, progress)
        rates[key] = pcm.rate
        return pcm
    }

    fun analyze(take: File, cacheDir: File, allowOther: Boolean, progress: (Double) -> Unit): TakeResult {
        val pcm = decoded(take, cacheDir) { progress(it * 0.4) }
        val a = SongRecorder.analyzePcm(pcm.file, 0, pcm.rate, allowOther) { progress(0.4 + it * 0.5) }
        val t = TempoDetector.fromPcm(pcm.file, 0, pcm.rate, a.chords.map { it.start })
        progress(1.0)
        return TakeResult(a, t)
    }

    /** Samples between [start] and [end] seconds, at 44.1 kHz, with a short fade-out tail. */
    fun clip(take: File, cacheDir: File, start: Double, end: Double): FloatArray {
        val pcm = decoded(take, cacheDir) {}
        val rate = pcm.rate
        val tail = 0.15
        val from = (start * rate).toLong().coerceAtLeast(0)
        val count = ((end + tail - start) * rate).toInt().coerceAtLeast(1)
        val raw = FloatArray(count)
        java.io.RandomAccessFile(pcm.file, "r").use { r ->
            val bytes = ByteArray(count * 2)
            r.seek(from * 2)
            val got = r.read(bytes).coerceAtLeast(0)
            for (i in 0 until got / 2) raw[i] = ((bytes[2 * i + 1].toInt() shl 8) or (bytes[2 * i].toInt() and 0xff)).toShort() / 32768f
        }
        val x = if (rate == SynthMath.SR) raw else Continuation.resample(raw, rate, SynthMath.SR)
        // Fade out over the tail, so the recording hands over to the idea smoothly
        val fadeStart = ((end - start) * SynthMath.SR).toInt()
        for (i in fadeStart until x.size) x[i] *= (1f - (i - fadeStart).toFloat() / (x.size - fadeStart)).coerceAtLeast(0f)
        return x
    }
}

/** Builds "the end of your recording, then the idea", aligned on the bar. Plain math, testable. */
object Continuation {
    /**
     * The tempo to use: the song's tempo if it is the take's tempo doubled or halved (the user
     * pressed x2 or ÷2), otherwise the take's own; the continuation must follow the recording.
     */
    fun effectiveBpm(takeBpm: Double, songBpm: Double): Double {
        if (takeBpm <= 0) return songBpm
        val r = Math.log(songBpm / takeBpm) / Math.log(2.0)
        val k = Math.round(r)
        return if (Math.abs(r - k) < 0.1) takeBpm * Math.pow(2.0, k.toDouble()) else takeBpm
    }

    /** Clip of the last [bars] whole bars: (start, end) in seconds; end is a bar line. */
    fun window(duration: Double, bpm: Double, firstBeat: Double, chordStarts: List<Double>, bars: Int = 2): Pair<Double, Double> {
        val beat = 60.0 / bpm
        val bar = 4 * beat
        val down = TempoDetector.firstDownbeat(Tempo(bpm, firstBeat, 1.0), chordStarts)
        var end = down + Math.floor((duration - 0.05 - down) / bar) * bar
        if (end < bar || end > duration) end = duration
        val start = (end - bars * bar).coerceAtLeast(0.0)
        return start to end
    }

    /** Mixes the clip and [rounds] of the idea; the idea's first beat lands on the clip's end. */
    fun mix(clip: FloatArray, clipEndSamples: Int, ideaLoop: FloatArray, rounds: Int = 2, ideaLead: Int = (0.012 * SynthMath.SR).toInt()): FloatArray {
        val ideaStart = (clipEndSamples - ideaLead).coerceAtLeast(0)
        val out = FloatArray(ideaStart + ideaLoop.size * rounds + SynthMath.SR / 2)
        // Match loudness: recording and idea at a similar level
        fun rms(x: FloatArray, n: Int = x.size): Double { var s = 0.0; for (i in 0 until n) s += x[i] * x[i]; return Math.sqrt(s / n.coerceAtLeast(1)) }
        val gClip = (0.18 / rms(clip, clipEndSamples.coerceIn(1, clip.size)).coerceAtLeast(1e-4)).coerceAtMost(8.0)
        val gIdea = 0.18 / rms(ideaLoop).coerceAtLeast(1e-4)
        for (i in clip.indices) if (i < out.size) out[i] += (clip[i] * gClip).toFloat()
        for (r in 0 until rounds) for (i in ideaLoop.indices) {
            val o = ideaStart + r * ideaLoop.size + i
            if (o < out.size) out[o] += (ideaLoop[i] * gIdea).toFloat()
        }
        var peak = 0f
        for (v in out) if (Math.abs(v) > peak) peak = Math.abs(v)
        if (peak > 0.95f) { val g = 0.95f / peak; for (i in out.indices) out[i] *= g }
        return out
    }

    fun resample(x: FloatArray, from: Int, to: Int): FloatArray {
        val n = (x.size.toLong() * to / from).toInt()
        val out = FloatArray(n)
        val step = from.toDouble() / to
        for (i in 0 until n) {
            val p = i * step
            val j = p.toInt()
            val f = (p - j).toFloat()
            out[i] = if (j + 1 < x.size) x[j] * (1 - f) + x[j + 1] * f else x[minOf(j, x.size - 1)]
        }
        return out
    }
}
