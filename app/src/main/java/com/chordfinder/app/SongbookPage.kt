package com.chordfinder.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.net.URLEncoder

/**
 * The songbook: chord sheets brought in from chord sites (Tab4u, Negnu, Shironet, Negina) through
 * a built-in browser, by pasting, or by sharing from another app. Before saving you see and can
 * edit what will be kept. In the book: transpose, capo with easy shapes, chord diagrams on tap,
 * auto-scroll, and matching the key to a recording of the song. Its own green colour.
 */
class SongbookPage(
    private val act: Activity,
    private val requestMic: (onGranted: () -> Unit) -> Unit,
    private val releaseMic: () -> Unit,
    private val keepScreenOn: (Boolean) -> Unit,
    private val showChord: (Chord, Spelling) -> Unit,
    private val makeDialog: () -> AlertDialog.Builder,
    private val scrollBy: (Int) -> Boolean,
    private val scrollTop: () -> Unit
) {
    val view = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }

    private val store = SongbookStore(act.filesDir)
    private val ui = Handler(Looper.getMainLooper())
    private val listBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private val sheetBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
    private val rowsBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private var query = ""
    private var sheet: SongSheet? = null
    private var linesBox: LinearLayout? = null
    private var keyText: TextView? = null
    private var capoButton: Button? = null
    private var scrollButton: Button? = null
    private var chordStrip: LinearLayout? = null
    private var scrolling = false
    private var scrollAcc = 0f
    private var checking: SongRecorder? = null
    private var browser: Dialog? = null
    private var browserView: WebView? = null

    // ---------- Helpers ----------

    private fun dp(v: Int) = (v * act.resources.displayMetrics.density + 0.5f).toInt()
    private fun rounded(color: Int, r: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }
    private fun text(s: String, sp: Float, color: Int, bold: Boolean = false) = TextView(act).apply {
        text = s; setTextSize(TypedValue.COMPLEX_UNIT_SP, sp); setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun button(label: String, bg: Int = Palette.BOOK_SURFACE_2, fg: Int = Palette.TEXT, onClick: () -> Unit) = Button(act).apply {
        text = label; isAllCaps = false; setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(fg); background = rounded(bg, 28); stateListAnimator = null
        setPadding(dp(8), 0, dp(8), 0)
        setOnClickListener { onClick() }
    }
    private fun accent(label: String, onClick: () -> Unit) = button(label, Palette.BOOK, Palette.ON_BOOK, onClick).apply { typeface = Typeface.DEFAULT_BOLD }
    private fun panel() = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(16))
        background = GradientDrawable().apply {
            setColor(Palette.BOOK_SURFACE); cornerRadius = dp(18).toFloat()
            setStroke(dp(1), Palette.mix(Palette.BOOK_SURFACE, Palette.BOOK, 0.45f))
        }
    }
    private fun lp(top: Int = 12) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }
    private fun row() = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private fun toast(s: String) = Toast.makeText(act, s, Toast.LENGTH_SHORT).show()
    private fun signed(n: Int) = if (n > 0) "+$n" else "$n"

    init {
        view.addView(listBox)
        view.addView(sheetBox)
        val head = panel()
        head.addView(text("ספר השירים", 24f, Palette.BOOK, true))
        head.addView(text("אקורדים ומילים מ-Tab4u, נגנו, שירונט ונגינה. מוצאים שיר, רואים אותו, ורק אז מחליטים אם לשמור.", 13f, Palette.MUTED), lp(4))
        val find = row()
        val q = EditText(act).apply {
            hint = "שם שיר או אמן"
            setHintTextColor(Palette.MUTED); setTextColor(Palette.TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); setSingleLine(true)
            background = rounded(Palette.BOOK_SURFACE_2, 12)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            imeOptions = EditorInfo.IME_ACTION_SEARCH
        }
        q.setOnEditorActionListener { _, id, ev ->
            if (id == EditorInfo.IME_ACTION_SEARCH || (ev != null && ev.keyCode == KeyEvent.KEYCODE_ENTER && ev.action == KeyEvent.ACTION_DOWN)) { openBrowser(q.text.toString(), null); true } else false
        }
        find.addView(q, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        find.addView(accent("חפש באתרים") { openBrowser(q.text.toString(), null) }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)))
        head.addView(find, lp(12))
        val more = row()
        more.addView(button("📋 הדבק אקורדים") { pasteDialog() }, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) })
        more.addView(button("גיבוי") { backup() }, LinearLayout.LayoutParams(0, dp(40), 0.6f).apply { marginEnd = dp(6) })
        more.addView(button("שחזור") { restore() }, LinearLayout.LayoutParams(0, dp(40), 0.6f))
        head.addView(more, lp(8))
        listBox.addView(head)

        val search = EditText(act).apply {
            hint = "🔍  חיפוש בספר: שם, אמן, סולם או אקורד"
            setHintTextColor(Palette.MUTED); setTextColor(Palette.TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); setSingleLine(true)
            background = rounded(Palette.BOOK_SURFACE, 12)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: Editable?) { query = e?.toString()?.trim() ?: ""; refreshList() }
            })
        }
        listBox.addView(search, LinearLayout.LayoutParams(MATCH_PARENT, dp(46)).apply { topMargin = dp(12) })
        listBox.addView(rowsBox, lp(10))
        refreshList()
    }

    // ---------- List ----------

    fun refreshList() {
        rowsBox.removeAllViews()
        val all = store.list()
        if (all.isEmpty()) {
            rowsBox.addView(panel().apply { addView(text("הספר ריק. חפש שיר באתרים, או הדבק אקורדים שהעתקת.", 15f, Palette.TEXT)) })
            return
        }
        val list = if (query.isEmpty()) all else all.filter { matches(it, query) }
        rowsBox.addView(text(if (query.isEmpty()) "${all.size} שירים" else "נמצאו ${list.size} מתוך ${all.size}", 12f, Palette.MUTED))
        for (s in list) {
            val r = panel().apply { setOnClickListener { openSheet(s) } }
            r.addView(text(s.title.ifEmpty { "ללא שם" }, 18f, Palette.TEXT, true))
            val k = s.soundingKey()
            r.addView(text(listOfNotNull(s.artist.ifEmpty { null }, k?.name(), if (s.capo > 0) "קאפו ${s.capo}" else null).joinToString("  ·  "), 13f, Palette.MUTED), lp(2))
            val chords = s.distinctChords().take(6).joinToString("  ") { c -> Chord(((c.root + s.transpose) % 12 + 12) % 12, c.quality).name(k?.spelling ?: Spelling.NEUTRAL) }
            if (chords.isNotEmpty()) r.addView(text(chords, 14f, Palette.BOOK).apply { textDirection = View.TEXT_DIRECTION_LTR; gravity = Gravity.START }, lp(4))
            rowsBox.addView(r, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        }
    }

    private fun matches(s: SongSheet, q: String): Boolean {
        val ql = q.lowercase()
        if (s.title.lowercase().contains(ql) || s.artist.lowercase().contains(ql)) return true
        if (s.lines.any { it.kind == SheetLine.Kind.LYRICS && it.text.lowercase().contains(ql) }) return true
        val k = s.soundingKey()
        if (k != null && k.name().lowercase().contains(ql)) return true
        val c = ChordParser.parse(q) ?: return false
        return s.distinctChords().any { Chord(((it.root + s.transpose) % 12 + 12) % 12, it.quality) == c }
    }

    // ---------- Import ----------

    /** Built-in browser: a search limited to the four sites, then "import" on the song's page. */
    @SuppressLint("SetJavaScriptEnabled")
    fun openBrowser(query: String, url: String?) {
        val d = Dialog(act, android.R.style.Theme_Material_NoActionBar)
        val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Palette.BOOK_BG) }
        val bar = row().apply { setPadding(dp(8), dp(8), dp(8), dp(8)) }
        val web = WebView(act)
        bar.addView(button("✕") { d.dismiss() }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f) }, LinearLayout.LayoutParams(dp(46), dp(44)).apply { marginEnd = dp(6) })
        bar.addView(button("→") { if (web.canGoBack()) web.goBack() }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f) }, LinearLayout.LayoutParams(dp(46), dp(44)).apply { marginEnd = dp(6) })
        bar.addView(accent("⬇ ייבא את השיר מהדף") { importFromWeb(web) }, LinearLayout.LayoutParams(0, dp(44), 1f))
        box.addView(bar)
        val sites = row().apply { setPadding(dp(8), 0, dp(8), dp(6)) }
        for ((name, home) in SITES) sites.addView(button(name, Palette.BOOK_SURFACE) { web.loadUrl(home) }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f) },
            LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginStart = dp(2); marginEnd = dp(2) })
        box.addView(sites)
        box.addView(text("פתח את דף השיר עם האקורדים, ואז לחץ \"ייבא\".", 12f, Palette.MUTED).apply { setPadding(dp(12), 0, dp(12), dp(4)) })
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.loadWithOverviewMode = true
        web.settings.useWideViewPort = true
        web.webViewClient = WebViewClient()
        web.webChromeClient = WebChromeClient()
        box.addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        d.setContentView(box)
        d.setOnKeyListener { _, code, ev ->
            if (code == KeyEvent.KEYCODE_BACK && ev.action == KeyEvent.ACTION_UP && web.canGoBack()) { web.goBack(); true } else false
        }
        d.setOnDismissListener { web.stopLoading(); web.destroy(); browser = null; browserView = null }
        browser = d; browserView = web
        d.show()
        web.loadUrl(url ?: searchUrl(query))
    }

    private fun searchUrl(q: String): String {
        val sites = SITES.joinToString(" OR ") { "site:" + Uri.parse(it.second).host!!.removePrefix("www.") }
        val words = if (q.isBlank()) "אקורדים" else "$q אקורדים"
        return "https://www.google.com/search?q=" + URLEncoder.encode("$words ($sites)", "UTF-8")
    }

    private fun importFromWeb(web: WebView) {
        val js = "(function(){return document.title + '\\n@@@\\n' + (document.body ? document.body.innerText : '');})()"
        web.evaluateJavascript(js) { res ->
            val textAll = try { org.json.JSONTokener(res).nextValue() as? String ?: "" } catch (e: Exception) { "" }
            val sep = textAll.indexOf("\n@@@\n")
            val title = if (sep >= 0) textAll.substring(0, sep) else ""
            val body = if (sep >= 0) textAll.substring(sep + 5) else textAll
            val lines = ChordSheet.parse(body)
            val (t, a) = ChordSheet.titleArtist(title)
            if (lines.isEmpty()) {
                makeDialog().setTitle("לא נמצאו אקורדים בדף")
                    .setMessage("ייתכן שזה דף של תוצאות חיפוש, או דף עם מילים בלבד. פתח את דף השיר עצמו ונסה שוב, או ייבא רק את המילים.")
                    .setPositiveButton("ייבא רק מילים") { _, _ -> preview(t, a, ChordSheet.parseLyricsOnly(body), web.url ?: "", null) }
                    .setNegativeButton("סגור", null).show()
            } else preview(t, a, lines, web.url ?: "", null)
        }
    }

    private fun pasteDialog() {
        val clip = (act.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).primaryClip
        val pasted = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(act)?.toString() ?: ""
        if (pasted.isBlank()) { importText("", "", "", null); return }
        importText(pasted, "", "", null)
    }

    /** Text from paste or from another app's "Share". A shared link opens in the built-in browser. */
    fun importText(raw: String, title: String, url: String, subject: String?) {
        val link = Regex("https?://\\S+").find(raw)?.value
        if (link != null && raw.trim().length - link.length < 80 && !raw.lines().any { ChordSheet.isChordLine(it) }) {
            openBrowser("", link); return
        }
        val lines = ChordSheet.parse(raw)
        val (t, a) = ChordSheet.titleArtist(subject ?: title)
        preview(t, a, if (lines.isNotEmpty()) lines else ChordSheet.parseLyricsOnly(raw), url, null)
    }

    /**
     * What will be saved, as editable text: fix the name, delete a stray line, then save.
     * [existing] is set when editing a sheet already in the book.
     */
    private fun preview(title: String, artist: String, lines: List<SheetLine>, source: String, existing: SongSheet?) {
        val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(8)); setBackgroundColor(Palette.BOOK_BG) }
        fun field(hint: String, v: String) = EditText(act).apply {
            this.hint = hint; setText(v); setSingleLine(true)
            setTextColor(Palette.TEXT); setHintTextColor(Palette.MUTED)
            background = rounded(Palette.BOOK_SURFACE_2, 10); setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val t = field("שם השיר", title)
        val a = field("אמן", artist)
        box.addView(t, LinearLayout.LayoutParams(MATCH_PARENT, dp(44)))
        box.addView(a, LinearLayout.LayoutParams(MATCH_PARENT, dp(44)).apply { topMargin = dp(6) })
        val chordCount = lines.count { it.kind == SheetLine.Kind.CHORDS }
        box.addView(text(if (chordCount > 0) "נמצאו $chordCount שורות אקורדים. אפשר לערוך את הטקסט: למחוק שורות מיותרות או לתקן." else "אין כאן אקורדים. אפשר להוסיף שורות אקורדים בעצמך (למשל: Am   F   C   G).", 12f, Palette.MUTED), lp(10))
        val body = EditText(act).apply {
            setText(ChordSheet.toText(lines))
            setTextColor(Palette.TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.TOP or Gravity.START
            minLines = 10
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setHorizontallyScrolling(false)
            background = rounded(Palette.BOOK_SURFACE, 10)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        box.addView(body, lp(6))
        makeDialog().setTitle(if (existing == null) "תצוגה מקדימה" else "עריכת השיר")
            .setView(ScrollView(act).apply { addView(box) })
            .setPositiveButton(if (existing == null) "שמור לספר" else "שמור") { _, _ ->
                val s = existing ?: SongSheet(store.newId())
                s.title = t.text.toString().trim().ifEmpty { "שיר ללא שם" }
                s.artist = a.text.toString().trim()
                if (existing == null) s.source = source
                s.lines = ChordSheet.parseCurated(body.text.toString())
                store.save(s)
                browser?.dismiss()
                refreshList()
                openSheet(s)
                if (existing == null) toast("נשמר בספר")
            }
            .setNegativeButton("ביטול", null).show()
    }

    // ---------- A song ----------

    fun openSheet(s: SongSheet) {
        stopScroll()
        sheet = s
        listBox.visibility = View.GONE
        sheetBox.visibility = View.VISIBLE
        renderSheet()
        scrollTop()
    }

    fun handleBack(): Boolean {
        if (sheet == null) return false
        stopScroll(); cancelCheck()
        sheet = null
        sheetBox.visibility = View.GONE
        listBox.visibility = View.VISIBLE
        refreshList()
        return true
    }

    private fun renderSheet() {
        val s = sheet ?: return
        sheetBox.removeAllViews()
        val head = panel()
        val top = row()
        top.addView(button("→  ספר השירים") { handleBack() }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(40)))
        top.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f))
        top.addView(button("⋮") { sheetMenu() }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f) }, LinearLayout.LayoutParams(dp(44), dp(40)))
        head.addView(top)
        head.addView(text(s.title, 24f, Palette.BOOK, true), lp(8))
        if (s.artist.isNotEmpty()) head.addView(text(s.artist, 15f, Palette.MUTED))

        val tr = row().apply { layoutDirection = View.LAYOUT_DIRECTION_LTR }
        tr.addView(button("− ½") { s.transpose -= 1; changed() }, LinearLayout.LayoutParams(dp(60), dp(42)))
        keyText = text("", 15f, Palette.TEXT, true).apply { gravity = Gravity.CENTER }
        tr.addView(keyText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        tr.addView(button("+ ½") { s.transpose += 1; changed() }, LinearLayout.LayoutParams(dp(60), dp(42)))
        head.addView(tr, lp(12))

        val r2 = row()
        capoButton = button("") { capoMenu() }
        r2.addView(capoButton, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) })
        r2.addView(button("🎤 התאם להקלטה") { checkAgainstRecording() }, LinearLayout.LayoutParams(0, dp(40), 1.2f))
        head.addView(r2, lp(8))

        val r3 = row().apply { layoutDirection = View.LAYOUT_DIRECTION_LTR }
        r3.addView(button("A−") { s.fontScale = (s.fontScale - 0.1f).coerceAtLeast(0.7f); changed() }, LinearLayout.LayoutParams(dp(50), dp(40)).apply { marginEnd = dp(6) })
        r3.addView(button("A+") { s.fontScale = (s.fontScale + 0.1f).coerceAtMost(2f); changed() }, LinearLayout.LayoutParams(dp(50), dp(40)).apply { marginEnd = dp(6) })
        scrollButton = button("") { toggleScroll() }
        r3.addView(scrollButton, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) })
        r3.addView(button("−") { s.scrollSpeed = (s.scrollSpeed - 1).coerceAtLeast(1); store.save(s); updateControls() }, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(4) })
        r3.addView(button("+") { s.scrollSpeed = (s.scrollSpeed + 1).coerceAtMost(12); store.save(s); updateControls() }, LinearLayout.LayoutParams(dp(40), dp(40)))
        head.addView(r3, lp(8))

        head.addView(text("האקורדים בשיר · הקש לתרשים ושמע", 12f, Palette.MUTED), lp(12))
        chordStrip = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        head.addView(chordStrip, lp(4))
        sheetBox.addView(head)

        val body = panel().apply { setPadding(dp(14), dp(14), dp(14), dp(24)) }
        linesBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        body.addView(linesBox)
        sheetBox.addView(body, lp(12))
        if (s.source.isNotEmpty()) sheetBox.addView(text("מקור: " + (Uri.parse(s.source).host ?: s.source), 11f, Palette.MUTED).apply { setPadding(dp(8), dp(6), dp(8), dp(6)) })
        changed(save = false)
    }

    private fun changed(save: Boolean = true) {
        val s = sheet ?: return
        if (save) store.save(s)
        updateControls()
        renderChordStrip()
        renderLines()
    }

    private fun updateControls() {
        val s = sheet ?: return
        val k = s.soundingKey()
        keyText?.text = (k?.name() ?: "—") + if (s.transpose != 0) "  (${signed(s.transpose)})" else ""
        capoButton?.text = if (s.capo == 0) "קאפו: בלי" else "קאפו ${s.capo} · צורות"
        scrollButton?.text = if (scrolling) "■ עצור גלילה (${s.scrollSpeed})" else "▶ גלילה (${s.scrollSpeed})"
        scrollButton?.background = rounded(if (scrolling) Palette.BOOK else Palette.BOOK_SURFACE_2, 28)
        scrollButton?.setTextColor(if (scrolling) Palette.ON_BOOK else Palette.TEXT)
    }

    /** Key used to spell the chords shown now (transposed, and moved down to capo shapes). */
    private fun shownKey(s: SongSheet): Key? = s.soundingKey()?.let { Key(((it.tonic - s.capo) % 12 + 12) % 12, it.type) }

    private fun renderChordStrip() {
        val s = sheet ?: return
        val box = chordStrip ?: return
        box.removeAllViews()
        val k = shownKey(s)
        val spl = k?.spelling ?: Spelling.NEUTRAL
        val shift = s.transpose - s.capo
        val chords = s.distinctChords().map { Chord(((it.root + shift) % 12 + 12) % 12, it.quality) }.distinct()
        var r: LinearLayout? = null
        chords.forEachIndexed { i, c ->
            if (i % 5 == 0) { r = row().apply { layoutDirection = View.LAYOUT_DIRECTION_LTR }; box.addView(r, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) }) }
            r!!.addView(button(c.name(spl), Palette.BOOK_SURFACE_2, Palette.BOOK) { showChord(c, spl) }.apply { typeface = Typeface.DEFAULT_BOLD; setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f) },
                LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        val rem = chords.size % 5
        if (rem != 0) repeat(5 - rem) { r!!.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(3); marginEnd = dp(3) }) }
    }

    private fun renderLines() {
        val s = sheet ?: return
        val box = linesBox ?: return
        box.removeAllViews()
        val scale = s.fontScale
        val k = shownKey(s)
        val spl = k?.spelling ?: Spelling.NEUTRAL
        val rtl = s.rtlChords
        for (l in s.displayLines()) {
            when (l.kind) {
                SheetLine.Kind.BLANK -> box.addView(View(act), LinearLayout.LayoutParams(MATCH_PARENT, dp((10 * scale).toInt())))
                SheetLine.Kind.LABEL -> box.addView(text(l.text, 14f * scale, Palette.BOOK, true), lp(8))
                SheetLine.Kind.LYRICS -> box.addView(text(l.text, 17f * scale, Palette.TEXT).apply {
                    textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                SheetLine.Kind.CHORDS -> box.addView(chordLine(l.text, scale, spl, rtl), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })
            }
        }
    }

    /** A line of chords; each chord can be tapped for its diagram and sound. */
    private fun chordLine(line: String, scale: Float, spl: Spelling, rtl: Boolean): TextView {
        val span = SpannableString(line)
        for (m in Regex("\\S+").findAll(line)) {
            val tok = m.value
            if (!ChordSheet.isChord(tok)) continue
            val c = ChordSheet.toChord(tok) ?: continue
            span.setSpan(object : ClickableSpan() {
                override fun onClick(widget: View) { showChord(c, spl) }
                override fun updateDrawState(ds: TextPaint) { ds.color = Palette.BOOK; ds.isFakeBoldText = true; ds.isUnderlineText = false }
            }, m.range.first, m.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return TextView(act).apply {
            text = span
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f * scale)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Palette.BOOK)
            movementMethod = LinkMovementMethod.getInstance()
            highlightColor = Palette.BOOK_SURFACE_2
            textDirection = if (rtl) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }
    }

    private fun capoMenu() {
        val s = sheet ?: return
        val k = s.soundingKey()
        val opts = ChordSheet.capoOptions(s)
        val items = ArrayList<String>()
        val values = ArrayList<Int>()
        items.add("בלי קאפו"); values.add(0)
        for ((c, pct) in opts) {
            val shapes = k?.let { Key(((it.tonic - c) % 12 + 12) % 12, it.type).name() } ?: ""
            items.add("קאפו $c · מנגנים בצורות של $shapes · $pct% אקורדים פתוחים ⭐"); values.add(c)
        }
        for (c in 1..7) if (c !in values) { items.add("קאפו $c"); values.add(c) }
        makeDialog().setTitle("קאפו").setItems(items.toTypedArray()) { _, i ->
            s.capo = values[i]; changed()
            if (s.capo > 0) toast("קאפו בשריג ${s.capo}: האקורדים מוצגים כצורות לנגינה")
        }.show()
    }

    private fun sheetMenu() {
        val s = sheet ?: return
        makeDialog().setTitle(s.title).setItems(arrayOf("עריכה (שם, אמן, טקסט)", "הפוך כיוון שורות האקורדים", "שתף כטקסט", "חזרה לטון המקורי", "מחק מהספר")) { _, w ->
            when (w) {
                0 -> preview(s.title, s.artist, s.lines, s.source, s)
                1 -> { s.chordsRtl = !s.rtlChords; changed() }
                2 -> {
                    val txt = s.title + (if (s.artist.isNotEmpty()) " – ${s.artist}" else "") + "\n" +
                        (s.soundingKey()?.let { "סולם: ${it.name()}" + if (s.capo > 0) " · קאפו ${s.capo}" else "" } ?: "") + "\n\n" +
                        ChordSheet.toText(s.displayLines())
                    act.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, txt) }, "שיתוף"))
                }
                3 -> { s.transpose = 0; s.capo = 0; changed() }
                4 -> makeDialog().setTitle("למחוק את \"${s.title}\" מהספר?")
                    .setPositiveButton("מחק") { _, _ -> store.delete(s); sheet = null; sheetBox.visibility = View.GONE; listBox.visibility = View.VISIBLE; refreshList() }
                    .setNegativeButton("ביטול", null).show()
            }
        }.show()
    }

    // ---------- Auto-scroll ----------

    private val scroller = object : Runnable {
        override fun run() {
            if (!scrolling) return
            val s = sheet ?: return
            scrollAcc += s.scrollSpeed * 0.45f * act.resources.displayMetrics.density
            val step = scrollAcc.toInt()
            scrollAcc -= step
            if (step > 0 && !scrollBy(step)) { stopScroll(); return }
            ui.postDelayed(this, 50)
        }
    }

    private fun toggleScroll() { if (scrolling) stopScroll() else { scrolling = true; keepScreenOn(true); ui.post(scroller); updateControls() } }

    private fun stopScroll() {
        if (!scrolling) return
        scrolling = false
        ui.removeCallbacks(scroller)
        keepScreenOn(false)
        updateControls()
    }

    // ---------- Match the key to a recording ----------

    /** Listens to ~20 s of the song playing and moves the sheet to the key it is really in. */
    private fun checkAgainstRecording() {
        val s = sheet ?: return
        if (s.writtenKey() == null) { toast("אין בדף מספיק אקורדים להשוואה"); return }
        requestMic {
            releaseMic()
            val file = SongRecorder.tempFile(act)
            val msg = text("השמע את השיר ליד הטלפון…", 16f, Palette.TEXT).apply { setPadding(dp(24), dp(16), dp(24), dp(16)) }
            val dlg = makeDialog().setTitle("🎤 מאזין לשיר").setView(msg).setNegativeButton("ביטול") { _, _ -> cancelCheck() }.setCancelable(false).create()
            dlg.show()
            keepScreenOn(true)
            val rec = SongRecorder(file,
                onProgress = { sec, _ ->
                    ui.post { msg.text = "מאזין… ${sec.toInt()} / 20 שניות" }
                    if (sec >= 20) checking?.stop()
                },
                onDone = { ok, _ ->
                    ui.post {
                        keepScreenOn(false)
                        if (checking == null) { SongRecorder.deleteTemp(act); return@post }
                        checking = null
                        if (!ok) { dlg.dismiss(); SongRecorder.deleteTemp(act); toast("ההקלטה נכשלה"); return@post }
                        msg.text = "מזהה סולם…"
                        Thread {
                            val a = try { SongRecorder.analyze(file, false) {} } catch (e: Exception) { null }
                            SongRecorder.deleteTemp(act)
                            ui.post { dlg.dismiss(); a?.mainKey?.let { offerKey(it) } ?: toast("לא הצלחתי לזהות סולם") }
                        }.start()
                    }
                })
            checking = rec
            rec.start()
        }
    }

    private fun cancelCheck() {
        val r = checking ?: return
        checking = null
        r.stop()
        keepScreenOn(false)
    }

    private fun offerKey(heard: Key) {
        val s = sheet ?: return
        val written = s.writtenKey() ?: return
        val shift = ChordSheet.shiftToMatch(written, heard)
        if (shift == s.transpose) { makeDialog().setTitle("הדף תואם להקלטה ✓").setMessage("בהקלטה: ${heard.name()}. הדף כבר בסולם הזה.").setPositiveButton("סגור", null).show(); return }
        val target = Key(((written.tonic + shift) % 12 + 12) % 12, written.type)
        makeDialog().setTitle("בהקלטה: ${heard.name()}")
            .setMessage("הדף כתוב ב-${written.name()}. כדי לנגן עם ההקלטה צריך להעביר ל-${target.name()} (${signed(shift)} חצאי טונים).")
            .setPositiveButton("העבר") { _, _ -> s.transpose = shift; changed(); toast("הדף הועבר ל-${target.name()}") }
            .setNegativeButton("השאר", null).show()
    }

    // ---------- Backup ----------

    private fun backup() {
        if (store.list().isEmpty()) { toast("הספר ריק"); return }
        act.startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, "ספר-שירים-גיבוי.txt")
        }, REQ_BACKUP)
    }

    private fun restore() {
        act.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
        }, REQ_RESTORE)
    }

    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQ_BACKUP && requestCode != REQ_RESTORE) return false
        val uri = data?.data ?: return true
        if (resultCode != Activity.RESULT_OK) return true
        try {
            if (requestCode == REQ_BACKUP) {
                act.contentResolver.openOutputStream(uri, "wt")?.use { it.write(store.exportAll().toByteArray(Charsets.UTF_8)) }
                toast("הגיבוי נשמר (${store.list().size} שירים)")
            } else {
                val txt = act.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
                val r = store.importAll(txt)
                if (r == null) toast("זה לא קובץ גיבוי של ספר השירים") else { refreshList(); toast("שוחזרו ${r.first} שירים" + if (r.second > 0) " (${r.second} כבר היו)" else "") }
            }
        } catch (e: Exception) { toast("לא הצלחתי לגשת לקובץ") }
        return true
    }

    fun pause() { stopScroll(); cancelCheck() }

    companion object {
        const val REQ_BACKUP = 61
        const val REQ_RESTORE = 62
        val SITES = listOf(
            "Tab4u" to "https://www.tab4u.com",
            "נגנו" to "https://www.nagnu.co.il",
            "שירונט" to "https://shironet.mako.co.il",
            "נגינה" to "https://www.negina.co.il"
        )
    }
}
