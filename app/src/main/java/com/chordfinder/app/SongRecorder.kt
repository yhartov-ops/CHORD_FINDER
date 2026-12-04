package com.chordfinder.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Records the microphone into a single temporary WAV file in the app's cache.
 * Only one recording exists at a time; it is deleted on a new recording, on request,
 * and whenever the app starts, so songs never pile up on the phone.
 */
class SongRecorder(
    private val file: File,
    private val onProgress: (seconds: Double, level: Float) -> Unit,
    private val onDone: (ok: Boolean, error: String?) -> Unit
) {
    @Volatile
    private var running = false
    private var thread: Thread? = null
    val isRecording: Boolean get() = running

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        thread = Thread({
            val minBuf = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = try {
                AudioRecord(MediaRecorder.AudioSource.MIC, SR, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, 16384))
            } catch (e: Exception) {
                running = false
                onDone(false, "לא ניתן לפתוח את המיקרופון")
                return@Thread
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                running = false
                onDone(false, "המיקרופון תפוס על ידי אפליקציה אחרת")
                return@Thread
            }
            var samples = 0L
            var ok = true
            try {
                BufferedOutputStream(FileOutputStream(file), 1 shl 16).use { out ->
                    out.write(ByteArray(44)) // header is written at the end
                    val buf = ShortArray(4410)
                    val bytes = ByteArray(buf.size * 2)
                    rec.startRecording()
                    while (running && samples < MAX_SECONDS * SR) {
                        val n = rec.read(buf, 0, buf.size)
                        if (n <= 0) { Thread.sleep(10); continue }
                        var sum = 0.0
                        for (i in 0 until n) {
                            val v = buf[i].toInt()
                            bytes[2 * i] = (v and 0xff).toByte()
                            bytes[2 * i + 1] = ((v shr 8) and 0xff).toByte()
                            sum += v.toDouble() * v
                        }
                        out.write(bytes, 0, n * 2)
                        samples += n
                        val db = 20 * log10(sqrt(sum / n) / 32768.0 + 1e-9)
                        onProgress(samples.toDouble() / SR, ((db + 60) / 50).toFloat().coerceIn(0f, 1f))
                    }
                }
                writeHeader(file, samples)
            } catch (e: Exception) {
                ok = false
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
                running = false
            }
            onDone(ok && samples > SR * 3, when {
                !ok -> "שגיאה בשמירת ההקלטה"
                samples <= SR * 3 -> "ההקלטה קצרה מדי. כדאי להקליט לפחות 20 שניות."
                else -> null
            })
        }, "song-recorder")
        thread?.start()
    }

    fun stop() {
        running = false
    }

    private fun writeHeader(f: File, samples: Long) {
        val dataLen = samples * 2
        RandomAccessFile(f, "rw").use { r ->
            fun i32(v: Long) { r.write((v and 0xff).toInt()); r.write(((v shr 8) and 0xff).toInt()); r.write(((v shr 16) and 0xff).toInt()); r.write(((v shr 24) and 0xff).toInt()) }
            fun i16(v: Int) { r.write(v and 0xff); r.write((v shr 8) and 0xff) }
            r.seek(0)
            r.writeBytes("RIFF"); i32(36 + dataLen); r.writeBytes("WAVE")
            r.writeBytes("fmt "); i32(16); i16(1); i16(1); i32(SR.toLong()); i32(SR * 2L); i16(2); i16(16)
            r.writeBytes("data"); i32(dataLen)
        }
    }

    companion object {
        const val SR = 44100
        const val MAX_SECONDS = 600

        fun tempFile(context: Context) = File(context.cacheDir, "recording.wav")

        /** Removes the temporary recording (if any). */
        fun deleteTemp(context: Context) {
            tempFile(context).delete()
        }

        /**
         * Reads the WAV file twice: first to measure the recording's tuning, then to build the
         * analysis frames with that tuning. Uses little memory, even for a long song.
         */
        fun analyze(file: File, allowOtherScales: Boolean, progress: (Double) -> Unit): SongAnalysis =
            analyzePcm(file, 44, SR, allowOtherScales, progress)

        /** Mono 16-bit little-endian PCM after [header] bytes, at [rate] Hz. */
        fun analyzePcm(file: File, header: Int, rate: Int, allowOtherScales: Boolean, progress: (Double) -> Unit): SongAnalysis {
            val total = ((file.length() - header) / 2).coerceAtLeast(1)
            val size = AudioCapture.SIZE
            val hop = AudioCapture.HOP

            fun pass(ex: ChromaExtractor, every: Int, from: Double, span: Double, sink: ((Frame) -> Unit)?) {
                DataInputStream(BufferedInputStream(FileInputStream(file), 1 shl 16)).use { input ->
                    input.skipBytes(header)
                    val window = FloatArray(size)
                    var filled = 0
                    var read = 0L
                    var k = 0
                    val block = ByteArray(hop * 2)
                    while (true) {
                        try { input.readFully(block) } catch (e: EOFException) { break }
                        System.arraycopy(window, hop, window, 0, size - hop)
                        for (i in 0 until hop) {
                            val lo = block[2 * i].toInt() and 0xff
                            val hi = block[2 * i + 1].toInt()
                            window[size - hop + i] = ((hi shl 8) or lo).toShort() / 32768f
                        }
                        read += hop
                        filled = minOf(size, filled + hop)
                        if (filled < size) continue
                        if (k++ % every == 0) {
                            val f = ex.process(window)
                            sink?.invoke(f)
                        }
                        if (k % 200 == 0) progress(from + span * read / total)
                    }
                }
            }

            val probe = ChromaExtractor(rate, size)
            pass(probe, 4, 0.0, 0.25, null)
            val tuning = probe.overallTuning()
            val ex = ChromaExtractor(rate, size)
            ex.fixedTuning = tuning
            val frames = ArrayList<Frame>()
            pass(ex, 1, 0.25, 0.65) { frames.add(it) }
            progress(0.92)
            val result = SongAnalyzer.analyze(frames, hop.toDouble() / rate, size.toDouble() / rate,
                Math.round(tuning * 100).toInt(), allowOtherScales)
            progress(1.0)
            return result
        }
    }
}

