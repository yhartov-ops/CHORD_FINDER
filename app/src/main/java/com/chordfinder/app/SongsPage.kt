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
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * "My songs": a page per song with verse, chorus and C part (chords + lyrics/notes),
 * progression ideas including nearby Middle-Eastern scales, and saved compressed takes.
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
    private val sectionChips = HashMap<SectionKind, LinearLayout>()
    private val sectionPlay = HashMap<SectionKind, Button>()
    private var takesBox: LinearLayout? = null
    private var recPanel: LinearLayout? = null
    private var recTime: TextView? = null
    private var recLevel: ProgressBar? = null
    private var recButton: Button? = null
    private var keyButton: Button? = null
    private var bpmText: TextView? = null
    private var instButton: Button? = null
    private var titleText: TextView? = null
    private var infoText: TextView? = null

    /** What is looping now: "sec:VERSE" or "idea:<n>". */
    private var looping: String? = null
    private var takePlayer: MediaPlayer? = null
    private var playingTake: Take? = null
    private var recorder: TakeRecorder? = null
    private var recFile: File? = null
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

    init {
        view.addView(listBox)
        view.addView(songBox)

        // ----- List -----
        val head = panel()
        val titleRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        titleRow.addView(text("השירים שלי", 24f, Palette.SONG, true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        titleRow.addView(accentButton("+  שיר חדש") { newSong() }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(44)))
        head.addView(titleRow)
        head.addView(text("בית, פזמון ו-C part: אקורדים, מילים, הקלטות ורעיונות למהלכים", 13f, Palette.MUTED), lp(6))
        val search = EditText(act).apply {
            hint = "🔍  חיפוש לפי שם, סולם או אקורד"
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
        storageText.text = "${all.size} שירים · ${mb(store.totalBytes())} בטלפון (הקלטות בפורמט דחוס, כ-0.35MB לדקה)"
        if (all.isEmpty()) {
            rowsBox.addView(panel().apply {
                addView(text("עדיין אין שירים. לחץ \"+ שיר חדש\" כדי להתחיל: הקלט ריף, רשום את מהלך הבית, וקבל רעיונות לפזמון.", 15f, Palette.TEXT))
            })
            return
        }
        val list = if (query.isEmpty()) all else all.filter { matches(it, query) }
        val df = SimpleDateFormat("d/M/yy", Locale.getDefault())
        for (s in list) {
            val k = s.key
            val spl = k?.spelling ?: Spelling.NEUTRAL
            val row = panel().apply { setOnClickListener { open(s) } }
            row.addView(text(s.name, 18f, Palette.TEXT, true))
            val parts = ArrayList<String>()
            k?.let { parts.add(it.name()) }
            parts.add("${s.bpm} BPM")
            if (s.takes.isNotEmpty()) parts.add("${s.takes.size} הקלטות")
            parts.add(df.format(Date(s.updated)))
            row.addView(text(parts.joinToString("  ·  "), 13f, Palette.MUTED), lp(2))
            val prog = s.sections.filter { it.chords.isNotEmpty() }.joinToString("   ") { sec ->
                "${sec.kind.hebrew}: " + sec.chords.joinToString(" ") { it.name(spl) }
            }
            if (prog.isNotEmpty()) row.addView(text(prog, 14f, Palette.SONG), lp(6))
            rowsBox.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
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

    private fun save() {
        song?.let { store.save(it) }
    }

    private fun renderSong() {
        val s = song ?: return
        songBox.removeAllViews()
        sectionChips.clear()
        sectionPlay.clear()

        // Header
        val head = panel()
        val top = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(button("→  כל השירים") { handleBack() }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(40)))
        top.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f))
        head.addView(top)
        titleText = text(s.name, 24f, Palette.SONG, true).apply { setOnClickListener { rename() } }
        head.addView(titleText, lp(10))
        head.addView(text("הקש על השם כדי לשנות אותו", 11f, Palette.MUTED))

        val row1 = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        keyButton = button("") { chooseKey() }
        row1.addView(keyButton, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) })
        instButton = button("") {
            s.instrument = 1 - s.instrument; save(); updateHeader()
            restartLoop()
        }
        row1.addView(instButton, LinearLayout.LayoutParams(WRAP_CONTENT, dp(42)))
        head.addView(row1, lp(12))

        val row2 = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_LTR }
        row2.addView(button("−") { setBpm(s.bpm - 2) }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f) }, LinearLayout.LayoutParams(dp(52), dp(42)))
        bpmText = text("", 18f, Palette.TEXT, true).apply {
            gravity = Gravity.CENTER
            setOnClickListener { askBpm() }
        }
        row2.addView(bpmText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row2.addView(button("+") { setBpm(s.bpm + 2) }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f) }, LinearLayout.LayoutParams(dp(52), dp(42)))
        head.addView(row2, lp(8))
        infoText = text("", 12f, Palette.MUTED)
        head.addView(infoText, lp(8))
        songBox.addView(head)

        // Sections
        for (kind in SectionKind.values()) songBox.addView(sectionCard(kind), lp(12))

        // Takes
        songBox.addView(takesCard(), lp(12))

        // Delete
        songBox.addView(button("מחק את השיר") { deleteSong() }.apply { setTextColor(Palette.MUTED) },
            LinearLayout.LayoutParams(MATCH_PARENT, dp(44)).apply { topMargin = dp(18) })
        updateHeader()
    }

    private fun updateHeader() {
        val s = song ?: return
        val k = s.key
        keyButton?.text = when {
            k == null -> "סולם: יזוהה לפי האקורדים"
            s.keyIsAuto -> "סולם: ${k.name()} (אוטומטי)"
            else -> "סולם: ${k.name()}"
        }
        instButton?.text = if (s.instrument == 0) "🎸 גיטרה" else "🎹 פסנתר"
        bpmText?.text = "${s.bpm} BPM"
        infoText?.text = "${s.takes.size} הקלטות · ${mb(store.bytes(s))}"
    }

    private fun rename() {
        val s = song ?: return
        val input = EditText(act).apply { setText(s.name); setSingleLine(true); setPadding(dp(20), dp(12), dp(20), dp(12)) }
        makeDialog().setTitle("שם השיר").setView(input)
            .setPositiveButton("שמור") { _, _ ->
                s.name = input.text.toString().trim().ifEmpty { s.name }
                save(); titleText?.text = s.name
            }
            .setNegativeButton("ביטול", null).show()
    }

    private fun setBpm(v: Int) {
        val s = song ?: return
        s.bpm = v.coerceIn(40, 220)
        save(); updateHeader(); restartLoop()
    }

    private fun askBpm() {
        val s = song ?: return
        val input = EditText(act).apply {
            setText(s.bpm.toString()); inputType = InputType.TYPE_CLASS_NUMBER; setSingleLine(true)
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        makeDialog().setTitle("טמפו (BPM)").setView(input)
            .setPositiveButton("שמור") { _, _ -> input.text.toString().toIntOrNull()?.let { setBpm(it) } }
            .setNegativeButton("ביטול", null).show()
    }

    private fun chooseKey() {
        val s = song ?: return
        val types = ScaleType.values()
        val labels = listOf("אוטומטי (לפי האקורדים)") + types.map { it.pickerLabel() }
        makeDialog().setTitle("סולם השיר").setItems(labels.toTypedArray()) { _, which ->
            if (which == 0) { s.manualKey = null; save(); updateHeader(); refreshAllSections() }
            else {
                val type = types[which - 1]
                val keys = (0 until 12).map { Key(it, type) }
                makeDialog().setTitle("${type.hebrew}: על איזה תו?")
                    .setItems(keys.map { it.spelling.name(it.tonic) }.toTypedArray()) { _, i ->
                        s.manualKey = keys[i]; save(); updateHeader(); refreshAllSections()
                    }.show()
            }
        }.show()
    }

    private fun deleteSong() {
        val s = song ?: return
        makeDialog().setTitle("למחוק את \"${s.name}\"?")
            .setMessage("השיר, האקורדים, המילים וכל ההקלטות שלו יימחקו.")
            .setPositiveButton("מחק") { _, _ ->
                stopAll(); store.delete(s); song = null
                songBox.visibility = View.GONE; listBox.visibility = View.VISIBLE; refreshList()
            }
            .setNegativeButton("ביטול", null).show()
    }

    // ---------- Sections ----------

    private fun sectionCard(kind: SectionKind): LinearLayout {
        val s = song!!
        val sec = s.section(kind)
        val card = panel()
        val head = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(text(kind.hebrew, 20f, Palette.SONG, true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val play = button("▶") { toggleSectionLoop(kind) }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f) }
        sectionPlay[kind] = play
        head.addView(play, LinearLayout.LayoutParams(dp(52), dp(40)).apply { marginEnd = dp(8) })
        head.addView(accentButton("💡 רעיונות") { showIdeas(kind) }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(40)))
        card.addView(head)

        val chips = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        sectionChips[kind] = chips
        card.addView(chips, lp(10))
        renderChords(kind)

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
                override fun afterTextChanged(e: Editable?) {
                    sec.text = e?.toString() ?: ""
                    scheduleSave()
                }
            })
        }
        card.addView(lyrics, lp(12))
        return card
    }

    private fun scheduleSave() {
        pendingSave?.let { ui.removeCallbacks(it) }
        val r = Runnable { save(); pendingSave = null }
        pendingSave = r
        ui.postDelayed(r, 800)
    }

    private fun flushText() {
        pendingSave?.let { ui.removeCallbacks(it); save(); pendingSave = null }
    }

    private fun refreshAllSections() {
        for (k in SectionKind.values()) renderChords(k)
    }

    private fun renderChords(kind: SectionKind) {
        val s = song ?: return
        val box = sectionChips[kind] ?: return
        val chords = s.section(kind).chords
        box.removeAllViews()
        val spl = sp()
        val items = chords.mapIndexed { i, c -> Triple(c.name(spl), { chordMenu(kind, i) }, false) } +
            listOf(Triple("+", { pickChord(null) { c -> chords.add(c); save(); renderChords(kind); updateHeader(); restartLoopIf(kind) } }, true))
        var row: LinearLayout? = null
        items.forEachIndexed { i, (label, click, plus) ->
            if (i % 4 == 0) {
                row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; layoutDirection = View.LAYOUT_DIRECTION_LTR }
                box.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
            }
            val chip = TextView(act).apply {
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(12), dp(2), dp(12))
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (plus) 20f else 17f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (plus) Palette.SONG else Palette.TEXT)
                background = if (plus) GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat(); setStroke(dp(2), Palette.SONG); setColor(Palette.SONG_SURFACE)
                } else rounded(Palette.SONG_SURFACE_2, 12)
                setOnClickListener { click() }
            }
            row!!.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        val rem = items.size % 4
        if (rem != 0) repeat(4 - rem) { row!!.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(3); marginEnd = dp(3) }) }
        if (chords.isEmpty()) box.addView(text("אין עדיין אקורדים. הוסף ב-+, קבל רעיונות ב-💡, או נתח הקלטה.", 13f, Palette.MUTED))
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

    /** Type a chord, or tap one of the chords that fit the song's key. */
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
        var row: LinearLayout? = null
        quick.toList().forEachIndexed { i, c ->
            if (i % 4 == 0) {
                row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; layoutDirection = View.LAYOUT_DIRECTION_LTR }
                box.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
            }
            row!!.addView(button(c.name(spl)) { done(c); dialog?.dismiss() }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f) },
                LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        val rem = quick.size % 4
        if (rem != 0) repeat(4 - rem) { row?.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f)) }
        dialog = makeDialog().setTitle(if (current == null) "הוספת אקורד" else "החלפת אקורד")
            .setView(ScrollView(act).apply { addView(box) })
            .setPositiveButton("אישור") { _, _ ->
                val c = ChordParser.parse(input.text.toString())
                if (c == null) toast("לא זיהיתי את האקורד") else done(c)
            }
            .setNegativeButton("ביטול", null).create()
        dialog.show()
    }

    // ---------- Loop playback ----------

    private fun toggleSectionLoop(kind: SectionKind) {
        val id = "sec:${kind.name}"
        if (looping == id) { stopLoop(); return }
        val s = song ?: return
        val chords = s.section(kind).chords
        if (chords.isEmpty()) { toast("הוסף אקורדים קודם"); return }
        startLoop(id, chords.toList())
    }

    private fun startLoop(id: String, chords: List<Chord>) {
        val s = song ?: return
        stopTake()
        looping = id
        val bpm = s.bpm
        val piano = s.instrument == 1
        player.playLoop { SynthMath.progressionLoop(chords, bpm, piano) }
        updatePlayButtons()
    }

    private fun stopLoop() {
        if (looping != null) player.stop()
        looping = null
        updatePlayButtons()
    }

    private fun restartLoop() {
        val id = looping ?: return
        if (id.startsWith("sec:")) {
            val kind = SectionKind.valueOf(id.removePrefix("sec:"))
            val chords = song?.section(kind)?.chords?.toList().orEmpty()
            if (chords.isEmpty()) stopLoop() else startLoop(id, chords)
        }
    }

    private fun restartLoopIf(kind: SectionKind) {
        if (looping == "sec:${kind.name}") restartLoop()
    }

    private fun updatePlayButtons() {
        for ((k, b) in sectionPlay) {
            val on = looping == "sec:${k.name}"
            b.text = if (on) "■" else "▶"
            b.background = rounded(if (on) Palette.SONG else Palette.SONG_SURFACE_2, 28)
            b.setTextColor(if (on) Palette.ON_SONG else Palette.TEXT)
        }
    }

    // ---------- Ideas ----------

    private fun showIdeas(kind: SectionKind) {
        val s = song ?: return
        val k = s.key
        if (k == null) {
            makeDialog().setTitle("צריך סולם")
                .setMessage("כדי להציע רעיונות צריך לדעת את סולם השיר. הוסף אקורדים לבית (או בחר סולם), ואז נסה שוב.")
                .setPositiveButton("בחר סולם") { _, _ -> chooseKey() }
                .setNegativeButton("סגור", null).show()
            return
        }
        val existing = s.sections.associate { it.kind to it.chords.toList() }
        val ideas = IdeaGen.ideas(k, kind, existing)
        val spl = k.spelling
        val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(8), dp(14), dp(8)); setBackgroundColor(Palette.SONG_BG) }
        box.addView(text("סולם ${k.name()} · ${s.bpm} BPM · ▶ משמיע בלופ", 13f, Palette.MUTED))
        val listBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        box.addView(listBox, lp(8))
        val playButtons = HashMap<Int, Button>()
        var shown = 0
        var dialog: AlertDialog? = null

        fun refreshIdeaButtons() {
            for ((i, b) in playButtons) {
                val on = looping == "idea:$i"
                b.text = if (on) "■" else "▶"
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
                val top = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                top.addView(text(idea.title, 16f, Palette.TEXT, true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                if (idea.eastern) top.addView(text(" מזרחי ", 12f, Palette.BG, true).apply { background = rounded(Palette.AMBER, 10); setPadding(dp(8), dp(2), dp(8), dp(2)) })
                card.addView(top)
                card.addView(text(idea.chords.joinToString("   ") { it.name(spl) }, 22f, Palette.SONG, true).apply {
                    textDirection = View.TEXT_DIRECTION_LTR; gravity = Gravity.START
                }, lp(6))
                card.addView(text(idea.why, 13f, Palette.MUTED), lp(4))
                val btns = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
                val play = button("▶") {
                    if (looping == "idea:$i") stopLoop() else startLoop("idea:$i", idea.chords)
                    refreshIdeaButtons()
                }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f) }
                playButtons[i] = play
                btns.addView(play, LinearLayout.LayoutParams(dp(56), dp(40)).apply { marginEnd = dp(8) })
                btns.addView(accentButton("השתמש ב${kind.hebrew}") {
                    val sec = s.section(kind)
                    fun apply() {
                        sec.chords.clear(); sec.chords.addAll(idea.chords); changed(kind)
                        stopLoop(); dialog?.dismiss()
                        toast("נוסף ל${kind.hebrew}")
                    }
                    if (sec.chords.isEmpty()) apply() else makeDialog().setTitle("להחליף את האקורדים ב${kind.hebrew}?")
                        .setMessage(sec.chords.joinToString(" ") { it.name(spl) } + "  ←  " + idea.chords.joinToString(" ") { it.name(spl) })
                        .setPositiveButton("החלף") { _, _ -> apply() }
                        .setNegativeButton("ביטול", null).show()
                }, LinearLayout.LayoutParams(0, dp(40), 1f))
                card.addView(btns, lp(10))
                listBox.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
            }
            shown = end
        }
        addMore()
        val more = button("עוד רעיונות") {}
        more.setOnClickListener { addMore(); if (shown >= ideas.size) more.visibility = View.GONE }
        if (shown >= ideas.size) more.visibility = View.GONE
        box.addView(more, LinearLayout.LayoutParams(MATCH_PARENT, dp(42)).apply { topMargin = dp(4) })
        box.addView(text("☪ ההצעות המסומנות \"מזרחי\" לוקחות אקורדים מחיג'אז, כורד ונהוונד הקרובים לסולם השיר.", 12f, Palette.MUTED), lp(10))
        dialog = makeDialog().setTitle("רעיונות ל${kind.hebrew}")
            .setView(ScrollView(act).apply { addView(box) })
            .setNegativeButton("סגור", null).create()
        dialog.setOnDismissListener { if (looping?.startsWith("idea:") == true) stopLoop() }
        dialog.show()
    }

    // ---------- Takes ----------

    private fun takesCard(): LinearLayout {
        val card = panel()
        val head = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(text("הקלטות", 20f, Palette.SONG, true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        recButton = accentButton("●  הקלט") { toggleRecording() }
        head.addView(recButton, LinearLayout.LayoutParams(WRAP_CONTENT, dp(42)))
        card.addView(head)
        card.addView(text("ריף, מהלך או זמזום לחן. נשמר דחוס (כ-0.35MB לדקה) עד שתמחק. \"נתח\" מזהה את האקורדים ומכניס אותם לחלק.", 12f, Palette.MUTED), lp(6))
        recPanel = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        recTime = text("0:00", 22f, Palette.SONG, true).apply { gravity = Gravity.CENTER; textDirection = View.TEXT_DIRECTION_LTR }
        recPanel!!.addView(recTime)
        recLevel = ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        recPanel!!.addView(recLevel, lp(4))
        card.addView(recPanel, lp(10))
        takesBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        card.addView(takesBox, lp(10))
        renderTakes()
        return card
    }

    private fun renderTakes() {
        val s = song ?: return
        val box = takesBox ?: return
        box.removeAllViews()
        if (s.takes.isEmpty()) { box.addView(text("אין עדיין הקלטות", 14f, Palette.MUTED)); return }
        val df = SimpleDateFormat("d/M HH:mm", Locale.getDefault())
        for (t in s.takes.sortedByDescending { it.created }) {
            val row = LinearLayout(act).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = rounded(Palette.SONG_SURFACE_2, 12)
            }
            val info = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
            info.addView(text(t.name, 16f, Palette.TEXT, true))
            info.addView(text(listOfNotNull(fmt(t.seconds), t.section?.hebrew, df.format(Date(t.created))).joinToString(" · "), 12f, Palette.MUTED))
            row.addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            val on = playingTake == t
            row.addView(button(if (on) "■" else "▶", if (on) Palette.SONG else Palette.SONG_SURFACE, if (on) Palette.ON_SONG else Palette.TEXT) { toggleTake(t) }.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            }, LinearLayout.LayoutParams(dp(48), dp(40)).apply { marginEnd = dp(6) })
            row.addView(button("נתח", Palette.SONG_SURFACE) { analyzeTake(t) }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(40)).apply { marginEnd = dp(6) })
            row.addView(button("⋮", Palette.SONG_SURFACE) { takeMenu(t) }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f) }, LinearLayout.LayoutParams(dp(40), dp(40)))
            box.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        }
    }

    private fun toggleRecording() {
        val r = recorder
        if (r != null && r.isRecording) { finishRecording(); return }
        requestMic { startRecording() }
    }

    private fun startRecording() {
        val s = song ?: return
        stopAll()
        releaseMic()
        val f = store.newTakeFile(s)
        val r = TakeRecorder(f) { sec, lvl ->
            recTime?.text = fmt(sec)
            recLevel?.progress = (lvl * 100).toInt()
            if (sec >= TakeRecorder.MAX_SECONDS) ui.post { finishRecording() }
        }
        val err = r.start()
        if (err != null) { toast(err); return }
        recorder = r
        recFile = f
        keepScreenOn(true)
        recPanel?.visibility = View.VISIBLE
        recButton?.text = "■  עצור"
    }

    private fun finishRecording() {
        val r = recorder ?: return
        val s = song
        val f = recFile
        val secs = r.stop()
        recorder = null
        recFile = null
        keepScreenOn(false)
        recPanel?.visibility = View.GONE
        recButton?.text = "●  הקלט"
        if (s == null || f == null || secs <= 0) { toast("ההקלטה קצרה מדי"); return }
        s.takes.add(Take(f.name, "טייק ${s.takes.size + 1}", System.currentTimeMillis(), secs, null))
        save(); renderTakes(); updateHeader()
        toast("נשמר: ${fmt(secs)} · ${mb(f.length())}")
    }

    private fun toggleTake(t: Take) {
        if (playingTake == t) { stopTake(); renderTakes(); return }
        val s = song ?: return
        stopTake()
        stopLoop()
        releaseMic()
        try {
            val mp = MediaPlayer()
            mp.setDataSource(store.takeFile(s, t).path)
            mp.prepare()
            mp.setOnCompletionListener { stopTake(); renderTakes() }
            mp.start()
            takePlayer = mp
            playingTake = t
        } catch (e: Exception) {
            toast("לא ניתן לנגן את ההקלטה")
        }
        renderTakes()
    }

    private fun stopTake() {
        takePlayer?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
        takePlayer = null
        playingTake = null
    }

    private fun takeMenu(t: Take) {
        val s = song ?: return
        makeDialog().setTitle(t.name)
            .setItems(arrayOf("שינוי שם", "שייך לחלק", "שמור עותק (למחשב / Drive)", "מחק")) { _, which ->
                when (which) {
                    0 -> {
                        val input = EditText(act).apply { setText(t.name); setSingleLine(true); setPadding(dp(20), dp(12), dp(20), dp(12)) }
                        makeDialog().setTitle("שם ההקלטה").setView(input)
                            .setPositiveButton("שמור") { _, _ -> t.name = input.text.toString().trim().ifEmpty { t.name }; save(); renderTakes() }
                            .setNegativeButton("ביטול", null).show()
                    }
                    1 -> {
                        val opts = listOf("ללא") + SectionKind.values().map { it.hebrew }
                        makeDialog().setTitle("שייך לחלק").setItems(opts.toTypedArray()) { _, i ->
                            t.section = if (i == 0) null else SectionKind.values()[i - 1]; save(); renderTakes()
                        }.show()
                    }
                    2 -> {
                        exportSource = store.takeFile(s, t)
                        act.startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "audio/mp4"
                            putExtra(Intent.EXTRA_TITLE, "${s.name} - ${t.name}.m4a")
                        }, REQ_EXPORT)
                    }
                    3 -> makeDialog().setTitle("למחוק את \"${t.name}\"?")
                        .setPositiveButton("מחק") { _, _ ->
                            if (playingTake == t) stopTake()
                            store.deleteTake(s, t); renderTakes(); updateHeader()
                        }
                        .setNegativeButton("ביטול", null).show()
                }
            }.show()
    }

    private fun analyzeTake(t: Take) {
        val s = song ?: return
        stopAll()
        val msg = text("מפענח את ההקלטה…", 15f, Palette.TEXT).apply { setPadding(dp(24), dp(16), dp(24), dp(16)) }
        val wait = makeDialog().setTitle("מנתח את \"${t.name}\"").setView(msg).setCancelable(false).create()
        wait.show()
        val src = store.takeFile(s, t)
        Thread {
            val tmp = File(act.cacheDir, "take_decode.pcm")
            val result = try {
                val pcm = TakeDecoder.decode(src, tmp) { p -> ui.post { msg.text = "מפענח… ${(p * 40).toInt()}%" } }
                SongRecorder.analyzePcm(pcm.file, 0, pcm.rate, false) { p -> ui.post { msg.text = "מזהה אקורדים… ${(40 + p * 60).toInt()}%" } }
            } catch (e: Exception) { null } finally { tmp.delete() }
            ui.post {
                wait.dismiss()
                if (result == null || result.chords.isEmpty()) { toast("לא זוהו אקורדים בהקלטה"); return@post }
                showAnalysis(t, result)
            }
        }.start()
    }

    private fun showAnalysis(t: Take, a: SongAnalysis) {
        val s = song ?: return
        val prog = Progressions.fromAnalysis(a)
        val k = a.mainKey
        val spl = k?.spelling ?: sp()
        val names = prog.joinToString("  ") { it.name(spl) }
        val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(12), dp(22), dp(4)) }
        box.addView(text(names, 26f, Palette.SONG, true).apply { textDirection = View.TEXT_DIRECTION_LTR; gravity = Gravity.START })
        box.addView(text("סולם: ${k?.name() ?: "לא זוהה"}", 14f, Palette.MUTED), lp(6))
        box.addView(text("להכניס את המהלך לחלק:", 14f, Palette.TEXT), lp(14))
        var dialog: AlertDialog? = null
        val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        for (kind in SectionKind.values()) {
            row.addView(accentButton(kind.hebrew) {
                val sec = s.section(kind)
                fun apply() {
                    sec.chords.clear(); sec.chords.addAll(prog)
                    if (t.section == null) t.section = kind
                    changed(kind); renderTakes(); dialog?.dismiss()
                    toast("נוסף ל${kind.hebrew}")
                }
                if (sec.chords.isEmpty()) apply() else makeDialog().setTitle("להחליף את האקורדים ב${kind.hebrew}?")
                    .setPositiveButton("החלף") { _, _ -> apply() }.setNegativeButton("ביטול", null).show()
            }, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        box.addView(row, lp(8))
        if (s.manualKey == null && k != null && s.key != k) {
            box.addView(button("קבע את סולם השיר ל-${k.name()}") { s.manualKey = k; save(); updateHeader(); refreshAllSections(); toast("הסולם נקבע") },
                LinearLayout.LayoutParams(MATCH_PARENT, dp(42)).apply { topMargin = dp(10) })
        }
        dialog = makeDialog().setTitle("זוהה ב\"${t.name}\"").setView(box).setNegativeButton("סגור", null).create()
        dialog.show()
    }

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
        stopLoop()
        stopTake()
        if (song != null) renderTakes()
    }

    companion object {
        const val REQ_EXPORT = 51
    }
}
