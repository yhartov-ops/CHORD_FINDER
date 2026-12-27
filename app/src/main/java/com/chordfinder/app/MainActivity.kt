package com.chordfinder.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val tracker = HarmonyTracker(AudioCapture.HOP.toDouble() / AudioCapture.SAMPLE_RATE)
    private lateinit var capture: AudioCapture
    private val player = Player()

    // Analysis objects used on the capture thread
    private val extractor = ChromaExtractor(AudioCapture.SAMPLE_RATE, AudioCapture.SIZE)
    private val pitchDetector = PitchDetector(AudioCapture.SAMPLE_RATE, TUNER_SIZE)
    private val tunerBuf = FloatArray(TUNER_SIZE)
    private val tunerState = TunerState()

    @Volatile private var tunerMode = false
    /** The user pressed "start listening" on the chords page. */
    private var analyzerListening = false

    private lateinit var analyzerPage: LinearLayout
    private lateinit var tunerPage: TunerPage
    private lateinit var recordPage: RecordPage
    private lateinit var tabRecord: Button
    private lateinit var songsPage: SongsPage
    private lateinit var tabSongs: Button
    private lateinit var songbookPage: SongbookPage
    private lateinit var tabBook: Button
    private lateinit var rootScroll: ScrollView
    /** 0 = live chords, 1 = record & analyse, 2 = tuner */
    private var mode = 0
    private var pendingMic: (() -> Unit)? = null
    private lateinit var tabAnalyzer: Button
    private lateinit var tabTuner: Button
    private var chipsLive: Chord? = null

    /** Chord the user picked (from the list or the search box); null = follow the live chord. */
    private var selectedChord: Chord? = null
    private var selectedSpelling: Spelling? = null
    private var showSevenths = false
    private var moreVoicings = false

    private var chipsKey: Key? = null
    private var chipsSevenths = false
    private var chipsSelected: Chord? = null
    private var shownChord: Chord? = null
    private var shownMore = false
    private var shownSpellingKey: Key? = null

    private lateinit var listenButton: Button
    private lateinit var statusText: TextView
    private val stabilityButtons = HashMap<Stability, Button>()
    private lateinit var chordText: TextView
    private lateinit var chordSub: TextView
    private lateinit var historyText: TextView
    private lateinit var keyText: TextView
    private lateinit var keySub: TextView
    private lateinit var scaleNotesText: TextView
    private lateinit var quarterNote: TextView
    private lateinit var scalePiano: PianoView
    private lateinit var chromaView: ChromaView
    private lateinit var triadsButton: Button
    private lateinit var seventhsButton: Button
    private lateinit var chipsBox: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var searchError: TextView
    private lateinit var detailTitle: TextView
    private lateinit var detailSub: TextView
    private lateinit var detailPiano: PianoView
    private lateinit var guitarLabel: TextView
    private lateinit var guitarGrid: LinearLayout
    private lateinit var moreButton: Button
    private lateinit var soundRow: LinearLayout
    private var currentVoicing: GuitarVoicing? = null
    private var currentDetailChord: Chord? = null

    private val prefs by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val theme = Theme.values().firstOrNull { it.name == prefs.getString("theme", null) } ?: Theme.NIGHT
        Palette.apply(theme)
        tracker.stability = Stability.values().firstOrNull { it.name == prefs.getString("stability", null) } ?: Stability.SONG
        tracker.autoOtherScales = prefs.getBoolean("autoOther", false)
        if (Palette.light) {
            var flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            if (android.os.Build.VERSION.SDK_INT >= 26) flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = flags
        }
        window.statusBarColor = Palette.BG
        window.navigationBarColor = Palette.BG
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        volumeControlStream = AudioManager.STREAM_MUSIC
        capture = AudioCapture(
            onWindow = { w -> onAudio(w) },
            onError = { msg ->
                runOnUiThread {
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    analyzerListening = false
                    updateListenButton()
                }
            }
        )
        // The temporary song recording never outlives a visit to the app
        if (savedInstanceState == null) SongRecorder.deleteTemp(this)
        setContentView(buildUi())
        refresh()
        handleShare(intent)
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /** Chords or a link shared from a browser or a chord-site app: open them in the songbook. */
    private fun handleShare(i: android.content.Intent?) {
        if (i?.action != android.content.Intent.ACTION_SEND) return
        val text = i.getStringExtra(android.content.Intent.EXTRA_TEXT) ?: return
        val subject = i.getStringExtra(android.content.Intent.EXTRA_SUBJECT)
        i.action = null
        tabBook.post {
            setMode(4)
            songbookPage.importText(text, "", Regex("https?://\\S+").find(text)?.value ?: "", subject)
        }
    }

    @Deprecated("Activity results for backup and restore")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (!recordPage.onActivityResult(requestCode, resultCode, data) && !songsPage.onActivityResult(requestCode, resultCode, data))
            songbookPage.onActivityResult(requestCode, resultCode, data)
    }

    @Deprecated("Back from a song page returns to the song list")
    override fun onBackPressed() {
        if (mode == 3 && songsPage.handleBack()) return
        if (mode == 4 && songbookPage.handleBack()) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onPause() {
        super.onPause()
        recordPage.pause()
        songsPage.pause()
        songbookPage.pause()
        player.stop()
        if (capture.isRunning) capture.stop()
        analyzerListening = false
        updateListenButton()
    }

    override fun onResume() {
        super.onResume()
        if (tunerMode && hasMic()) capture.start()
    }

    /** Runs on the capture thread. */
    private fun onAudio(w: FloatArray) {
        if (player.isPlaying()) return
        if (tunerMode) {
            System.arraycopy(w, w.size - TUNER_SIZE, tunerBuf, 0, TUNER_SIZE)
            val inst = tunerPage.instrument
            val r = pitchDetector.detect(tunerBuf, inst.minHz, inst.maxHz)
            val now = System.currentTimeMillis()
            runOnUiThread {
                tunerState.add(r, now, pitchDetector.a4)
                tunerPage.show(tunerState.reading, tunerState.nearestString(tunerPage.instrument))
            }
        } else if (analyzerListening) {
            val frame = extractor.process(w)
            runOnUiThread {
                tracker.add(frame)
                chromaView.update(frame.chroma, frame.levelDb)
                refresh()
            }
        }
    }

    private fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun setMode(m: Int) {
        if ((m != 1 && recordPage.isBusy) || (m != 3 && songsPage.isBusy)) {
            Toast.makeText(this, "עצור קודם את ההקלטה", Toast.LENGTH_SHORT).show()
            return
        }
        mode = m
        tunerMode = m == 2
        setTabs()
        analyzerPage.visibility = if (m == 0) View.VISIBLE else View.GONE
        recordPage.view.visibility = if (m == 1) View.VISIBLE else View.GONE
        tunerPage.view.visibility = if (m == 2) View.VISIBLE else View.GONE
        songsPage.view.visibility = if (m == 3) View.VISIBLE else View.GONE
        songbookPage.view.visibility = if (m == 4) View.VISIBLE else View.GONE
        val bg = when (m) { 3 -> Palette.SONG_BG; 4 -> Palette.BOOK_BG; else -> Palette.BG }
        rootScroll.setBackgroundColor(bg)
        window.statusBarColor = bg
        if (m != 4) songbookPage.pause() else songbookPage.refreshList()
        if (m != 1) recordPage.pause()
        if (m != 3) songsPage.pause() else songsPage.refreshList()
        if (m == 2) {
            player.stop()
            if (!hasMic()) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC_TUNER)
                return
            }
            capture.start()
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            if (m == 1) analyzerListening = false
            if (!analyzerListening) {
                capture.stop()
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            updateListenButton()
        }
    }

    /** Chord card: piano, three guitar fingerings, and sound. */
    private fun showChordDialog(chord: Chord, sp: Spelling) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setBackgroundColor(Palette.SURFACE)
        }
        box.addView(text(chord.name(sp), 34f, Palette.AMBER).apply {
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            textDirection = View.TEXT_DIRECTION_LTR
        })
        box.addView(text(chord.quality.hebrew + "   ·   " + chord.pitchClasses().joinToString("  ") { sp.name(it) }, 14f, Palette.MUTED))
        val piano = PianoView(this).apply {
            spelling = sp
            rootPc = chord.root
            chordNotes = chord.quality.intervals.map { chord.root + it }.map { if (it > 23) it - 12 else it }
        }
        box.addView(piano, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        box.addView(text("גיטרה · הקשה לשמיעה · שתי אצבעות או לחיצה ארוכה להגדלה", 13f, Palette.MUTED), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutDirection = View.LAYOUT_DIRECTION_LTR }
        val vs = GuitarChords.voicings(chord, 3)
        vs.forEachIndexed { i, v -> row.addView(GuitarView(this).apply {
            spelling = sp; rootPc = chord.root; voicing = v
            setOnClickListener { playGuitar(v) }
            val zoom = { GuitarZoom.show(this@MainActivity, chord, vs, i, sp) { playGuitar(it) } }
            onPinch = zoom
            setOnLongClickListener { zoom(); true }
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) }
        repeat(3 - vs.size) { row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f)) }
        box.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        val sound = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sound.addView(smallButton("▶  גיטרה") { vs.firstOrNull()?.let { playGuitar(it) } }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) })
        sound.addView(smallButton("▶  פסנתר") { playPianoChord(chord) }, LinearLayout.LayoutParams(0, dp(44), 1f))
        box.addView(sound, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        val d = dialog().setView(ScrollView(this).apply { addView(box) }).setPositiveButton("סגור", null).create()
        d.setOnDismissListener { player.stop() }
        d.show()
    }

    // ---------- Listening ----------

    private fun toggleListening() {
        if (analyzerListening) {
            analyzerListening = false
            capture.stop()
        } else {
            if (!hasMic()) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
                return
            }
            analyzerListening = true
            capture.start()
        }
        updateListenButton()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            Toast.makeText(this, "בלי הרשאת מיקרופון אפשר רק לבחור סולם ידנית ולחפש אקורדים", Toast.LENGTH_LONG).show()
            return
        }
        when (requestCode) {
            REQ_MIC -> { analyzerListening = true; capture.start(); updateListenButton() }
            REQ_MIC_TUNER -> if (tunerMode) setMode(2)
            REQ_MIC_REC -> { pendingMic?.invoke(); pendingMic = null }
        }
    }

    private fun updateListenButton() {
        val on = analyzerListening
        listenButton.text = if (on) "עצור האזנה" else "התחל להאזין"
        listenButton.background = pill(if (on) Palette.SURFACE_2 else Palette.AMBER)
        listenButton.setTextColor(if (on) Palette.TEXT else Palette.BG)
        statusText.text = if (on) "מאזין. נגן או השמע מוזיקה ליד הטלפון." else "ההאזנה כבויה"
        if (on || tunerMode) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun dialog() = AlertDialog.Builder(
        this,
        if (Palette.light) android.R.style.Theme_Material_Light_Dialog_Alert else android.R.style.Theme_Material_Dialog_Alert
    )

    private fun openSettings() {
        val auto = tracker.autoOtherScales
        val items = arrayOf(
            "ערכת צבעים…",
            "זיהוי אוטומטי של מקאמים ומודוסים: " + if (auto) "פועל" else "כבוי",
            "מנוע ניתוח שיר שלם: " + if (prefs.getString("engine", Engines.CHORDFINDER) == Engines.TUNEBOX) "TuneBox" else "ChordFinder"
        )
        dialog()
            .setTitle("הגדרות · גרסה " + (try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "?" }) + " · חתימה " + signatureId())
            .setItems(items) { _, which ->
                when (which) {
                    0 -> chooseTheme()
                    1 -> {
                        tracker.autoOtherScales = !auto
                        prefs.edit().putBoolean("autoOther", !auto).apply()
                        Toast.makeText(this,
                            if (!auto) "הזיהוי האוטומטי יכלול גם מקאמים ומודוסים"
                            else "הזיהוי האוטומטי יבחר רק בין מז'ור למינור. מקאמים זמינים בבחירה ידנית.",
                            Toast.LENGTH_LONG).show()
                    }
                    2 -> {
                        val tb = prefs.getString("engine", Engines.CHORDFINDER) == Engines.TUNEBOX
                        dialog().setTitle("מנוע ניתוח שיר שלם")
                            .setSingleChoiceItems(arrayOf(
                                "ChordFinder (מומלץ: מזהה גם מקאמים, דיוק גבוה יותר בבדיקות)",
                                "TuneBox (המנוע מנגן TuneBox, להשוואה)"), if (tb) 1 else 0) { d, w ->
                                prefs.edit().putString("engine", if (w == 1) Engines.TUNEBOX else Engines.CHORDFINDER).apply()
                                d.dismiss()
                                Toast.makeText(this, "חל על הניתוח הבא, של הקלטה או של שיר מהטלפון", Toast.LENGTH_SHORT).show()
                            }.setNegativeButton("ביטול", null).show()
                    }
                }
            }
            .setNegativeButton("סגור", null)
            .show()
    }

    private fun chooseTheme() {
        val themes = Theme.values()
        val current = Theme.values().indexOfFirst { it.name == prefs.getString("theme", null) }.coerceAtLeast(0)
        dialog()
            .setTitle("ערכת צבעים")
            .setSingleChoiceItems(themes.map { it.hebrew }.toTypedArray(), current) { d, which ->
                prefs.edit().putString("theme", themes[which].name).apply()
                d.dismiss()
                if (which != current) recreate()
            }
            .setNegativeButton("סגור", null)
            .show()
    }

    private fun setStability(s: Stability) {
        tracker.stability = s
        prefs.edit().putString("stability", s.name).apply()
        for ((st, b) in stabilityButtons) {
            val on = st == s
            b.background = pill(if (on) Palette.TEAL else Palette.SURFACE_2)
            b.setTextColor(if (on) Palette.BG else Palette.TEXT)
        }
    }

    // ---------- Key selection ----------

    private class PickerRow(val label: String, val type: ScaleType?, val header: Boolean)

    private fun chooseKey() {
        val rows = ArrayList<PickerRow>()
        rows.add(PickerRow("זיהוי אוטומטי", null, false))
        for (g in ScaleGroup.values()) {
            rows.add(PickerRow(g.hebrew, null, true))
            for (t in ScaleType.values()) if (t.group == g) rows.add(PickerRow(t.pickerLabel(), t, false))
        }
        val adapter = object : BaseAdapter() {
            override fun getCount() = rows.size
            override fun getItem(position: Int) = rows[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun areAllItemsEnabled() = false
            override fun isEnabled(position: Int) = !rows[position].header
            override fun getViewTypeCount() = 2
            override fun getItemViewType(position: Int) = if (rows[position].header) 1 else 0
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val r = rows[position]
                val tv = (convertView as? TextView) ?: TextView(this@MainActivity)
                tv.text = r.label
                if (r.header) {
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    tv.setTextColor(Palette.AMBER)
                    tv.typeface = Typeface.DEFAULT_BOLD
                    tv.setPadding(dp(24), dp(18), dp(24), dp(6))
                } else {
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                    tv.setTextColor(Palette.TEXT)
                    tv.typeface = Typeface.DEFAULT
                    tv.setPadding(dp(24), dp(12), dp(24), dp(12))
                }
                return tv
            }
        }
        dialog()
            .setTitle("בחר סולם")
            .setAdapter(adapter) { _, which ->
                val r = rows[which]
                if (r.header) return@setAdapter
                val t = r.type
                if (t == null) {
                    tracker.lockedKey = null
                    selectedChord = null
                    refresh()
                } else chooseTonic(t)
            }
            .show()
    }

    private fun chooseTonic(type: ScaleType) {
        val keys = (0 until 12).map { Key(it, type) }
        val labels = keys.map { it.spelling.name(it.tonic) }
        dialog()
            .setTitle("${type.hebrew}: על איזה תו?")
            .setItems(labels.toTypedArray()) { _, which ->
                tracker.lockedKey = keys[which]
                selectedChord = null
                refresh()
            }
            .show()
    }

    private fun resetAnalysis() {
        tracker.reset()
        selectedChord = null
        chromaView.update(DoubleArray(12), -100.0)
        refresh()
    }

    // ---------- Sound ----------

    private fun playScale() {
        val key = tracker.key
        if (key == null) {
            Toast.makeText(this, "אין עדיין סולם. השמע מוזיקה או בחר סולם.", Toast.LENGTH_SHORT).show()
            return
        }
        player.play { SynthMath.scale(key) }
    }

    private fun playGuitar(v: GuitarVoicing) = player.play { SynthMath.guitarChord(v) }

    private fun playPianoChord(c: Chord) = player.play { SynthMath.pianoChord(c) }

    /** The first 6 hex digits of the app's signing certificate (SHA-256), as in the release name. */
    @Suppress("DEPRECATION")
    private fun signatureId(): String = try {
        val sig = packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.GET_SIGNATURES).signatures?.firstOrNull()
        if (sig == null) "?" else java.security.MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
            .take(3).joinToString("") { "%02X".format(it) }
    } catch (e: Exception) { "?" }

    // ---------- Chord search ----------

    private fun searchChord() {
        val text = searchInput.text.toString()
        val chord = ChordParser.parse(text)
        if (chord == null) {
            searchError.visibility = View.VISIBLE
            searchError.text = if (text.isBlank()) "הקלד שם אקורד, למשל Am או F#7"
            else "לא זיהיתי את \"$text\". דוגמאות: Am, F#7, B♭maj7, A5, Cdim, Gsus4, Em7b5, D9, C/G. במול: כפתור ♭ או האות b (Bb5)"
            return
        }
        searchError.visibility = View.GONE
        val afterLetter = ChordParser.normalize(text).drop(1)
        selectedSpelling = when {
            afterLetter.startsWith("b") || afterLetter.startsWith("♭") -> Spelling(emptyMap(), true)
            afterLetter.startsWith("#") || afterLetter.startsWith("♯") -> Spelling(emptyMap(), false)
            else -> null
        }
        selectedChord = chord
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(searchInput.windowToken, 0)
        searchInput.clearFocus()
        refresh()
    }

    // ---------- Rendering ----------

    private fun refresh() {
        val key = tracker.key
        val sp = key?.spelling ?: Spelling.NEUTRAL
        val scale = key?.scale()?.toSet() ?: emptySet()

        // Key
        if (key == null) {
            val guess = tracker.tentativeKey
            if (analyzerListening && tracker.heardSeconds > 0.5) {
                val pct = (tracker.keyProgress * 100).toInt()
                keyText.text = "מזהה סולם… $pct%"
                keySub.text = if (guess != null) "ניחוש ראשוני: ${guess.name()}. הסולם יוצג אחרי כ-12 שניות של מוזיקה." else "ממתין למוזיקה"
            } else {
                keyText.text = "—"
                keySub.text = "השמע מוזיקה, או בחר סולם ידנית"
            }
            scaleNotesText.text = ""
            quarterNote.visibility = View.GONE
        } else {
            keyText.text = key.name()
            val desc = if (key.type.description.isNotEmpty()) key.type.description else ""
            keySub.text = if (tracker.lockedKey != null) {
                listOf(desc, "נבחר ידנית").filter { it.isNotEmpty() }.joinToString("   ·   ")
            } else {
                val r = tracker.keyRanking
                val alt = r.firstOrNull { it.key != key }?.key?.name()
                listOf(desc, if (alt != null) "חלופה: $alt" else "")
                    .filter { it.isNotEmpty() }.joinToString("   ·   ")
            }
            scaleNotesText.text = "תווי הסולם:  " + key.scaleText()
            quarterNote.visibility = if (key.type.quarterFlat.isEmpty()) View.GONE else View.VISIBLE
        }
        scalePiano.spelling = sp
        scalePiano.scalePcs = scale
        chromaView.spelling = sp
        chromaView.scalePcs = scale

        // Current chord
        val current = tracker.currentChord?.chord
        if (current == null) {
            chordText.text = "—"
            chordSub.text = if (capture.isRunning) "מחכה לאקורד ברור" else "האקורד שנשמע יופיע כאן"
        } else {
            chordText.text = current.name(sp)
            val numeral = key?.numeralOf(current)
            chordSub.text = current.quality.hebrew + if (numeral != null) "   ·   דרגה $numeral בסולם" else "   ·   מחוץ לסולם"
        }
        historyText.text = tracker.history.takeLast(8).joinToString("  ›  ") { it.name(sp) }
        historyText.visibility = if (tracker.history.isEmpty()) View.GONE else View.VISIBLE

        // Chips
        triadsButton.background = pill(if (!showSevenths) Palette.TEAL else Palette.SURFACE_2)
        triadsButton.setTextColor(if (!showSevenths) Palette.BG else Palette.TEXT)
        seventhsButton.background = pill(if (showSevenths) Palette.TEAL else Palette.SURFACE_2)
        seventhsButton.setTextColor(if (showSevenths) Palette.BG else Palette.TEXT)
        if (key != chipsKey || showSevenths != chipsSevenths || selectedChord != chipsSelected || current != chipsLive) buildChips(key, current)

        // Detail: the picked chord, or follow the live chord
        val detail = selectedChord ?: current
        if (detail != shownChord || moreVoicings != shownMore || key != shownSpellingKey) {
            showDetail(detail, key)
        }
    }

    private fun buildChips(key: Key?, live: Chord?) {
        chipsLive = live
        chipsKey = key
        chipsSevenths = showSevenths
        chipsSelected = selectedChord
        chipsBox.removeAllViews()
        if (key == null) {
            chipsBox.addView(text("כשיזוהה סולם (או תבחר אחד) יופיעו כאן האקורדים שמתאימים לו. האקורד שמתנגן יודגש בטורקיז.", 14f, Palette.MUTED))
            return
        }
        val items = key.diatonic()
        var row: LinearLayout? = null
        items.forEachIndexed { i, (numeral, triad, seventh) ->
            if (i % 4 == 0) {
                row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutDirection = View.LAYOUT_DIRECTION_LTR
                }
                chipsBox.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
            }
            val chord = if (showSevenths) seventh else triad
            val isSel = chord == selectedChord
            val isLive = live != null && (live == triad || live == seventh)
            val chip = TextView(this).apply {
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(10), dp(2), dp(10))
                text = "${chord.name(key.spelling)}\n$numeral"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(if (isSel || isLive) Palette.BG else Palette.TEXT)
                typeface = Typeface.DEFAULT_BOLD
                background = rounded(when {
                    isSel -> Palette.AMBER
                    isLive -> Palette.TEAL
                    else -> Palette.SURFACE_2
                }, 12f)
                setOnClickListener {
                    if (selectedChord == chord) {
                        selectedChord = null
                    } else {
                        selectedChord = chord
                        selectedSpelling = null
                    }
                    refresh()
                }
            }
            row!!.addView(chip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginStart = dp(4); marginEnd = dp(4)
            })
        }
        val remainder = items.size % 4
        if (remainder != 0) repeat(4 - remainder) {
            row!!.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(4); marginEnd = dp(4) })
        }
    }

    private fun showDetail(chord: Chord?, key: Key?) {
        shownChord = chord
        shownMore = moreVoicings
        shownSpellingKey = key
        guitarGrid.removeAllViews()
        if (chord == null) {
            detailTitle.text = "בחר אקורד"
            detailSub.text = "חפש אקורד למעלה, הקש על אקורד ברשימה, או השמע מוזיקה והאקורד שנשמע יוצג כאן"
            detailPiano.chordNotes = emptyList()
            detailPiano.visibility = View.GONE
            guitarLabel.visibility = View.GONE
            moreButton.visibility = View.GONE
            soundRow.visibility = View.GONE
            currentVoicing = null
            currentDetailChord = null
            return
        }
        val sp = if (chord == selectedChord && selectedSpelling != null) selectedSpelling!!
                 else key?.spelling ?: Spelling.NEUTRAL
        detailPiano.visibility = View.VISIBLE
        guitarLabel.visibility = View.VISIBLE
        detailTitle.text = chord.name(sp)
        val notes = chord.pitchClasses().joinToString("  ") { sp.name(it) }
        val numeral = key?.numeralOf(chord)
        val follow = if (selectedChord == null) "   ·   עוקב אחרי ההאזנה" else ""
        detailSub.text = "${chord.quality.hebrew}   ·   $notes" +
            (if (numeral != null) "   ·   $numeral" else "") + follow

        detailPiano.spelling = sp
        detailPiano.rootPc = chord.root
        detailPiano.chordNotes = chord.quality.intervals.map { chord.root + it }.map { if (it > 23) it - 12 else it }

        val all = GuitarChords.voicings(chord, 6)
        val shown = if (moreVoicings) all else all.take(3)
        var row: LinearLayout? = null
        shown.forEachIndexed { i, v ->
            if (i % 3 == 0) {
                row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutDirection = View.LAYOUT_DIRECTION_LTR
                }
                guitarGrid.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            val g = GuitarView(this).apply {
                spelling = sp
                rootPc = chord.root
                voicing = v
                setOnClickListener { playGuitar(v) }
                val zoom = { GuitarZoom.show(this@MainActivity, chord, all, i, sp) { playGuitar(it) } }
                onPinch = zoom
                setOnLongClickListener { zoom(); true }
            }
            row!!.addView(g, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        val rem = shown.size % 3
        if (rem != 0) repeat(3 - rem) { row!!.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f)) }
        currentVoicing = all.firstOrNull()
        currentDetailChord = chord
        soundRow.visibility = View.VISIBLE
        moreButton.visibility = if (all.size > 3) View.VISIBLE else View.GONE
        moreButton.text = if (moreVoicings) "פחות אצבועים" else "עוד אצבועים"
    }

    // ---------- Layout ----------

    private fun buildUi(): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(32))
        }
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabAnalyzer = smallButton("האזנה") { setMode(0) }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); setSingleLine(true) }
        tabRecord = smallButton("ניתוח") { setMode(1) }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); setSingleLine(true) }
        tabSongs = smallButton("השירים שלי") { setMode(3) }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); setSingleLine(true); typeface = Typeface.DEFAULT_BOLD }
        tabTuner = smallButton("טיונר") { setMode(2) }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); setSingleLine(true) }
        tabBook = smallButton("ספר השירים") { setMode(4) }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); setSingleLine(true); typeface = Typeface.DEFAULT_BOLD }
        // Row 1: listening tools. Row 2: your own songs (violet) and the songbook (green).
        tabs.addView(tabAnalyzer, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(4) })
        tabs.addView(tabRecord, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(4) })
        tabs.addView(tabTuner, LinearLayout.LayoutParams(0, dp(44), 1f))
        tabs.addView(smallButton("⚙") { openSettings() }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f) },
            LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(4) })
        outer.addView(tabs)
        val tabs2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabs2.addView(tabSongs, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(4) })
        tabs2.addView(tabBook, LinearLayout.LayoutParams(0, dp(44), 1f))
        outer.addView(tabs2, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        analyzerPage = root
        outer.addView(root, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        tunerPage = TunerPage(this) { midi ->
            player.play { SynthMath.guitarNote(midi) }
        }
        outer.addView(tunerPage.view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })
        recordPage = RecordPage(
            this,
            requestMic = { then ->
                if (hasMic()) then() else {
                    pendingMic = then
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC_REC)
                }
            },
            releaseMic = {
                analyzerListening = false
                capture.stop()
                player.stop()
                updateListenButton()
            },
            keepScreenOn = { on ->
                if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            },
            showChord = { c, sp -> showChordDialog(c, sp) },
            allowOtherScales = { tracker.autoOtherScales },
            engine = { prefs.getString("engine", Engines.CHORDFINDER) ?: Engines.CHORDFINDER },
            makeDialog = { dialog() }
        )
        recordPage.view.visibility = View.GONE
        outer.addView(recordPage.view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })
        songsPage = SongsPage(
            this,
            player = player,
            requestMic = { then ->
                if (hasMic()) then() else {
                    pendingMic = then
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC_REC)
                }
            },
            releaseMic = {
                analyzerListening = false
                capture.stop()
                updateListenButton()
            },
            keepScreenOn = { on ->
                if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            },
            showChord = { c, sp -> showChordDialog(c, sp) },
            makeDialog = { dialog() }
        )
        songsPage.view.visibility = View.GONE
        outer.addView(songsPage.view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })
        songbookPage = SongbookPage(
            this,
            requestMic = { then ->
                if (hasMic()) then() else {
                    pendingMic = then
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC_REC)
                }
            },
            releaseMic = {
                analyzerListening = false
                capture.stop()
                player.stop()
                updateListenButton()
            },
            keepScreenOn = { on ->
                if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            },
            showChord = { c, sp -> showChordDialog(c, sp) },
            makeDialog = { dialog() },
            scrollBy = { dy ->
                val can = rootScroll.canScrollVertically(1)
                if (can) rootScroll.scrollBy(0, dy)
                can
            },
            scrollTop = { rootScroll.post { rootScroll.scrollTo(0, 0) } }
        )
        songbookPage.view.visibility = View.GONE
        outer.addView(songbookPage.view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })

        listenButton = Button(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            setOnClickListener { toggleListening() }
        }
        root.addView(listenButton, LinearLayout.LayoutParams(MATCH_PARENT, dp(56)).apply { topMargin = dp(12) })
        statusText = text("", 13f, Palette.MUTED).apply { gravity = Gravity.CENTER }
        root.addView(statusText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })

        // Stability selector
        val stabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        stabRow.addView(text("מצב:", 13f, Palette.MUTED), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) })
        for (s in Stability.values()) {
            val b = smallButton(s.hebrew) { setStability(s) }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); setSingleLine(true) }
            stabilityButtons[s] = b
            stabRow.addView(b, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        root.addView(stabRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        setStability(tracker.stability)

        // Current chord: the large, central element
        val now = panel()
        chordText = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 84f)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            setTextColor(Palette.AMBER)
            textDirection = View.TEXT_DIRECTION_LTR
            setOnClickListener { selectedChord = null; refresh() }
        }
        now.addView(chordText)
        chordSub = text("", 15f, Palette.TEXT).apply { gravity = Gravity.CENTER }
        now.addView(chordSub)
        historyText = text("", 14f, Palette.MUTED).apply {
            gravity = Gravity.CENTER
            textDirection = View.TEXT_DIRECTION_LTR
        }
        now.addView(historyText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        root.addView(now, panelParams())

        // Key
        val keyPanel = panel()
        keyPanel.addView(text("סולם", 13f, Palette.MUTED))
        keyText = text("", 30f, Palette.TEXT).apply { typeface = Typeface.DEFAULT_BOLD }
        keyPanel.addView(keyText)
        keySub = text("", 14f, Palette.MUTED)
        keyPanel.addView(keySub)
        val keyButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        keyButtons.addView(smallButton("בחר סולם") { chooseKey() }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) })
        keyButtons.addView(smallButton("התחל זיהוי מחדש") { resetAnalysis() }, LinearLayout.LayoutParams(0, dp(44), 1f))
        keyPanel.addView(keyButtons, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        scaleNotesText = text("", 15f, Palette.TEXT).apply { textDirection = View.TEXT_DIRECTION_LTR; gravity = Gravity.START }
        keyPanel.addView(scaleNotesText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })
        quarterNote = text("↓ = התו נמוך ברבע טון. בגיטרה ובפסנתר מנגנים את התו הקרוב, והאקורדים בנויים לפיו.", 13f, Palette.MUTED)
        keyPanel.addView(quarterNote, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })
        scalePiano = PianoView(this)
        keyPanel.addView(scalePiano, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        keyPanel.addView(smallButton("▶  השמע את הסולם בפסנתר") { playScale() },
            LinearLayout.LayoutParams(MATCH_PARENT, dp(44)).apply { topMargin = dp(10) })
        root.addView(keyPanel, panelParams())

        // Chords in the key
        val chordsPanel = panel()
        chordsPanel.addView(text("אקורדים שמתאימים לסולם", 13f, Palette.MUTED))
        val toggle = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        triadsButton = smallButton("משולשים") { showSevenths = false; refresh() }
        seventhsButton = smallButton("ספטאקורדים") { showSevenths = true; refresh() }
        toggle.addView(triadsButton, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) })
        toggle.addView(seventhsButton, LinearLayout.LayoutParams(0, dp(40), 1f))
        chordsPanel.addView(toggle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10); bottomMargin = dp(12) })
        chipsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        chordsPanel.addView(chipsBox)
        root.addView(chordsPanel, panelParams())

        // Live notes
        val notesPanel = panel()
        notesPanel.addView(text("תווים שנשמעים עכשיו", 13f, Palette.MUTED))
        chromaView = ChromaView(this).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR }
        notesPanel.addView(chromaView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        root.addView(notesPanel, panelParams())

        // Chord search + detail
        val detail = panel()
        detail.addView(text("חיפוש אקורד", 13f, Palette.MUTED))
        val searchRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        searchInput = EditText(this).apply {
            hint = "Am7, F#, B♭5…"
            setHintTextColor(Palette.MUTED)
            setTextColor(Palette.TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            textDirection = View.TEXT_DIRECTION_LTR
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setSingleLine(true)
            background = rounded(Palette.SURFACE_2, 12f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                    searchChord(); true
                } else false
            }
        }
        searchRow.addView(searchInput, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        // Flat and sharp signs are hard to find on a phone keyboard
        for (sign in listOf("♭", "♯")) {
            val b = smallButton(sign) {
                val st = searchInput.selectionStart.coerceAtLeast(0)
                searchInput.text.insert(st, if (sign == "♭") "b" else "#")
            }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f) }
            searchRow.addView(b, LinearLayout.LayoutParams(dp(44), dp(48)).apply { marginEnd = dp(6) })
        }
        val go = smallButton("הצג") { searchChord() }.apply {
            background = pill(Palette.AMBER)
            setTextColor(Palette.BG)
            typeface = Typeface.DEFAULT_BOLD
        }
        searchRow.addView(go, LinearLayout.LayoutParams(dp(80), dp(48)))
        detail.addView(searchRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        searchError = text("", 13f, Palette.AMBER).apply { visibility = View.GONE }
        detail.addView(searchError, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })

        detailTitle = text("", 34f, Palette.TEXT).apply {
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.START
        }
        detail.addView(detailTitle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })
        detailSub = text("", 14f, Palette.MUTED)
        detail.addView(detailSub)
        soundRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; visibility = View.GONE }
        soundRow.addView(smallButton("▶  השמע בגיטרה") { currentVoicing?.let { playGuitar(it) } },
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) })
        soundRow.addView(smallButton("▶  השמע בפסנתר") { currentDetailChord?.let { playPianoChord(it) } },
            LinearLayout.LayoutParams(0, dp(44), 1f))
        detail.addView(soundRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        detailPiano = PianoView(this)
        detail.addView(detailPiano, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })
        guitarLabel = text("גיטרה · הקש על תרשים כדי לשמוע אותו", 13f, Palette.MUTED)
        detail.addView(guitarLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })
        guitarGrid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        detail.addView(guitarGrid, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        moreButton = smallButton("עוד אצבועים") { moreVoicings = !moreVoicings; refresh() }
        detail.addView(moreButton, LinearLayout.LayoutParams(MATCH_PARENT, dp(40)).apply { topMargin = dp(8) })
        root.addView(detail, panelParams())

        updateListenButton()
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Palette.BG)
            isFillViewport = true
            addView(outer, MATCH_PARENT, WRAP_CONTENT)
        }
        rootScroll = scroll
        tabAnalyzer.post { setTabs() }
        return scroll
    }

    private fun setTabs() {
        for ((i, b) in listOf(tabAnalyzer, tabRecord, tabTuner).withIndex()) {
            b.background = pill(if (mode == i) Palette.AMBER else Palette.SURFACE_2)
            b.setTextColor(if (mode == i) Palette.BG else Palette.TEXT)
        }
        // "My songs" always shows in violet, so it is never mistaken for the other screens
        tabSongs.background = if (mode == 3) pill(Palette.SONG) else android.graphics.drawable.GradientDrawable().apply {
            setColor(Palette.SURFACE_2); cornerRadius = dp(28).toFloat(); setStroke(dp(2), Palette.SONG)
        }
        tabSongs.setTextColor(if (mode == 3) Palette.ON_SONG else Palette.SONG)
        tabBook.background = if (mode == 4) pill(Palette.BOOK) else android.graphics.drawable.GradientDrawable().apply {
            setColor(Palette.SURFACE_2); cornerRadius = dp(28).toFloat(); setStroke(dp(2), Palette.BOOK)
        }
        tabBook.setTextColor(if (mode == 4) Palette.ON_BOOK else Palette.BOOK)
        tunerPage.view.visibility = if (mode == 2) View.VISIBLE else View.GONE
    }

    private fun panel() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(16))
        background = rounded(Palette.SURFACE, 18f)
    }

    private fun panelParams() = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) }

    private fun text(s: String, sizeSp: Float, color: Int) = TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
    }

    private fun smallButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(Palette.TEXT)
        background = pill(Palette.SURFACE_2)
        stateListAnimator = null
        setPadding(dp(4), 0, dp(4), 0)
        setOnClickListener { onClick() }
    }

    private fun rounded(color: Int, radiusDp: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun pill(color: Int) = rounded(color, 28f)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
    private fun dp(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private const val REQ_MIC = 1
        private const val REQ_MIC_TUNER = 2
        private const val REQ_MIC_REC = 3
        private const val TUNER_SIZE = 4096
    }
}
