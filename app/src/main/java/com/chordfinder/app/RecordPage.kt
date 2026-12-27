package com.chordfinder.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Simple horizontal level meter. */
private class LevelBar(context: Activity) : View(context) {
    var level = 0f
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(c: Canvas) {
        val r = height / 2f
        p.color = Palette.SURFACE_2
        c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, p)
        p.color = Palette.AMBER
        c.drawRoundRect(0f, 0f, width * level, height.toFloat(), r, r, p)
    }
}

/**
 * Record a song, analyse it as a whole, then play along with the chords.
 * The audio lives in one temporary file; only the chord sheet can be kept.
 */
class RecordPage(
    private val act: Activity,
    private val requestMic: (onGranted: () -> Unit) -> Unit,
    private val releaseMic: () -> Unit,
    private val keepScreenOn: (Boolean) -> Unit,
    private val showChord: (Chord, Spelling) -> Unit,
    private val allowOtherScales: () -> Boolean,
    private val makeDialog: () -> AlertDialog.Builder,
    /** Which engine analyses a whole song (Engines.CHORDFINDER or Engines.TUNEBOX). */
    private val engine: () -> String = { Engines.CHORDFINDER }
) {
    val view = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }

    private val store = SheetStore(act)
    private val ui = Handler(Looper.getMainLooper())
    private var recorder: SongRecorder? = null
    private var player: MediaPlayer? = null
    private var analysis: SongAnalysis? = null
    private var sheetName: String? = null
    private var savedSheet: SheetStore.Sheet? = null
    private var hasAudio = false
    private var analyzing = false

    private val recButton: Button
    private val recTime: TextView
    private val level: LevelBar
    private val recHint: TextView
    private val progressPanel: LinearLayout
    private val progressBar: ProgressBar
    private val progressText: TextView
    private val resultPanel: LinearLayout
    private val titleText: TextView
    private val keyText: TextView
    private val playerBox: LinearLayout
    private val playButton: Button
    private val seek: SeekBar
    private val posText: TextView
    private val nowText: TextView
    private val nextText: TextView
    private val summaryBox: LinearLayout
    private val timelineBox: LinearLayout
    private val saveButton: Button
    private val deleteAudioButton: Button
    private val savedBox: LinearLayout
    private val searchInput: EditText
    private var query = ""
    private val timelineChips = ArrayList<TextView>()
    private var highlighted = -1

    private fun dp(v: Int) = (v * act.resources.displayMetrics.density + 0.5f).toInt()
    private fun rounded(color: Int, r: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }
    private fun text(s: String, sp: Float, color: Int) = TextView(act).apply {
        text = s; setTextSize(TypedValue.COMPLEX_UNIT_SP, sp); setTextColor(color)
    }
    private fun button(label: String, onClick: () -> Unit) = Button(act).apply {
        text = label; isAllCaps = false; setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(Palette.TEXT); background = rounded(Palette.SURFACE_2, 28); stateListAnimator = null
        setPadding(dp(6), 0, dp(6), 0)
        setOnClickListener { onClick() }
    }
    private fun panel() = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(16))
        background = rounded(Palette.SURFACE, 18)
    }
    private fun lp(top: Int = 14) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }
    private fun fmt(t: Double): String { val s = t.toInt().coerceAtLeast(0); return "%d:%02d".format(s / 60, s % 60) }

    init {
        // Recording
        val rec = panel()
        rec.addView(text("הקלטת שיר וניתוח מלא", 13f, Palette.MUTED))
        recButton = button("●  התחל הקלטה") { toggleRecording() }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f); typeface = Typeface.DEFAULT_BOLD
        }
        rec.addView(recButton, LinearLayout.LayoutParams(MATCH_PARENT, dp(56)).apply { topMargin = dp(10) })
        recTime = text("", 15f, Palette.TEXT).apply { gravity = Gravity.CENTER; textDirection = View.TEXT_DIRECTION_LTR }
        rec.addView(recTime, lp(8))
        level = LevelBar(act)
        rec.addView(level, LinearLayout.LayoutParams(MATCH_PARENT, dp(8)).apply { topMargin = dp(6) })
        recHint = text("השמע את השיר ליד הטלפון ועצור בסוף. ניתוח של שיר שלם מדויק יותר מהאזנה חיה, " +
            "כי הוא רואה גם מה בא אחרי. ההקלטה נשמרת זמנית בלבד ונמחקת אוטומטית; אפשר לשמור את דף האקורדים.",
            13f, Palette.MUTED)
        rec.addView(recHint, lp(10))
        rec.addView(button("📂  בחר שיר מהטלפון") { pickSong() }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f) },
            LinearLayout.LayoutParams(MATCH_PARENT, dp(52)).apply { topMargin = dp(12) })
        rec.addView(text("ניתוח של קובץ שמע (MP3, M4A, WAV, FLAC…) מדויק יותר מהקלטה, כי אין רעשי חדר. הקובץ עצמו לא משתנה; עותק זמני נמחק אוטומטית.", 13f, Palette.MUTED), lp(6))
        view.addView(rec)

        // Progress
        progressPanel = panel().apply { visibility = View.GONE }
        progressText = text("מנתח…", 15f, Palette.TEXT)
        progressPanel.addView(progressText)
        progressBar = ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        progressPanel.addView(progressBar, lp(8))
        view.addView(progressPanel, lp())

        // Results
        resultPanel = panel().apply { visibility = View.GONE }
        titleText = text("", 22f, Palette.TEXT).apply { typeface = Typeface.DEFAULT_BOLD }
        resultPanel.addView(titleText)
        keyText = text("", 15f, Palette.MUTED)
        resultPanel.addView(keyText, lp(4))

        playerBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        nowText = TextView(act).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 72f)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            setTextColor(Palette.AMBER)
            textDirection = View.TEXT_DIRECTION_LTR
            text = "—"
        }
        playerBox.addView(nowText, lp(10))
        nextText = text("", 15f, Palette.MUTED).apply { gravity = Gravity.CENTER }
        playerBox.addView(nextText)
        val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_LTR }
        playButton = button("▶") { togglePlay() }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f) }
        row.addView(playButton, LinearLayout.LayoutParams(dp(56), dp(44)))
        seek = SeekBar(act)
        row.addView(seek, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        posText = text("0:00", 13f, Palette.MUTED)
        row.addView(posText)
        playerBox.addView(row, lp(8))
        resultPanel.addView(playerBox)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) player?.seekTo(p)
                tick()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        resultPanel.addView(text("האקורדים בשיר · הקש לתרשים", 13f, Palette.MUTED), lp(16))
        summaryBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        resultPanel.addView(summaryBox, lp(8))
        resultPanel.addView(text("לאורך השיר · הקש כדי לקפוץ לנקודה", 13f, Palette.MUTED), lp(16))
        timelineBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        resultPanel.addView(timelineBox, lp(8))

        val actions = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        saveButton = button("שמור דף אקורדים") { saveSheet() }.apply {
            background = rounded(Palette.AMBER, 28); setTextColor(Palette.BG); typeface = Typeface.DEFAULT_BOLD
        }
        actions.addView(saveButton, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) })
        deleteAudioButton = button("מחק הקלטה") { deleteAudio(true) }
        actions.addView(deleteAudioButton, LinearLayout.LayoutParams(0, dp(44), 1f))
        resultPanel.addView(actions, lp(16))
        view.addView(resultPanel, lp())

        // Saved sheets
        val saved = panel()
        saved.addView(text("דפי אקורדים שמורים", 13f, Palette.MUTED))
        searchInput = EditText(act).apply {
            hint = "🔍  חיפוש לפי שם, סולם או אקורד"
            setHintTextColor(Palette.MUTED)
            setTextColor(Palette.TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setSingleLine(true)
            background = rounded(Palette.SURFACE_2, 12)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: Editable?) { query = e?.toString()?.trim() ?: ""; refreshSaved() }
            })
        }
        saved.addView(searchInput, LinearLayout.LayoutParams(MATCH_PARENT, dp(46)).apply { topMargin = dp(8) })
        val backupRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        backupRow.addView(button("גיבוי") { backup() }, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) })
        backupRow.addView(button("שחזור מגיבוי") { restore() }, LinearLayout.LayoutParams(0, dp(40), 1f))
        saved.addView(backupRow, lp(8))
        savedBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        saved.addView(savedBox, lp(8))
        view.addView(saved, lp())

        updateRecButton()
        refreshSaved()
    }

    // ---------- Recording ----------

    private fun toggleRecording() {
        val r = recorder
        if (r != null && r.isRecording) {
            r.stop()
            return
        }
        if (analyzing) return
        requestMic { startRecording() }
    }

    private fun startRecording() {
        releaseMic()
        stopPlayer()
        deleteAudio(false)
        resultPanel.visibility = View.GONE
        analysis = null
        savedSheet = null
        sheetName = null
        val file = SongRecorder.tempFile(act)
        recorder = SongRecorder(file,
            onProgress = { s, lv -> ui.post { recTime.text = "${fmt(s)} / ${fmt(SongRecorder.MAX_SECONDS.toDouble())}"; level.level = lv } },
            onDone = { ok, err -> ui.post { recordingFinished(ok, err) } })
        recorder?.start()
        keepScreenOn(true)
        updateRecButton()
    }

    private fun recordingFinished(ok: Boolean, err: String?) {
        keepScreenOn(false)
        level.level = 0f
        updateRecButton()
        if (!ok) {
            SongRecorder.deleteTemp(act)
            Toast.makeText(act, err ?: "ההקלטה נכשלה", Toast.LENGTH_LONG).show()
            return
        }
        runAnalysis()
    }

    private fun updateRecButton() {
        val on = recorder?.isRecording == true
        recButton.text = if (on) "■  עצור ונתח" else "●  התחל הקלטה"
        recButton.background = rounded(if (on) Palette.SURFACE_2 else Palette.AMBER, 28)
        recButton.setTextColor(if (on) Palette.TEXT else Palette.BG)
        if (!on && !analyzing) recTime.text = ""
    }

    val isBusy: Boolean get() = recorder?.isRecording == true

    /** Called when the page is hidden or the app goes to the background. */
    fun pause() {
        if (recorder?.isRecording == true) recorder?.stop()
        player?.let { if (it.isPlaying) it.pause() }
        updatePlayButton()
    }

    // ---------- Analysis ----------

    private fun runAnalysis() {
        val file = SongRecorder.tempFile(act)
        if (!file.exists()) return
        analyzing = true
        progressPanel.visibility = View.VISIBLE
        progressBar.progress = 0
        progressText.text = "מנתח את השיר…"
        resultPanel.visibility = View.GONE
        val other = allowOtherScales()
        Thread {
            val a = try {
                Engines.analyze(engine(), file, 44, SongRecorder.SR, other) { p -> ui.post { progressBar.progress = (p * 100).toInt(); progressText.text = "מנתח את השיר… ${(p * 100).toInt()}%" } }
            } catch (e: Exception) { null }
            ui.post {
                analyzing = false
                progressPanel.visibility = View.GONE
                if (a == null || a.chords.isEmpty()) {
                    Toast.makeText(act, "לא נמצאו אקורדים בהקלטה. נסה להקליט קרוב יותר לרמקול.", Toast.LENGTH_LONG).show()
                    return@post
                }
                hasAudio = true
                savedSheet = null
                sheetName = null
                show(a)
                preparePlayer(file)
            }
        }.start()
    }

    // ---------- A song file from the phone ----------

    private fun pickedFiles() = (act.cacheDir.listFiles() ?: emptyArray()).filter { it.name.startsWith("picked.") || it.name == "picked_pcm.raw" }

    private fun pickSong() {
        if (analyzing || recorder?.isRecording == true) return
        act.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
        }, REQ_PICK)
    }

    private fun songPicked(uri: Uri) {
        stopPlayer()
        deleteAudio(false)
        resultPanel.visibility = View.GONE
        analysis = null
        savedSheet = null
        // The file's name (without the extension) becomes the sheet's name
        var name = "שיר"
        try {
            act.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0) ?: name
            }
        } catch (_: Exception) {}
        val ext = name.substringAfterLast('.', "").lowercase().takeIf { it.length in 2..5 } ?: "audio"
        sheetName = name.substringBeforeLast('.').ifBlank { name }
        val audio = java.io.File(act.cacheDir, "picked.$ext")
        val pcm = java.io.File(act.cacheDir, "picked_pcm.raw")
        analyzing = true
        progressPanel.visibility = View.VISIBLE
        progressBar.progress = 0
        progressText.text = "טוען את השיר…"
        val other = allowOtherScales()
        val eng = engine()
        Thread {
            var err: String? = null
            val a = try {
                act.contentResolver.openInputStream(uri)?.use { input -> audio.outputStream().use { input.copyTo(it) } }
                    ?: throw IllegalStateException("open")
                val dec = TakeDecoder.decode(audio, pcm) { p -> ui.post { progressBar.progress = (p * 40).toInt(); progressText.text = "מפענח את הקובץ… ${(p * 100).toInt()}%" } }
                if (pcm.length() / 2 > dec.rate.toLong() * 20 * 60) { err = "השיר ארוך מ-20 דקות"; null }
                else Engines.analyze(eng, dec.file, 0, dec.rate, other) { p ->
                    ui.post { progressBar.progress = 40 + (p * 60).toInt(); progressText.text = "מנתח את השיר… ${(p * 100).toInt()}%" }
                }
            } catch (e: Exception) { err = "לא הצלחתי לקרוא את הקובץ"; null }
            pcm.delete()
            ui.post {
                analyzing = false
                progressPanel.visibility = View.GONE
                if (a == null || a.chords.isEmpty()) {
                    audio.delete()
                    Toast.makeText(act, err ?: "לא נמצאו אקורדים בשיר", Toast.LENGTH_LONG).show()
                    return@post
                }
                hasAudio = true
                show(a)
                preparePlayer(audio)
            }
        }.start()
    }

    // ---------- Results ----------

    private fun show(a: SongAnalysis) {
        analysis = a
        resultPanel.visibility = View.VISIBLE
        val sp = a.mainKey?.spelling ?: Spelling.NEUTRAL
        titleText.text = sheetName ?: "הקלטה חדשה · ${fmt(a.duration)}"
        keyText.text = buildString {
            append("סולם: ").append(a.mainKey?.name() ?: "לא זוהה")
            val other = a.otherKeys
            if (other.isNotEmpty()) {
                append("\nבחלק מהשיר: ")
                append(other.joinToString("  ·  ") { "${it.key.name()} (${fmt(it.start)}–${fmt(it.end)})" })
            }
            if (a.tuningCents != 0) append("\nההקלטה מכוונת ${if (a.tuningCents > 0) "+" else ""}${a.tuningCents} סנט מהכיוון הסטנדרטי (תוקן בניתוח)")
        }

        // Chords used, most-used first
        summaryBox.removeAllViews()
        val used = a.chordSummary().filter { it.second >= 1.5 }.map { it.first }
        addChipRows(summaryBox, used.map { c -> Triple(c.name(sp), a.mainKey?.numeralOf(c) ?: "", { showChord(c, sp) }) }, null)

        // Timeline
        timelineBox.removeAllViews()
        timelineChips.clear()
        highlighted = -1
        addChipRows(timelineBox, a.chords.mapIndexed { i, cs ->
            Triple(cs.chord.name(sp), fmt(cs.start), {
                if (hasAudio && player != null) {
                    player?.seekTo((cs.start * 1000).toInt())
                    tick()
                } else showChord(cs.chord, sp)
            })
        }, timelineChips)

        playerBox.visibility = if (hasAudio) View.VISIBLE else View.GONE
        deleteAudioButton.visibility = if (hasAudio) View.VISIBLE else View.GONE
        saveButton.text = if (savedSheet != null) "שנה שם" else "שמור דף אקורדים"
        nowText.text = "—"
        nextText.text = ""
    }

    private fun addChipRows(box: LinearLayout, items: List<Triple<String, String, () -> Unit>>, collect: MutableList<TextView>?) {
        var row: LinearLayout? = null
        items.forEachIndexed { i, (main, sub, click) ->
            if (i % 4 == 0) {
                row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; layoutDirection = View.LAYOUT_DIRECTION_LTR }
                box.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
            }
            val chip = TextView(act).apply {
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(8), dp(2), dp(8))
                text = if (sub.isEmpty()) main else "$main\n$sub"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Palette.TEXT)
                background = rounded(Palette.SURFACE_2, 12)
                setOnClickListener { click() }
            }
            collect?.add(chip)
            row!!.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        val rem = items.size % 4
        if (rem != 0) repeat(4 - rem) { row!!.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(3); marginEnd = dp(3) }) }
    }

    // ---------- Playback ----------

    private fun preparePlayer(file: java.io.File) {
        stopPlayer()
        try {
            val mp = MediaPlayer()
            mp.setDataSource(file.path)
            mp.prepare()
            mp.setOnCompletionListener { updatePlayButton(); tick() }
            player = mp
            seek.max = mp.duration
            seek.progress = 0
        } catch (e: Exception) {
            player = null
            hasAudio = false
            playerBox.visibility = View.GONE
        }
        updatePlayButton()
    }

    private fun togglePlay() {
        val mp = player ?: return
        if (mp.isPlaying) mp.pause() else { releaseMic(); mp.start(); ui.post(ticker) }
        updatePlayButton()
    }

    private fun updatePlayButton() {
        playButton.text = if (player?.isPlaying == true) "❚❚" else "▶"
    }

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            if (player?.isPlaying == true) ui.postDelayed(this, 40)
        }
    }

    private fun tick() {
        val mp = player ?: return
        val a = analysis ?: return
        val t = mp.currentPosition / 1000.0
        seek.progress = mp.currentPosition
        posText.text = fmt(t)
        val sp = a.mainKey?.spelling ?: Spelling.NEUTRAL
        val i = a.chordAt(t)
        nowText.text = if (i >= 0) a.chords[i].chord.name(sp) else "—"
        val next = if (i >= 0) a.chords.getOrNull(i + 1) else a.chords.firstOrNull { it.start > t }
        nextText.text = if (next != null) "הבא: ${next.chord.name(sp)}  (בעוד ${"%.1f".format(next.start - t)} ש׳)" else ""
        if (i != highlighted) {
            timelineChips.getOrNull(highlighted)?.apply { background = rounded(Palette.SURFACE_2, 12); setTextColor(Palette.TEXT) }
            timelineChips.getOrNull(i)?.apply { background = rounded(Palette.AMBER, 12); setTextColor(Palette.BG) }
            highlighted = i
            if (mp.isPlaying) timelineChips.getOrNull(i)?.let { keepOnScreen(it) }
        }
    }

    private fun stopPlayer() {
        ui.removeCallbacks(ticker)
        player?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
        player = null
    }

    private fun deleteAudio(userAsked: Boolean) {
        stopPlayer()
        SongRecorder.deleteTemp(act)
        for (f in pickedFiles()) f.delete()
        hasAudio = false
        if (userAsked) {
            Toast.makeText(act, "ההקלטה נמחקה" + if (savedSheet != null) ". דף האקורדים נשאר שמור." else "", Toast.LENGTH_SHORT).show()
            analysis?.let { show(it) }
        }
    }

    // ---------- Saved sheets ----------

    private fun saveSheet() {
        val a = analysis ?: return
        val input = EditText(act).apply {
            hint = "שם השיר"
            setText(sheetName ?: "")
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        makeDialog()
            .setTitle(if (savedSheet == null) "שמירת דף אקורדים" else "שינוי שם")
            .setView(input)
            .setPositiveButton("שמור") { _, _ ->
                val name = input.text.toString()
                val s = savedSheet
                savedSheet = if (s == null) store.save(name, a) else { store.rename(s, name); store.list().firstOrNull { it.file == s.file } }
                sheetName = savedSheet?.name
                titleText.text = sheetName
                saveButton.text = "שנה שם"
                refreshSaved()
                Toast.makeText(act, "נשמר: $sheetName", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("ביטול", null)
            .show()
    }

    private fun refreshSaved() {
        savedBox.removeAllViews()
        val all = store.list()
        if (all.isEmpty()) {
            savedBox.addView(text("עדיין אין דפים שמורים. אחרי ניתוח, לחץ \"שמור דף אקורדים\".", 14f, Palette.MUTED))
            return
        }
        val list = if (query.isEmpty()) all else all.filter { matches(it, query) }
        savedBox.addView(text(if (query.isEmpty()) "${all.size} שירים" else "נמצאו ${list.size} מתוך ${all.size}", 12f, Palette.MUTED),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
        val df = SimpleDateFormat("d/M/yy", Locale.getDefault())
        for (s in list) {
            val sp = s.analysis.mainKey?.spelling ?: Spelling.NEUTRAL
            val top = s.analysis.chordSummary().take(5).joinToString("  ") { it.first.name(sp) }
            val row = LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = rounded(Palette.SURFACE_2, 12)
                setOnClickListener { openSheet(s) }
                setOnLongClickListener { sheetMenu(s); true }
            }
            row.addView(text(s.name, 17f, Palette.TEXT).apply { typeface = Typeface.DEFAULT_BOLD })
            row.addView(text("${s.analysis.mainKey?.name() ?: ""}  ·  ${df.format(Date(s.created))}", 13f, Palette.MUTED))
            row.addView(text(top, 14f, Palette.TEXT).apply { textDirection = View.TEXT_DIRECTION_LTR; gravity = Gravity.START })
            savedBox.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        }
        savedBox.addView(text("לחיצה ארוכה על דף: שינוי שם, שיתוף או מחיקה", 12f, Palette.MUTED))
    }

    /** Search by name (any part, any case), by key ("D מינור", "Dm") or by a chord in the song ("Bb", "F#m"). */
    private fun matches(sh: SheetStore.Sheet, q: String): Boolean {
        val ql = q.lowercase()
        if (sh.name.lowercase().contains(ql)) return true
        val key = sh.analysis.mainKey
        if (key != null && (key.name().lowercase().contains(ql) || (key.spelling.name(key.tonic) + if (key.type == ScaleType.MINOR) "m" else "").equals(q, ignoreCase = true))) return true
        val c = ChordParser.parse(q) ?: return false
        return sh.analysis.chords.any { it.chord.root == c.root && it.chord.quality == c.quality }
    }

    // ---------- Backup ----------

    private fun backup() {
        if (store.list().isEmpty()) {
            Toast.makeText(act, "אין עדיין דפים לגבות", Toast.LENGTH_SHORT).show()
            return
        }
        makeDialog()
            .setTitle("גיבוי דפי האקורדים")
            .setItems(arrayOf("שמור קובץ בטלפון או ב-Google Drive", "שלח (WhatsApp, מייל, Drive…)")) { _, which ->
                when (which) {
                    0 -> act.startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TITLE, "גיבוי-אקורדים-" + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) + ".txt")
                    }, REQ_BACKUP)
                    1 -> shareBackupFile()
                }
            }
            .show()
    }

    private fun shareBackupFile() {
        // Sent as text; the receiving app (Drive, WhatsApp, Gmail) stores it as a file or message
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "גיבוי דפי אקורדים")
            putExtra(Intent.EXTRA_TEXT, store.exportAll())
        }
        act.startActivity(Intent.createChooser(send, "שליחת הגיבוי"))
    }

    private fun restore() {
        act.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/plain", "application/octet-stream"))
        }, REQ_RESTORE)
    }

    /** Forwarded from the activity. */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode == REQ_PICK) {
            val u = data?.data
            if (resultCode == Activity.RESULT_OK && u != null) songPicked(u)
            return true
        }
        if (requestCode != REQ_BACKUP && requestCode != REQ_RESTORE) return false
        val uri: Uri = data?.data ?: return true
        if (resultCode != Activity.RESULT_OK) return true
        try {
            if (requestCode == REQ_BACKUP) {
                act.contentResolver.openOutputStream(uri, "wt")?.use { it.write(store.exportAll().toByteArray(Charsets.UTF_8)) }
                Toast.makeText(act, "הגיבוי נשמר (${store.list().size} שירים)", Toast.LENGTH_LONG).show()
            } else {
                val text = act.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
                val r = store.importAll(text)
                if (r == null) {
                    Toast.makeText(act, "זה לא קובץ גיבוי של מזהה האקורדים", Toast.LENGTH_LONG).show()
                } else {
                    refreshSaved()
                    Toast.makeText(act, "שוחזרו ${r.first} שירים" + if (r.second > 0) " (${r.second} כבר היו קיימים)" else "", Toast.LENGTH_LONG).show()
                }
            }
        } catch (e: Exception) {
            Toast.makeText(act, "לא הצלחתי לגשת לקובץ", Toast.LENGTH_LONG).show()
        }
        return true
    }

    private fun shareSheet(sh: SheetStore.Sheet) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, sh.name)
            putExtra(Intent.EXTRA_TEXT, store.readable(sh))
        }
        act.startActivity(Intent.createChooser(send, "שיתוף דף אקורדים"))
    }

    companion object {
        const val REQ_BACKUP = 41
        const val REQ_RESTORE = 42
        const val REQ_PICK = 43
    }

    private fun openSheet(s: SheetStore.Sheet) {
        if (hasAudio && savedSheet == null) {
            makeDialog()
                .setTitle("ההקלטה הנוכחית לא נשמרה")
                .setMessage("פתיחת דף שמור תמחק את ההקלטה הנוכחית ואת הניתוח שלה. להמשיך?")
                .setPositiveButton("המשך") { _, _ -> doOpenSheet(s) }
                .setNegativeButton("ביטול", null)
                .show()
        } else doOpenSheet(s)
    }

    private fun doOpenSheet(s: SheetStore.Sheet) {
        // A saved sheet has no audio
        stopPlayer()
        SongRecorder.deleteTemp(act)
        hasAudio = false
        savedSheet = s
        sheetName = s.name
        show(s.analysis)
    }

    private fun sheetMenu(s: SheetStore.Sheet) {
        makeDialog()
            .setTitle(s.name)
            .setItems(arrayOf("שינוי שם", "שיתוף כטקסט", "מחיקה")) { _, which ->
                when (which) {
                    0 -> {
                        val input = EditText(act).apply { setText(s.name); setSingleLine(true); setPadding(dp(20), dp(12), dp(20), dp(12)) }
                        makeDialog().setTitle("שינוי שם").setView(input)
                            .setPositiveButton("שמור") { _, _ ->
                                store.rename(s, input.text.toString())
                                if (savedSheet?.file == s.file) { sheetName = input.text.toString().trim(); titleText.text = sheetName }
                                refreshSaved()
                            }
                            .setNegativeButton("ביטול", null).show()
                    }
                    1 -> shareSheet(s)
                    2 -> makeDialog().setTitle("למחוק את \"${s.name}\"?")
                        .setPositiveButton("מחק") { _, _ ->
                            store.delete(s)
                            if (savedSheet?.file == s.file) { savedSheet = null; if (!hasAudio) { analysis = null; resultPanel.visibility = View.GONE } }
                            refreshSaved()
                        }
                        .setNegativeButton("ביטול", null).show()
                }
            }
            .show()
    }
}