/** Saved chord sheets: a few kilobytes of text each, never audio. */
class SheetStore(context: Context) {
    private val dir = File(context.filesDir, "sheets").apply { mkdirs() }

    class Sheet(val file: File, val name: String, val created: Long, val analysis: SongAnalysis)

    fun list(): List<Sheet> = (dir.listFiles() ?: emptyArray())
        .filter { it.name.endsWith(".txt") }
        .mapNotNull { load(it) }
        .sortedByDescending { it.created }

    fun save(name: String, a: SongAnalysis): Sheet {
        val created = System.currentTimeMillis()
        val f = File(dir, "$created.txt")
        f.writeText(clean(name) + "\n" + a.serialize())
        return Sheet(f, clean(name), created, a)
    }

    fun rename(s: Sheet, name: String) {
        s.file.writeText(clean(name) + "\n" + s.analysis.serialize())
    }

    fun delete(s: Sheet) {
        s.file.delete()
    }

    /** All sheets in one text file, for backing up to Drive, WhatsApp, email or the phone. */
    fun exportAll(): String = buildString {
        append(BACKUP_HEADER).append('\n')
        for (sh in list()) {
            append(SEP).append(sh.created).append('\n')
            append(sh.name).append('\n')
            append(sh.analysis.serialize().trim()).append('\n')
        }
    }

    /** Adds the sheets from a backup. Sheets already here are skipped. Returns (added, skipped), or null if the file isn't a backup. */
    fun importAll(text: String): Pair<Int, Int>? {
        if (!text.trimStart().startsWith(BACKUP_HEADER)) return null
        var added = 0
        var skipped = 0
        val existing = list()
        for (part in text.split(SEP).drop(1)) {
            val lines = part.trim('\n', '\r').lines()
            if (lines.size < 3) continue
            val created = lines[0].trim().toLongOrNull() ?: continue
            val name = lines[1].trim()
            val body = lines.drop(2).joinToString("\n")
            val a = SongAnalysis.parse(body) ?: continue
            if (existing.any { it.created == created || (it.name == name && it.analysis.serialize() == a.serialize()) }) { skipped++; continue }
            var f = File(dir, "$created.txt")
            var c = created
            while (f.exists()) { c++; f = File(dir, "$c.txt") }
            f.writeText(clean(name) + "\n" + a.serialize())
            added++
        }
        return added to skipped
    }

    /** Readable chord chart for sharing. */
    fun readable(sh: Sheet): String = buildString {
        val a = sh.analysis
        val sp = a.mainKey?.spelling ?: Spelling.NEUTRAL
        append(sh.name).append('\n')
        a.mainKey?.let { append("סולם: ").append(it.name()).append('\n') }
        append("אקורדים: ").append(a.chordSummary().joinToString("  ") { it.first.name(sp) }).append("\n\n")
        a.chords.chunked(4).forEach { row ->
            append("\u200E")
            append(row.joinToString("   ") { "%d:%02d %s".format(it.start.toInt() / 60, it.start.toInt() % 60, it.chord.name(sp)) })
            append('\n')
        }
        append("\n— מזהה אקורדים")
    }

    private fun load(f: File): Sheet? = try {
        val text = f.readText()
        val nl = text.indexOf('\n')
        val name = text.substring(0, nl)
        val a = SongAnalysis.parse(text.substring(nl + 1))
        val created = f.name.removeSuffix(".txt").toLongOrNull() ?: f.lastModified()
        if (a == null) null else Sheet(f, name, created, a)
    } catch (e: Exception) {
        null
    }

    private fun clean(s: String) = s.replace('\n', ' ').trim().ifEmpty { "שיר ללא שם" }.take(80)

    companion object {
        const val BACKUP_HEADER = "ChordFinder backup v1"
        const val SEP = "#### SHEET "
    }
}
