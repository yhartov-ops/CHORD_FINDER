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
}
