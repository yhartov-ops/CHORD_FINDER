package com.chordfinder.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * "My songs". Each part of a song (verse, chorus, C part) is built around what you play:
 * record it inside the part (as many versions as you like), pick the main version, and the app
 * finds its chords as played, its key and its tempo. Ideas for the next part can continue
 * straight out of the end of your recording, at your tempo.
 * Everything here uses the violet palette so it is never confused with the analysis screens.
 */
class SongsPage(
    private val act: Activity,
    private val player: Player,
    private val requestMic: (onGranted: () -> Unit) -> Unit,
    private val releaseMic: () -> Unit,
    private val keepScreenOn: (Boolean) -> Unit,
    private val showChord: (Chord, Spelling) -> Unit,
    private val makeDialog: () -> AlertDialog.Builder
) {
    val view = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }

    private val store = SongStore(act.filesDir)
    private val ui = Handler(Looper.getMainLooper())
    private val listBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private val songBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
    private val rowsBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private val storageText: TextView
    private var query = ""

    private var song: Song? = null
    /** Each part's card body, rebuilt when that part changes. Key null = recordings not yet in a part. */
    private val partBody = HashMap<SectionKind?, LinearLayout>()
    private val progressionChips = HashMap<SectionKind, LinearLayout>()
    private val loopButtons = HashMap<SectionKind, Button>()
    private var keyButton: Button? = null
    private var bpmText: TextView? = null
    private var instButton: Button? = null
    private var titleText: TextView? = null

    /** What is looping now: "sec:VERSE" or "idea:<n>". */
    private var looping: String? = null
    private var takePlayer: MediaPlayer? = null
    private var playingTake: Take? = null
    private var playSeek: SeekBar? = null
    private var playTime: TextView? = null
    private var playChips: List<Pair<ChordSpan, TextView>> = emptyList()
    private var playHighlight = -1

    private var recorder: TakeRecorder? = null
    private var recFile: File? = null
    private var recInto: SectionKind? = null
    private var recTime: TextView? = null
    private var recLevel: ProgressBar? = null
    private val analysing = HashSet<String>()
    private var exportSource: File? = null
    private var pendingSave: Runnable? = null

    val isBusy: Boolean get() = recorder?.isRecording == true

    // ---------- Helpers ----------

    private fun dp(v: Int) = (v * act.resources.displayMetrics.density + 0.5f).toInt()
    private fun rounded(color: Int, r: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }
    private fun text(s: String, sp: Float, color: Int, bold: Boolean = false) = TextView(act).apply {
        text = s; setTextSize(TypedValue.COMPLEX_UNIT_SP, sp); setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun button(label: String, bg: Int = Palette.SONG_SURFACE_2, fg: Int = Palette.TEXT, onClick: () -> Unit) = Button(act).apply {
        text = label; isAllCaps = false; setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(fg); background = rounded(bg, 28); stateListAnimator = null
        setPadding(dp(8), 0, dp(8), 0)
        setOnClickListener { onClick() }
    }
    private fun accentButton(label: String, onClick: () -> Unit) = button(label, Palette.SONG, Palette.ON_SONG, onClick).apply { typeface = Typeface.DEFAULT_BOLD }
    private fun panel() = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(16))
        background = GradientDrawable().apply {
            setColor(Palette.SONG_SURFACE); cornerRadius = dp(18).toFloat()
            setStroke(dp(1), Palette.mix(Palette.SONG_SURFACE, Palette.SONG, 0.45f))
        }
    }
    private fun lp(top: Int = 12) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }
    private fun fmt(t: Double): String { val s = t.toInt().coerceAtLeast(0); return "%d:%02d".format(s / 60, s % 60) }
    private fun mb(bytes: Long) = if (bytes < 1024 * 1024) "%.0f KB".format(bytes / 1024.0) else "%.1f MB".format(bytes / 1048576.0)
    private fun toast(s: String) = Toast.makeText(act, s, Toast.LENGTH_SHORT).show()
    private fun sp(): Spelling = song?.key?.spelling ?: Spelling.NEUTRAL
    private fun row() = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private fun ltrRow() = row().apply { layoutDirection = View.LAYOUT_DIRECTION_LTR }

    init {
        view.addView(listBox)
        view.addView(songBox)
        val head = panel()
        val titleRow = row()
        titleRow.addView(text("השירים שלי", 24f, Palette.SONG, true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        titleRow.addView(accentButton("+  שיר חדש") { newSong() }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(44)))
        head.addView(titleRow)
        head.addView(text("הקלט כל חלק בשיר כמו שאתה מנגן אותו. האפליקציה מזהה אקורדים, סולם וטמפו, ומציעה המשך.", 13f, Palette.MUTED), lp(6))
        val search = EditText(act).apply {
            hint = "🔍  חיפוש לפי שם, מילים, סולם או אקורד"
            setHintTextColor(Palette.MUTED); setTextColor(Palette.TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); setSingleLine(true)
            background = rounded(Palette.SONG_SURFACE_2, 12)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: Editable?) { query = e?.toString()?.trim() ?: ""; refreshList() }
            })
        }
        head.addView(search, LinearLayout.LayoutParams(MATCH_PARENT, dp(46)).apply { topMargin = dp(12) })
        storageText = text("", 12f, Palette.MUTED)
        head.addView(storageText, lp(8))
        listBox.addView(head)
        listBox.addView(rowsBox, lp(12))
        refreshList()
    }

    // ---------- Song list ----------

    fun refreshList() {
        rowsBox.removeAllViews()
        val all = store.list()
        storageText.text = "${all.size} שירים · ${mb(store.totalBytes())} בטלפון (הקלטות דחוסות, כ-0.35MB לדקה)"
        if (all.isEmpty()) {
            rowsBox.addView(panel().apply {
                addView(text("עדיין אין שירים. לחץ \"+ שיר חדש\", הקלט את הבית כמו שאתה מנגן אותו, וקבל רעיונות לפזמון שממשיכים ממנו.", 15f, Palette.TEXT))
            })
            return
        }
        val list = if (query.isEmpty()) all else all.filter { matches(it, query) }
        val df = SimpleDateFormat("d/M/yy", Locale.getDefault())
        for (s in list) {
            val k = s.key
            val spl = k?.spelling ?: Spelling.NEUTRAL
            val r = panel().apply { setOnClickListener { open(s) } }
            r.addView(text(s.name, 18f, Palette.TEXT, true))
            val parts = ArrayList<String>()
            k?.let { parts.add(it.name()) }
            parts.add("${s.bpm} BPM")
            if (s.takes.isNotEmpty()) parts.add("${s.takes.size} הקלטות")
            parts.add(df.format(Date(s.updated)))
            r.addView(text(parts.joinToString("  ·  "), 13f, Palette.MUTED), lp(2))
            val prog = s.sections.filter { it.chords.isNotEmpty() }.joinToString("   ") { sec ->
                "${sec.kind.hebrew}: " + sec.chords.joinToString(" ") { it.name(spl) }
            }
            if (prog.isNotEmpty()) r.addView(text(prog, 14f, Palette.SONG), lp(6))
            rowsBox.addView(r, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        }
        if (list.isEmpty()) rowsBox.addView(text("לא נמצאו שירים", 14f, Palette.MUTED))
    }

    private fun matches(s: Song, q: String): Boolean {
        val ql = q.lowercase()
        if (s.name.lowercase().contains(ql)) return true
        if (s.sections.any { it.text.lowercase().contains(ql) }) return true
        val k = s.key
        if (k != null && k.name().lowercase().contains(ql)) return true
        val c = ChordParser.parse(q) ?: return false
        return s.sections.any { sec -> sec.chords.any { it == c } }
    }

    private fun newSong() {
        val input = EditText(act).apply { hint = "שם השיר (אפשר לשנות אחר כך)"; setSingleLine(true); setPadding(dp(20), dp(12), dp(20), dp(12)) }
        makeDialog().setTitle("שיר חדש").setView(input)
            .setPositiveButton("צור") { _, _ -> open(store.create(input.text.toString())) }
            .setNegativeButton("ביטול", null).show()
    }

    // ---------- Song page ----------

    private fun open(s: Song) {
        stopAll()
        song = s
        listBox.visibility = View.GONE
        songBox.visibility = View.VISIBLE
        renderSong()
        view.post { (view.parent?.parent as? ScrollView)?.smoothScrollTo(0, 0) }
        // Older recordings that were never analysed
        for (t in s.takes) if (!t.analysed && t.section != null && s.mainTake(t.section!!) == t) analyse(t)
    }

    /** Back to the list. Returns false if the list is already showing. */
    fun handleBack(): Boolean {
        if (song == null) return false
        if (isBusy) { toast("עצור קודם את ההקלטה"); return true }
        flushText()
        stopAll()
        song = null
        songBox.visibility = View.GONE
        listBox.visibility = View.VISIBLE
        refreshList()
        return true
    }

    private fun save() { song?.let { store.save(it) } }

    private fun renderSong() {
        val s = song ?: return
        songBox.removeAllViews()
        partBody.clear(); progressionChips.clear(); loopButtons.clear()

        val head = panel()
        val top = row()
        top.addView(button("→  כל השירים") { handleBack() }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(40)))
        top.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f))
        head.addView(top)
        titleText = text(s.name, 24f, Palette.SONG, true).apply { setOnClickListener { rename() } }
        head.addView(titleText, lp(10))
        head.addView(text("הקש על השם כדי לשנות אותו", 11f, Palette.MUTED))
        val r1 = row()
        keyButton = button("") { chooseKey() }
        r1.addView(keyButton, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) })
        instButton = button("") { s.instrument = 1 - s.instrument; save(); updateHeader(); restartLoop() }
        r1.addView(instButton, LinearLayout.LayoutParams(WRAP_CONTENT, dp(42)))
        head.addView(r1, lp(12))
        val r2 = ltrRow()
        r2.addView(button("−") { setBpm(s.bpm - 2, manual = true) }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f) }, LinearLayout.LayoutParams(dp(52), dp(42)))
        bpmText = text("", 18f, Palette.TEXT, true).apply { gravity = Gravity.CENTER; setOnClickListener { tempoMenu() } }
        r2.addView(bpmText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        r2.addView(button("+") { setBpm(s.bpm + 2, manual = true) }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f) }, LinearLayout.LayoutParams(dp(52), dp(42)))
        head.addView(r2, lp(8))
        head.addView(text("הקש על הטמפו אם הוא נשמע כפול או חצי מהנכון", 11f, Palette.MUTED).apply { gravity = Gravity.CENTER }, lp(2))
        songBox.addView(head)

        for (kind in SectionKind.values()) songBox.addView(partCard(kind), lp(12))
        songBox.addView(looseCard(), lp(12))
        songBox.addView(button("מחק את השיר") { deleteSong() }.apply { setTextColor(Palette.MUTED) },
            LinearLayout.LayoutParams(MATCH_PARENT, dp(44)).apply { topMargin = dp(18) })
        updateHeader()
    }

    private fun updateHeader() {
        val s = song ?: return
        val k = s.key
        keyButton?.text = when {
            k == null -> "סולם: יזוהה מההקלטה"
            s.keyIsAuto -> "סולם: ${k.name()} (זוהה)"
            else -> "סולם: ${k.name()}"
        }
        instButton?.text = if (s.instrument == 0) "🎸 גיטרה" else "🎹 פסנתר"
        val fromRec = !s.bpmManual && s.takes.any { it.bpm > 0 }
        bpmText?.text = if (fromRec) "≈${s.bpm} BPM (מההקלטה)" else "${s.bpm} BPM"
    }

    private fun rename() {
        val s = song ?: return
        val input = EditText(act).apply { setText(s.name); setSingleLine(true); setPadding(dp(20), dp(12), dp(20), dp(12)) }
        makeDialog().setTitle("שם השיר").setView(input)
            .setPositiveButton("שמור") { _, _ -> s.name = input.text.toString().trim().ifEmpty { s.name }; save(); titleText?.text = s.name }
            .setNegativeButton("ביטול", null).show()
    }

    private fun setBpm(v: Int, manual: Boolean) {
        val s = song ?: return
        s.bpm = v.coerceIn(40, 220)
        if (manual) s.bpmManual = true
        save(); updateHeader(); restartLoop()
    }

    /** Fix a tempo heard at double, half, or a third off; or type one. */
    private fun tempoMenu() {
        val s = song ?: return
        val factors = listOf(2.0 to "×2", 0.5 to "÷2", 1.5 to "×1.5", 2.0 / 3 to "×⅔")
            .filter { (f, _) -> (s.bpm * f).toInt() in 40..220 }
        val labels = factors.map { (f, l) -> "$l  →  ${Math.round(s.bpm * f)} BPM" } + listOf("הקלד טמפו…")
        makeDialog().setTitle("טמפו: ${s.bpm} BPM").setItems(labels.toTypedArray()) { _, i ->
            if (i < factors.size) {
                val f = factors[i].first
                // The recordings' beat grids follow, so continuations stay in time
                for (t in s.takes) if (t.bpm > 0) t.bpm *= f
                s.bpm = Math.round(s.bpm * f).toInt().coerceIn(40, 220)
                s.bpmManual = true
                save(); updateHeader(); restartLoop()
            } else {
                val input = EditText(act).apply { setText(s.bpm.toString()); inputType = InputType.TYPE_CLASS_NUMBER; setSingleLine(true); setPadding(dp(20), dp(12), dp(20), dp(12)) }
                makeDialog().setTitle("טמפו (BPM)").setView(input)
                    .setPositiveButton("שמור") { _, _ -> input.text.toString().toIntOrNull()?.let { setBpm(it, manual = true) } }
                    .setNegativeButton("ביטול", null).show()
            }
        }.show()
    }

    private fun chooseKey() {
        val s = song ?: return
        val types = ScaleType.values()
        val labels = listOf("אוטומטי (לפי מה שהקלטת)") + types.map { it.pickerLabel() }
        makeDialog().setTitle("סולם השיר").setItems(labels.toTypedArray()) { _, which ->
            if (which == 0) { s.manualKey = null; save(); updateHeader(); refreshParts() }
            else {
                val type = types[which - 1]
                val keys = (0 until 12).map { Key(it, type) }
                makeDialog().setTitle("${type.hebrew}: על איזה תו?")
                    .setItems(keys.map { it.spelling.name(it.tonic) }.toTypedArray()) { _, i ->
                        s.manualKey = keys[i]; save(); updateHeader(); refreshParts()
                    }.show()
            }
        }.show()
    }

    private fun deleteSong() {
        val s = song ?: return
        makeDialog().setTitle("למחוק את \"${s.name}\"?")
            .setMessage("השיר, המילים וכל ההקלטות שלו יימחקו.")
            .setPositiveButton("מחק") { _, _ ->
                stopAll(); store.delete(s); song = null
                songBox.visibility = View.GONE; listBox.visibility = View.VISIBLE; refreshList()
            }
            .setNegativeButton("ביטול", null).show()
    }

    // ---------- A part of the song ----------

    private fun partCard(kind: SectionKind): LinearLayout {
        val card = panel()
        val head = row()
        head.addView(text(kind.hebrew, 21f, Palette.SONG, true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        head.addView(accentButton("💡 רעיונות") { showIdeas(kind) }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(40)))
        card.addView(head)
        val body = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        partBody[kind] = body
        card.addView(body, lp(8))
        renderPart(kind)
        val sec = song!!.section(kind)
        val lyrics = EditText(act).apply {
            hint = "מילים / הערות"
            setHintTextColor(Palette.MUTED); setTextColor(Palette.TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            minLines = 2
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = rounded(Palette.SONG_SURFACE_2, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setText(sec.text)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: Editable?) { sec.text = e?.toString() ?: ""; scheduleSave() }
            })
        }
        card.addView(lyrics, lp(12))
        return card
    }

    private fun refreshParts() {
        for (k in SectionKind.values()) renderPart(k)
        renderPart(null)
    }

    /** Rebuilds a part's body: its main recording, other versions, recorder and progression. */
    private fun renderPart(kind: SectionKind?) {
        val s = song ?: return
        val body = partBody[kind] ?: return
        if (playingTake?.section == kind) detachPlayerViews()
        body.removeAllViews()
        if (kind == null) { renderLoose(body); return }
        val takes = s.takesOf(kind)
        val main = s.mainTake(kind)

        if (recorder?.isRecording == true && recInto == kind) body.addView(recorderPanel())

        if (main == null) {
            if (recInto != kind || recorder == null) {
                body.addView(accentButton("●  הקלט את ה${kind.hebrew}") { startRecordingInto(kind) }.apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                }, LinearLayout.LayoutParams(MATCH_PARENT, dp(52)))
                body.addView(text("נגן את ה${kind.hebrew} כמו שהוא. אפשר להקליט כמה גרסאות ולבחור את הראשית.", 12f, Palette.MUTED), lp(6))
            }
        } else {
            body.addView(mainTakeView(kind, main))
            val others = takes.filter { it != main }
            if (others.isNotEmpty()) {
                body.addView(text("גרסאות נוספות", 13f, Palette.MUTED), lp(12))
                for (t in others) body.addView(takeRow(t, kind), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
            }
            if (recInto != kind || recorder == null) {
                body.addView(button("●  הקלט גרסה נוספת") { startRecordingInto(kind) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(42)).apply { topMargin = dp(10) })
            }
        }

        // The progression: from the main version, or entered / chosen from the ideas
        val progHead = row()
        progHead.addView(text(if (main != null) "המהלך (מההקלטה, אפשר לערוך)" else "המהלך", 13f, Palette.MUTED), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val loop = button("▶ לופ") { toggleSectionLoop(kind) }
        loopButtons[kind] = loop
        progHead.addView(loop, LinearLayout.LayoutParams(WRAP_CONTENT, dp(36)))
        body.addView(progHead, lp(14))
        val chips = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        progressionChips[kind] = chips
        body.addView(chips, lp(6))
        renderChords(kind)
        updateLoopButtons()
    }

    /** The main version: player, and its chords along the recording (highlighted while playing). */
    private fun mainTakeView(kind: SectionKind, t: Take): LinearLayout {
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(12))
            background = rounded(Palette.SONG_SURFACE_2, 14)
        }
        val head = row()
        head.addView(text("★ ${t.name}", 16f, Palette.TEXT, true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        head.addView(button("⋮", Palette.SONG_SURFACE) { takeMenu(t) }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f) }, LinearLayout.LayoutParams(dp(40), dp(36)))
        box.addView(head)
        val a = t.analysis
        val info = when {
            t.fileName in analysing -> "מזהה אקורדים וטמפו…"
            a == null -> null
            else -> listOfNotNull(if (t.bpm > 0) "≈${Math.round(Continuation.effectiveBpm(t.bpm, song!!.bpm.toDouble()))} BPM" else null,
                a.mainKey?.name(), fmt(t.seconds)).joinToString("  ·  ")
        }
        if (info != null) box.addView(text(info, 13f, Palette.MUTED), lp(2))
        else box.addView(button("זהה אקורדים וטמפו") { analyse(t) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(38)).apply { topMargin = dp(6) })

        val pr = ltrRow()
        val on = playingTake == t
        pr.addView(button(if (on) "■" else "▶", if (on) Palette.SONG else Palette.SONG_SURFACE, if (on) Palette.ON_SONG else Palette.TEXT) { toggleTake(t) }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        }, LinearLayout.LayoutParams(dp(52), dp(42)))
        val seek = SeekBar(act).apply { max = (t.seconds * 1000).toInt().coerceAtLeast(1) }
        pr.addView(seek, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val time = text("0:00", 13f, Palette.MUTED)
        pr.addView(time)
        box.addView(pr, lp(8))

        // Chords as played, with times
        val chips = ArrayList<Pair<ChordSpan, TextView>>()
        if (a != null && a.chords.isNotEmpty()) {
            val spl = song?.key?.spelling ?: a.mainKey?.spelling ?: Spelling.NEUTRAL
            val grid = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
            var r: LinearLayout? = null
            a.chords.forEachIndexed { i, cs ->
                if (i % 4 == 0) { r = ltrRow(); grid.addView(r, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }) }
                val chip = TextView(act).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(2), dp(6), dp(2), dp(6))
                    text = "${cs.chord.name(spl)}\n${fmt(cs.start)}"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Palette.TEXT)
                    background = rounded(Palette.SONG_SURFACE, 10)
                    setOnClickListener { playFrom(t, cs.start) }
                    setOnLongClickListener { showChord(cs.chord, spl); true }
                }
                chips.add(cs to chip)
                r!!.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
            }
            val rem = a.chords.size % 4
            if (rem != 0) repeat(4 - rem) { r!!.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(3); marginEnd = dp(3) }) }
            box.addView(grid, lp(6))
            box.addView(text("הקשה על אקורד: ניגון מאותו רגע · לחיצה ארוכה: תרשים", 11f, Palette.MUTED), lp(4))
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser && playingTake == t) takePlayer?.seekTo(p) }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        if (on) { playSeek = seek; playTime = time; playChips = chips; playHighlight = -1; tick() }
        else if (playingTake == null) { playSeek = null }
        box.tag = Triple(seek, time, chips)
        return box
    }

    private fun takeRow(t: Take, kind: SectionKind?): LinearLayout {
        val r = row().apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = rounded(Palette.SONG_SURFACE_2, 12)
        }
        val info = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        info.addView(text(t.name, 15f, Palette.TEXT, true))
        val df = SimpleDateFormat("d/M HH:mm", Locale.getDefault())
        val prog = t.analysis?.let { a -> Progressions.fromAnalysis(a).take(4).joinToString(" ") { it.name(sp()) } }
        info.addView(text(listOfNotNull(fmt(t.seconds), prog, df.format(Date(t.created))).joinToString(" · "), 12f, Palette.MUTED))
        r.addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val on = playingTake == t
        r.addView(button(if (on) "■" else "▶", if (on) Palette.SONG else Palette.SONG_SURFACE, if (on) Palette.ON_SONG else Palette.TEXT) { toggleTake(t) }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        }, LinearLayout.LayoutParams(dp(46), dp(38)).apply { marginEnd = dp(6) })
        if (kind != null) r.addView(button("★", Palette.SONG_SURFACE, Palette.SONG) { makeMain(t) }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f) },
            LinearLayout.LayoutParams(dp(42), dp(38)).apply { marginEnd = dp(6) })
        else r.addView(button("לחלק…", Palette.SONG_SURFACE) { moveTake(t) }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(38)).apply { marginEnd = dp(6) })
        r.addView(button("⋮", Palette.SONG_SURFACE) { takeMenu(t) }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f) }, LinearLayout.LayoutParams(dp(38), dp(38)))
        return r
    }

    private fun makeMain(t: Take) {
        val s = song ?: return
        val k = t.section ?: return
        s.section(k).mainTake = t.fileName
        t.analysis?.let { setProgressionFrom(k, it) }
        save(); renderPart(k); updateHeader()
        if (!t.analysed) analyse(t)
        toast("\"${t.name}\" היא עכשיו הגרסה הראשית")
    }

    private fun setProgressionFrom(k: SectionKind, a: SongAnalysis) {
        val sec = song?.section(k) ?: return
        val prog = Progressions.fromAnalysis(a)
        if (prog.isNotEmpty()) { sec.chords.clear(); sec.chords.addAll(prog) }
    }

    // ---------- Recordings not in a part yet ----------

    private fun looseCard(): LinearLayout {
        val card = panel()
        card.addView(text("רעיונות מוקלטים", 18f, Palette.SONG, true))
        card.addView(text("ריפים וזמזומים שעוד לא שייכת לחלק. \"לחלק…\" מעביר הקלטה לבית, לפזמון או ל-C part.", 12f, Palette.MUTED), lp(4))
        val body = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        partBody[null] = body
        card.addView(body, lp(8))
        renderPart(null)
        return card
    }

    private fun renderLoose(body: LinearLayout) {
        val s = song ?: return
        if (recorder?.isRecording == true && recInto == null) body.addView(recorderPanel())
        else body.addView(button("●  הקלט רעיון") { startRecordingInto(null) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(42)))
        for (t in s.takesOf(null)) body.addView(takeRow(t, null), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
    }

    private fun moveTake(t: Take) {
        val s = song ?: return
        val opts = SectionKind.values()
        makeDialog().setTitle("להעביר את \"${t.name}\" ל…").setItems(opts.map { it.hebrew }.toTypedArray()) { _, i ->
            val k = opts[i]
            val old = t.section
            t.section = k
            val sec = s.section(k)
            if (sec.mainTake == null || s.takes.none { it.fileName == sec.mainTake }) {
                sec.mainTake = t.fileName
                t.analysis?.let { setProgressionFrom(k, it) }
            }
            if (old != null && s.section(old).mainTake == t.fileName) s.section(old).mainTake = null
            save(); renderPart(old); renderPart(k); updateHeader()
            if (!t.analysed) analyse(t)
        }.show()
    }

    // ---------- Recording ----------

    private fun recorderPanel(): LinearLayout {
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(12))
            background = GradientDrawable().apply { setColor(Palette.SONG_SURFACE_2); cornerRadius = dp(14).toFloat(); setStroke(dp(2), Palette.SONG) }
        }
        val r = row()
        r.addView(text("● מקליט", 15f, Palette.SONG, true), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        recTime = text(fmt(recorder?.seconds ?: 0.0), 20f, Palette.TEXT, true).apply { gravity = Gravity.CENTER; textDirection = View.TEXT_DIRECTION_LTR }
        r.addView(recTime, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        r.addView(accentButton("■  עצור") { finishRecording() }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(42)))
        box.addView(r)
        recLevel = ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        box.addView(recLevel, lp(6))
        return box
    }

    private fun startRecordingInto(kind: SectionKind?) {
        if (isBusy) { toast("כבר מקליט"); return }
        requestMic {
            val s = song ?: return@requestMic
            stopAll()
            releaseMic()
            player.stop()
            val f = store.newTakeFile(s)
            val r = TakeRecorder(f) { sec, lvl ->
                recTime?.text = fmt(sec)
                recLevel?.progress = (lvl * 100).toInt()
                if (sec >= TakeRecorder.MAX_SECONDS) ui.post { finishRecording() }
            }
            val err = r.start()
            if (err != null) { toast(err); return@requestMic }
            recorder = r; recFile = f; recInto = kind
            keepScreenOn(true)
            renderPart(kind)
        }
    }

    private fun finishRecording() {
        val r = recorder ?: return
        val s = song
        val f = recFile
        val kind = recInto
        val secs = r.stop()
        recorder = null; recFile = null; recTime = null; recLevel = null
        keepScreenOn(false)
        if (s == null || f == null || secs <= 0) { renderPart(kind); toast("ההקלטה קצרה מדי"); return }
        val count = s.takesOf(kind).size + 1
        val name = if (kind == null) "רעיון $count" else "${kind.hebrew} – גרסה $count"
        val t = Take(f.name, name, System.currentTimeMillis(), secs, kind)
        s.takes.add(t)
        if (kind != null && (s.section(kind).mainTake == null || s.takes.none { it.fileName == s.section(kind).mainTake })) s.section(kind).mainTake = t.fileName
        save()
        renderPart(kind)
        toast("נשמר: ${fmt(secs)} · ${mb(f.length())}")
        analyse(t)
    }

    // ---------- Analysis ----------

    private fun analyse(t: Take) {
        val s = song ?: return
        if (t.fileName in analysing) return
        analysing.add(t.fileName)
        renderPart(t.section)
        val file = store.takeFile(s, t)
        Thread {
            val res = try { TakeAudio.analyze(file, act.cacheDir, false) {} } catch (e: Exception) { null }
            ui.post {
                analysing.remove(t.fileName)
                if (song !== s) return@post
                if (res == null || res.analysis.chords.isEmpty()) {
                    toast("לא זוהו אקורדים ב\"${t.name}\"")
                    renderPart(t.section); return@post
                }
                t.analysis = res.analysis
                res.tempo?.let { t.bpm = it.bpm; t.firstBeat = it.firstBeat }
                val k = t.section
                if (k != null && s.section(k).mainTake == t.fileName) {
                    setProgressionFrom(k, res.analysis)
                    // The song takes its tempo from what was played (verse first), unless set by hand
                    val others = s.takes.any { it != t && it.bpm > 0 && it.section != null && s.section(it.section!!).mainTake == it.fileName }
                    if (!s.bpmManual && t.bpm > 0 && (k == SectionKind.VERSE || !others)) s.bpm = Math.round(t.bpm).toInt().coerceIn(40, 220)
                }
                save()
                renderPart(k)
                for (o in SectionKind.values()) if (o != k) renderChords(o)
                updateHeader()
            }
        }.start()
    }

    // ---------- Take playback ----------

    private fun toggleTake(t: Take) {
        if (playingTake == t) { stopTake(); renderPart(t.section); return }
        playFrom(t, 0.0)
    }

    private fun playFrom(t: Take, at: Double) {
        val s = song ?: return
        val prev = playingTake
        stopTake(); stopLoop(); releaseMic()
        try {
            val mp = MediaPlayer()
            mp.setDataSource(store.takeFile(s, t).path)
            mp.prepare()
            if (at > 0) mp.seekTo((at * 1000).toInt())
            mp.setOnCompletionListener { stopTake(); renderPart(t.section) }
            mp.start()
            takePlayer = mp
            playingTake = t
        } catch (e: Exception) {
            toast("לא ניתן לנגן את ההקלטה")
        }
        if (prev != null && prev.section != t.section) renderPart(prev.section)
        renderPart(t.section)
        ui.removeCallbacks(ticker)
        ui.post(ticker)
    }

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            if (takePlayer?.isPlaying == true) ui.postDelayed(this, 40)
        }
    }

    private fun tick() {
        val mp = takePlayer ?: return
        val pos = try { mp.currentPosition } catch (e: Exception) { return }
        playSeek?.progress = pos
        playTime?.text = fmt(pos / 1000.0)
        val t = pos / 1000.0
        val i = playChips.indexOfFirst { (cs, _) -> t >= cs.start && t < cs.end }
        if (i != playHighlight) {
            playChips.getOrNull(playHighlight)?.second?.apply { background = rounded(Palette.SONG_SURFACE, 10); setTextColor(Palette.TEXT) }
            playChips.getOrNull(i)?.second?.apply { background = rounded(Palette.SONG, 10); setTextColor(Palette.ON_SONG) }
            playHighlight = i
            if (mp.isPlaying) playChips.getOrNull(i)?.second?.let { keepOnScreen(it) }
        }
    }

    private fun detachPlayerViews() { playSeek = null; playTime = null; playChips = emptyList(); playHighlight = -1 }

    private fun stopTake() {
        ui.removeCallbacks(ticker)
        takePlayer?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
        takePlayer = null
        playingTake = null
        detachPlayerViews()
    }

    private fun takeMenu(t: Take) {
        val s = song ?: return
        val items = arrayListOf("שינוי שם", "העבר לחלק אחר", "זהה אקורדים וטמפו מחדש", "שמור עותק (למחשב / Drive)", "מחק")
        makeDialog().setTitle(t.name).setItems(items.toTypedArray()) { _, which ->
            when (which) {
                0 -> {
                    val input = EditText(act).apply { setText(t.name); setSingleLine(true); setPadding(dp(20), dp(12), dp(20), dp(12)) }
                    makeDialog().setTitle("שם ההקלטה").setView(input)
                        .setPositiveButton("שמור") { _, _ -> t.name = input.text.toString().trim().ifEmpty { t.name }; save(); renderPart(t.section) }
                        .setNegativeButton("ביטול", null).show()
                }
                1 -> moveTake(t)
                2 -> { t.analysis = null; analyse(t) }
                3 -> {
                    exportSource = store.takeFile(s, t)
                    act.startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "audio/mp4"
                        putExtra(Intent.EXTRA_TITLE, "${s.name} - ${t.name}.m4a")
                    }, REQ_EXPORT)
                }
                4 -> makeDialog().setTitle("למחוק את \"${t.name}\"?")
                    .setPositiveButton("מחק") { _, _ ->
                        if (playingTake == t) stopTake()
                        val k = t.section
                        store.deleteTake(s, t)
                        if (k != null && s.section(k).mainTake == t.fileName) {
                            s.section(k).mainTake = null
                            s.mainTake(k)?.analysis?.let { setProgressionFrom(k, it) }
                            save()
                        }
                        renderPart(k); updateHeader()
                    }
                    .setNegativeButton("ביטול", null).show()
            }
        }.show()
    }

    // ---------- Progression (chips) ----------

    private fun renderChords(kind: SectionKind) {
        val s = song ?: return
        val box = progressionChips[kind] ?: return
        val chords = s.section(kind).chords
        box.removeAllViews()
        val spl = sp()
        val items = chords.mapIndexed { i, c -> Triple(c.name(spl), { chordMenu(kind, i) }, false) } +
            listOf(Triple("+", { pickChord(null) { c -> chords.add(c); changed(kind) } }, true))
        var r: LinearLayout? = null
        items.forEachIndexed { i, (label, click, plus) ->
            if (i % 4 == 0) { r = ltrRow(); box.addView(r, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) }) }
            val chip = TextView(act).apply {
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(10), dp(2), dp(10))
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (plus) 18f else 16f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (plus) Palette.SONG else Palette.TEXT)
                background = if (plus) GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setStroke(dp(2), Palette.SONG); setColor(Palette.SONG_SURFACE) }
                    else rounded(Palette.SONG_SURFACE_2, 12)
                setOnClickListener { click() }
            }
            r!!.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        val rem = items.size % 4
        if (rem != 0) repeat(4 - rem) { r!!.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(3); marginEnd = dp(3) }) }
    }

    private fun chordMenu(kind: SectionKind, i: Int) {
        val s = song ?: return
        val chords = s.section(kind).chords
        val c = chords.getOrNull(i) ?: return
        val spl = sp()
        makeDialog().setTitle(c.name(spl))
            .setItems(arrayOf("תרשים ושמע", "החלף", "הזז מוקדם יותר ←", "הזז מאוחר יותר →", "שכפל", "מחק")) { _, which ->
                when (which) {
                    0 -> showChord(c, spl)
                    1 -> pickChord(c) { n -> chords[i] = n; changed(kind) }
                    2 -> if (i > 0) { chords.removeAt(i); chords.add(i - 1, c); changed(kind) }
                    3 -> if (i < chords.size - 1) { chords.removeAt(i); chords.add(i + 1, c); changed(kind) }
                    4 -> { chords.add(i + 1, c); changed(kind) }
                    5 -> { chords.removeAt(i); changed(kind) }
                }
            }.show()
    }

    private fun changed(kind: SectionKind) {
        save(); renderChords(kind); updateHeader(); restartLoopIf(kind)
    }

    private fun pickChord(current: Chord?, done: (Chord) -> Unit) {
        val s = song ?: return
        val k = s.key
        val spl = sp()
        val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(10), dp(20), dp(4)) }
        val input = EditText(act).apply {
            hint = "למשל Am7, F#, Bbmaj7"
            setText(current?.name(spl) ?: "")
            setSingleLine(true)
            textDirection = View.TEXT_DIRECTION_LTR
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        box.addView(input)
        val quick = LinkedHashSet<Chord>()
        if (k != null) {
            for ((_, triad, seventh) in k.diatonic()) { quick.add(triad); if (seventh.quality == Quality.DOM7) quick.add(seventh) }
        } else listOf("C", "G", "D", "A", "E", "F", "Am", "Em", "Dm", "Bm").forEach { n -> ChordParser.parse(n)?.let { quick.add(it) } }
        box.addView(text(if (k != null) "אקורדים מהסולם ${k.name()}:" else "אקורדים נפוצים:", 13f, Palette.MUTED), lp(10))
        var dialog: AlertDialog? = null
        var r: LinearLayout? = null
        quick.toList().forEachIndexed { i, c ->
            if (i % 4 == 0) { r = ltrRow(); box.addView(r, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }) }
            r!!.addView(button(c.name(spl)) { done(c); dialog?.dismiss() }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f) },
                LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        val rem = quick.size % 4
        if (rem != 0) repeat(4 - rem) { r?.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f)) }
        dialog = makeDialog().setTitle(if (current == null) "הוספת אקורד" else "החלפת אקורד")
            .setView(ScrollView(act).apply { addView(box) })
            .setPositiveButton("אישור") { _, _ ->
                val c = ChordParser.parse(input.text.toString())
                if (c == null) toast("לא זיהיתי את האקורד") else done(c)
            }
            .setNegativeButton("ביטול", null).create()
        dialog.show()
    }

    // ---------- Loops ----------

    private fun toggleSectionLoop(kind: SectionKind) {
        val id = "sec:${kind.name}"
        if (looping == id) { stopLoop(); return }
        val chords = song?.section(kind)?.chords.orEmpty()
        if (chords.isEmpty()) { toast("אין עדיין מהלך: הקלט, הוסף אקורדים, או בחר רעיון"); return }
        startLoop(id, chords.toList())
    }

    private fun startLoop(id: String, chords: List<Chord>) {
        val s = song ?: return
        stopTake()
        looping = id
        val bpm = s.bpm.toDouble()
        val piano = s.instrument == 1
        player.playLoop { SynthMath.progressionLoop(chords, bpm, piano) }
        updateLoopButtons()
    }

    private fun stopLoop() {
        if (looping != null) player.stop()
        looping = null
        updateLoopButtons()
    }

    private fun restartLoop() {
        val id = looping ?: return
        if (id.startsWith("sec:")) {
            val chords = song?.section(SectionKind.valueOf(id.removePrefix("sec:")))?.chords?.toList().orEmpty()
            if (chords.isEmpty()) stopLoop() else startLoop(id, chords)
        }
    }

    private fun restartLoopIf(kind: SectionKind) { if (looping == "sec:${kind.name}") restartLoop() }

    private fun updateLoopButtons() {
        for ((k, b) in loopButtons) {
            val on = looping == "sec:${k.name}"
            b.text = if (on) "■ עצור" else "▶ לופ"
            b.background = rounded(if (on) Palette.SONG else Palette.SONG_SURFACE_2, 28)
            b.setTextColor(if (on) Palette.ON_SONG else Palette.TEXT)
        }
    }

    // ---------- Ideas ----------

    /** The part whose recording the ideas for [kind] continue from. */
    private fun previousPart(kind: SectionKind): Pair<SectionKind, Take>? {
        val s = song ?: return null
        val order = when (kind) {
            SectionKind.VERSE -> emptyList()
            SectionKind.CHORUS -> listOf(SectionKind.VERSE)
            SectionKind.CPART -> listOf(SectionKind.CHORUS, SectionKind.VERSE)
        }
        for (k in order) {
            val t = s.mainTake(k)
            if (t != null && t.analysed && t.bpm > 0) return k to t
        }
        return null
    }

    private fun showIdeas(kind: SectionKind) {
        val s = song ?: return
        val k = s.key
        if (k == null) {
            makeDialog().setTitle("צריך קודם משהו לעבוד ממנו")
                .setMessage("הקלט את הבית (או הוסף לו אקורדים), כדי שהאפליקציה תדע את הסולם והטמפו של השיר.")
                .setPositiveButton("בחר סולם ידנית") { _, _ -> chooseKey() }
                .setNegativeButton("סגור", null).show()
            return
        }
        val existing = s.sections.associate { it.kind to it.chords.toList() }
        val ideas = IdeaGen.ideas(k, kind, existing)
        val spl = k.spelling
        val prev = previousPart(kind)
        val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(8), dp(14), dp(8)); setBackgroundColor(Palette.SONG_BG) }
        box.addView(text("סולם ${k.name()} · ${s.bpm} BPM" + if (prev != null) " · ▶ המשך: סוף ה${prev.first.hebrew} שלך ואז הרעיון" else "", 13f, Palette.MUTED))
        val listBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        box.addView(listBox, lp(8))
        val playButtons = HashMap<String, Button>()
        var shown = 0
        var dialog: AlertDialog? = null

        fun refreshIdeaButtons() {
            for ((id, b) in playButtons) {
                val on = looping == id
                val cont = id.startsWith("cont:")
                b.text = if (on) "■ עצור" else if (cont) "▶ המשך מה${prev?.first?.hebrew}" else "▶ לופ"
                b.background = rounded(if (on) Palette.SONG else Palette.SONG_SURFACE_2, 28)
                b.setTextColor(if (on) Palette.ON_SONG else Palette.TEXT)
            }
        }

        fun addMore() {
            val end = minOf(ideas.size, shown + 6)
            for (i in shown until end) {
                val idea = ideas[i]
                val card = LinearLayout(act).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    background = rounded(Palette.SONG_SURFACE, 14)
                }
                val top = row()
                top.addView(text(idea.title, 16f, Palette.TEXT, true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                if (idea.eastern) top.addView(text(" מזרחי ", 12f, Palette.BG, true).apply { background = rounded(Palette.AMBER, 10); setPadding(dp(8), dp(2), dp(8), dp(2)) })
                card.addView(top)
                card.addView(text(idea.chords.joinToString("   ") { it.name(spl) }, 22f, Palette.SONG, true).apply {
                    textDirection = View.TEXT_DIRECTION_LTR; gravity = Gravity.START
                }, lp(6))
                card.addView(text(idea.why, 13f, Palette.MUTED), lp(4))
                val btns = row()
                if (prev != null) {
                    val id = "cont:$i"
                    val b = button("") {
                        if (looping == id) stopLoop() else playContinuation(id, prev.second, idea.chords) { refreshIdeaButtons() }
                        refreshIdeaButtons()
                    }
                    playButtons[id] = b
                    btns.addView(b, LinearLayout.LayoutParams(0, dp(40), 1.4f).apply { marginEnd = dp(6) })
                }
                val lid = "idea:$i"
                val lb = button("") {
                    if (looping == lid) stopLoop() else startLoop(lid, idea.chords)
                    refreshIdeaButtons()
                }
                playButtons[lid] = lb
                btns.addView(lb, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) })
                btns.addView(accentButton("השתמש") {
                    val sec = s.section(kind)
                    fun apply() {
                        sec.chords.clear(); sec.chords.addAll(idea.chords)
                        save(); renderPart(kind); updateHeader()
                        stopLoop(); dialog?.dismiss()
                        toast("המהלך נכנס ל${kind.hebrew}. עכשיו אפשר להקליט אותו.")
                    }
                    if (sec.chords.isEmpty()) apply() else makeDialog().setTitle("להחליף את המהלך ב${kind.hebrew}?")
                        .setMessage(sec.chords.joinToString(" ") { it.name(spl) } + "  ←  " + idea.chords.joinToString(" ") { it.name(spl) } +
                            "\n(ההקלטות שלך נשארות)")
                        .setPositiveButton("החלף") { _, _ -> apply() }
                        .setNegativeButton("ביטול", null).show()
                }, LinearLayout.LayoutParams(0, dp(40), 1f))
                card.addView(btns, lp(10))
                listBox.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
            }
            shown = end
            refreshIdeaButtons()
        }
        addMore()
        val more = button("עוד רעיונות") {}
        more.setOnClickListener { addMore(); if (shown >= ideas.size) more.visibility = View.GONE }
        if (shown >= ideas.size) more.visibility = View.GONE
        box.addView(more, LinearLayout.LayoutParams(MATCH_PARENT, dp(42)).apply { topMargin = dp(4) })
        if (prev == null && kind != SectionKind.VERSE)
            box.addView(text("טיפ: אחרי שתקליט את ה${SectionKind.VERSE.hebrew}, כל רעיון יוכל להתנגן כהמשך ישיר של ההקלטה שלך.", 12f, Palette.MUTED), lp(8))
        box.addView(text("ההצעות המסומנות \"מזרחי\" לוקחות אקורדים מחיג'אז, כורד ונהוונד הקרובים לסולם השיר.", 12f, Palette.MUTED), lp(8))
        dialog = makeDialog().setTitle("רעיונות ל${kind.hebrew}")
            .setView(ScrollView(act).apply { addView(box) })
            .setNegativeButton("סגור", null).create()
        dialog.setOnDismissListener { if (looping?.startsWith("idea:") == true || looping?.startsWith("cont:") == true) stopLoop() }
        dialog.show()
    }

    /** The last two bars of your recording, then the idea twice, at your tempo and on the bar. */
    private fun playContinuation(id: String, take: Take, chords: List<Chord>, onDone: () -> Unit) {
        val s = song ?: return
        val a = take.analysis ?: return
        stopTake()
        player.stop()
        looping = id
        val file = store.takeFile(s, take)
        val bpm = Continuation.effectiveBpm(take.bpm, s.bpm.toDouble())
        val piano = s.instrument == 1
        val starts = a.chords.map { it.start }
        val firstBeat = take.firstBeat
        val duration = take.seconds
        player.play {
            try {
                val (start, end) = Continuation.window(duration, bpm, firstBeat, starts)
                val clip = TakeAudio.clip(file, act.cacheDir, start, end)
                val loop = SynthMath.progressionLoop(chords, bpm, piano)
                Continuation.mix(clip, ((end - start) * SynthMath.SR).toInt(), loop, 2)
            } catch (e: Exception) {
                ui.post { toast("לא הצלחתי לקרוא את ההקלטה") }
                FloatArray(1)
            }
        }
        // The sound plays once: watch for its end (after giving it time to be prepared)
        val started = System.currentTimeMillis()
        val watch = object : Runnable {
            override fun run() {
                if (looping != id) return
                val preparing = System.currentTimeMillis() - started < 4000
                if (!preparing && !player.isPlaying()) { looping = null; onDone(); updateLoopButtons(); return }
                ui.postDelayed(this, 400)
            }
        }
        ui.postDelayed(watch, 1500)
    }

    // ---------- Text ----------

    private fun scheduleSave() {
        pendingSave?.let { ui.removeCallbacks(it) }
        val r = Runnable { save(); pendingSave = null }
        pendingSave = r
        ui.postDelayed(r, 800)
    }

    private fun flushText() { pendingSave?.let { ui.removeCallbacks(it); save(); pendingSave = null } }

    // ---------- Activity plumbing ----------

    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQ_EXPORT) return false
        val src = exportSource
        exportSource = null
        val uri: Uri = data?.data ?: return true
        if (resultCode != Activity.RESULT_OK || src == null) return true
        try {
            act.contentResolver.openOutputStream(uri, "w")?.use { out -> src.inputStream().use { it.copyTo(out) } }
            toast("העותק נשמר")
        } catch (e: Exception) {
            toast("לא הצלחתי לשמור את העותק")
        }
        return true
    }

    /** Page hidden or app in background: stop sound, keep a recording that is in progress safe. */
    fun pause() {
        if (isBusy) finishRecording()
        flushText()
        stopAll()
    }

    private fun stopAll() {
        val wasPlaying = playingTake?.section
        val hadTake = playingTake != null
        stopLoop()
        stopTake()
        if (hadTake && song != null) renderPart(wasPlaying)
    }

    companion object {
        const val REQ_EXPORT = 51
    }
}
