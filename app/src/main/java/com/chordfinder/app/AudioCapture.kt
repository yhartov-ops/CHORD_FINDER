package com.chordfinder.app

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder

/**
 * Reads the microphone on a background thread. Every [HOP] samples (about 46 ms) it calls
 * [onWindow] on that thread with the latest [SIZE] samples. The array is reused, so the
 * callback must finish with it before returning.
 */
class AudioCapture(
    private val onWindow: (FloatArray) -> Unit,
    private val onError: (String) -> Unit
) {
    @Volatile
    private var running = false
    private var thread: Thread? = null

    val isRunning: Boolean get() = running

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        thread = Thread({
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                running = false
                onError("המיקרופון לא תומך בפורמט ההקלטה")
                return@Thread
            }
            val recorder = try {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, SIZE * 2)
                )
            } catch (e: Exception) {
                running = false
                onError("לא ניתן לפתוח את המיקרופון")
                return@Thread
            }
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                running = false
                onError("המיקרופון תפוס על ידי אפליקציה אחרת")
                return@Thread
            }

            val window = FloatArray(SIZE)
            val buf = ShortArray(HOP)
            var filled = 0
            recorder.startRecording()
            try {
                while (running) {
                    var read = 0
                    while (read < HOP && running) {
                        val n = recorder.read(buf, read, HOP - read)
                        if (n <= 0) break
                        read += n
                    }
                    if (read < HOP) { Thread.sleep(20); continue }
                    System.arraycopy(window, HOP, window, 0, SIZE - HOP)
                    for (i in 0 until HOP) window[SIZE - HOP + i] = buf[i] / 32768f
                    filled = minOf(SIZE, filled + HOP)
                    if (filled < SIZE) continue
                    onWindow(window)
                }
            } finally {
                try { recorder.stop() } catch (_: Exception) {}
                recorder.release()
            }
        }, "audio-capture")
        thread?.start()
    }

    fun stop() {
        running = false
        thread?.join(500)
        thread = null
    }

    companion object {
        const val SAMPLE_RATE = 44100
        const val SIZE = 8192
        const val HOP = 2048
    }
}
