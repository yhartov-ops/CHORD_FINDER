package com.chordfinder.app

import java.io.File
import kotlin.math.abs

/** One line of a chord sheet. */
class SheetLine(val kind: Kind, val text: String) {
    enum class Kind { CHORDS, LYRICS, LABEL, BLANK }
}

/** A song in the songbook: chords over lyrics, as imported, plus the player's settings. */
class SongSheet(val id: String) {
    var title = ""
    var artist = ""
    var source = ""
    var lines: List<SheetLine> = emptyList()
    /** Semitones to move the whole sheet. */
    var transpose = 0
    var created = System.currentTimeMillis()
    var updated = created
    /** Show the chords as shapes to play with a capo on this fret (0 = no capo). */
    var capo = 0
    var fontScale = 1.0f
    var scrollSpeed = 3
    /** How to lay out chord lines: right-to-left for Hebrew songs (null = decide from the lyrics). */
    var chordsRtl: Boolean? = null

    val hebrew: Boolean get() = lines.any { it.kind == SheetLine.Kind.LYRICS && it.text.any { c -> c in '\u0590'..'\u05FF' } }
    val rtlChords: Boolean get() = chordsRtl ?: hebrew

    /** Every chord token in order of appearance (as written, before transposing). */
    fun chordTokens(): List<String> = lines.filter { it.kind == SheetLine.Kind.CHORDS }
        .flatMap { l -> ChordSheet.tokens(l.text).filter { ChordSheet.isChord(it) } }

    /** Chords that can be drawn and played, in order of first use (as written). */
    fun distinctChords(): List<Chord> = chordTokens().mapNotNull { ChordSheet.toChord(it) }.distinct()

    /** Key of the sheet as written. */
    fun writtenKey(): Key? {
        val cs = chordTokens().mapNotNull { ChordSheet.toChord(it) }
        return SongKeys.infer(cs, cs.firstOrNull())
    }

    /** The key it sounds in after transposing. */
    fun soundingKey(): Key? = writtenKey()?.let { Key(((it.tonic + transpose) % 12 + 12) % 12, it.type) }

    /** The text as it should be shown now: transposed, and as capo shapes if a capo is set. */
    fun displayLines(): List<SheetLine> {
        val shift = transpose - capo
        val key = soundingKey()?.let { Key(((it.tonic - capo) % 12 + 12) % 12, it.type) }
        return lines.map { l ->
            if (l.kind == SheetLine.Kind.CHORDS && shift != 0) SheetLine(l.kind, ChordSheet.transposeLine(l.text, shift, key)) else l
        }
    }

    fun serialize(): String = buildString {
        append("B1\n")
        append("title=").append(Song.esc(title)).append('\n')
        append("artist=").append(Song.esc(artist)).append('\n')
        append("source=").append(Song.esc(source)).append('\n')
        append("transpose=").append(transpose).append('\n')
        append("capo=").append(capo).append('\n')
        append("font=").append(fontScale).append('\n')
        append("speed=").append(scrollSpeed).append('\n')
        chordsRtl?.let { append("rtl=").append(if (it) 1 else 0).append('\n') }
        append("created=").append(created).append('\n')
        append("updated=").append(updated).append('\n')
        for (l in lines) append("L=").append(code(l.kind)).append(Song.esc(l.text)).append('\n')
    }

    companion object {
        private fun code(k: SheetLine.Kind) = when (k) {
            SheetLine.Kind.CHORDS -> 'C'; SheetLine.Kind.LABEL -> 'T'; SheetLine.Kind.BLANK -> 'B'; SheetLine.Kind.LYRICS -> 'Y'
        }

        fun parse(id: String, text: String): SongSheet? = try {
            val s = SongSheet(id)
            val ls = ArrayList<SheetLine>()
            val all = text.lines()
            if (all.first().trim() != "B1") throw IllegalArgumentException()
            for (line in all.drop(1)) {
                val eq = line.indexOf('=')
                if (eq < 0) continue
                val k = line.substring(0, eq)
                val v = line.substring(eq + 1)
                when (k) {
                    "title" -> s.title = Song.unesc(v)
                    "artist" -> s.artist = Song.unesc(v)
                    "source" -> s.source = Song.unesc(v)
                    "transpose" -> s.transpose = v.toInt()
                    "capo" -> s.capo = v.toInt()
                    "font" -> s.fontScale = v.toFloat()
                    "speed" -> s.scrollSpeed = v.toInt()
                    "rtl" -> s.chordsRtl = v == "1"
                    "created" -> s.created = v.toLong()
                    "updated" -> s.updated = v.toLong()
                    "L" -> {
                        val kind = when (v.firstOrNull()) { 'C' -> SheetLine.Kind.CHORDS; 'T' -> SheetLine.Kind.LABEL; 'B' -> SheetLine.Kind.BLANK; else -> SheetLine.Kind.LYRICS }
                        ls.add(SheetLine(kind, Song.unesc(v.drop(1))))
                    }
                }
            }
            s.lines = ls
            s
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Reads chord sheets from the text of a web page or from pasted text (Tab4u, Negnu, Shironet,
 * Negina and others): finds the lines of chords and the lyrics around them, and leaves out the
 * site's menus, ratings and links. Works on the visible text, so it does not depend on how a site
 * builds its pages.
 */
object ChordSheet {
    // A chord as written on chord sites: root, quality, extensions, optional bass. E.g. Dm7+9, Em7b5, F#m/C#, Asus4, C(add9)
    private val CHORD = Regex(
        "^\\(?[A-G](#|b|♯|♭)?" +
            "(maj|Maj|min|m|M|dim|aug|sus|add|°|ø|\\+|-)?" +
            "(\\d{1,2})?" +
            "((maj|add|sus|no|b|#|\\+|-|/)?\\d{1,2})*" +
            "(sus\\d?|add\\d{1,2}|dim|aug)?" +
            "(\\([^)]{1,8}\\))?" +
            "(/[A-G](#|b)?)?\\)?\\*?$"
    )
    /** Tokens that may sit on a chord line without being chords. */
    private val FILLER = Regex("^(\\||\\|\\||/|-|–|\\.{1,3}|x\\d|X\\d|\\(x\\d\\)|\\(X\\d\\)|N\\.?C\\.?|%|:|\\[|]|\\d+x|\\*)$")
    private val HEBREW = Regex("[\\u0590-\\u05FF]")
    private val LATIN_WORD = Regex("[A-Za-z]{2,}")

    private val SECTION_WORDS = listOf("פתיחה", "בית", "פזמון", "גשר", "מעבר", "סיום", "סולו", "קודה", "פריקורוס", "Intro", "Verse", "Chorus", "Bridge", "Outro", "Solo", "Pre-Chorus", "Interlude", "קאפו", "Capo")

    /** Site furniture to drop (menus, ratings, sharing, ads, comments). */
    private val JUNK = listOf(
        "דירוג", "הוספה לשירים", "הוסף לשירים", "שירים נוספים", "שתפו", "שיתוף", "הדפס", "הדפסה", "תגובות", "התחברות", "הרשמה",
        "גודל גופן", "גלילה אוטומטית", "טרנספוזיציה", "החלף טון", "פרסומת", "כל הזכויות", "©", "מדיניות", "תנאי שימוש",
        "צור קשר", "חיפוש", "דף הבית", "Tab4u", "נגנו", "שירונט", "נגינה", "Facebook", "WhatsApp", "YouTube", "לייק",
        "עוד מאותו", "שירים דומים", "הצג אקורדים", "הסתר אקורדים", "וידאו", "Cookie", "קוקיז", "האתר משתמש", "להורדה",
        "צפיות", "קישור", "פורום", "מאמרים", "טאבים", "אקורדים לשירים", "היכנס", "התנתק", "האם האקורדים", "דווח",
        "Share", "Print", "Report", "Sign in", "Log in", "Comments", "Rate", "Ultimate Guitar", "Advertisement"
    )

    fun tokens(line: String): List<String> = line.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    fun isChord(tok: String): Boolean = CHORD.matches(tok.trim().trimEnd(',', '.'))

    /** A line made (almost) only of chords. */
    fun isChordLine(line: String): Boolean {
        if (HEBREW.containsMatchIn(line)) return false
        val t = tokens(line)
        if (t.isEmpty()) return false
        var chords = 0
        var other = 0
        for (x in t) {
            when {
                isChord(x) -> chords++
                FILLER.matches(x) -> {}
                else -> other++
            }
        }
        if (chords == 0) return false
        // "A" or "Am I" could be English lyrics; a real chord line is mostly chords
        if (other > 0 && other * 4 > chords) return false
        if (chords == 1 && t.size == 1 && LATIN_WORD.containsMatchIn(line) && !isChord(line.trim())) return false
        return true
    }

    private fun isJunk(line: String): Boolean {
        val l = line.trim()
        if (l.length > 140) return true
        return JUNK.any { l.contains(it, ignoreCase = true) } && !isChordLine(l)
    }

    private fun isLabel(line: String): Boolean {
        val l = line.trim().trimEnd(':').trim().trim('[', ']', '(', ')').trim()
        if (l.length > 24) return false
        return SECTION_WORDS.any { l.startsWith(it, ignoreCase = true) }
    }

    /**
     * Turns raw text into sheet lines. Lines like "פתיחה: Dm7+9 Dm" are split into a label and a
     * chord line. Returns empty if the text has no chords at all.
     */
    fun parse(raw: String): List<SheetLine> {
        val src = raw.replace(' ', ' ').replace("\r", "").lines().map { it.trimEnd() }
        // Split "label: chords" lines
        val lines = ArrayList<String>()
        for (l in src) {
            val c = l.indexOf(':')
            if (c in 1..24 && isChordLine(l.substring(c + 1)) && !isChordLine(l)) {
                lines.add(l.substring(0, c + 1).trim()); lines.add(l.substring(c + 1))
            } else lines.add(l)
        }
        val chordIdx = lines.indices.filter { isChordLine(lines[it]) }
        if (chordIdx.isEmpty()) return emptyList()
        // The song: from just before the first chord line to the lyrics after the last one
        var start = chordIdx.first()
        var back = 0
        // Only a section name may come just before the first chords ("פתיחה:", "[Intro]")
        while (start > 0 && back < 2) {
            val p = lines[start - 1]
            if (p.isBlank()) { back++; continue }
            if (!isLabel(p)) break
            start--; back++
        }
        while (start < chordIdx.first() && lines[start].isBlank()) start++
        var end = chordIdx.last()
        var after = 0
        var blanks = 0
        while (end + 1 < lines.size && after < 8) {
            val n = lines[end + 1]
            if (n.isBlank()) { blanks++; if (blanks >= 2) break } else blanks = 0
            if (isJunk(n)) break
            end++; after++
        }
        val out = ArrayList<SheetLine>()
        for (i in start..end) {
            val l = lines[i]
            when {
                l.isBlank() -> if (out.isNotEmpty() && out.last().kind != SheetLine.Kind.BLANK) out.add(SheetLine(SheetLine.Kind.BLANK, ""))
                isChordLine(l) -> out.add(SheetLine(SheetLine.Kind.CHORDS, l.trimEnd()))
                isJunk(l) -> {}
                isLabel(l) -> out.add(SheetLine(SheetLine.Kind.LABEL, l.trim()))
                else -> out.add(SheetLine(SheetLine.Kind.LYRICS, l.trim()))
            }
        }
        while (out.isNotEmpty() && out.last().kind == SheetLine.Kind.BLANK) out.removeAt(out.size - 1)
        return out
    }

    /** A page with lyrics but no chords: keep the lines that look like the song, for the user to trim. */
    fun parseLyricsOnly(raw: String): List<SheetLine> {
        val out = ArrayList<SheetLine>()
        for (l0 in raw.replace('\u00A0', ' ').replace("\r", "").lines()) {
            val l = l0.trim()
            when {
                l.isEmpty() -> if (out.isNotEmpty() && out.last().kind != SheetLine.Kind.BLANK) out.add(SheetLine(SheetLine.Kind.BLANK, ""))
                isJunk(l) || l.length > 80 -> {}
                else -> out.add(SheetLine(SheetLine.Kind.LYRICS, l))
            }
        }
        while (out.isNotEmpty() && out.last().kind == SheetLine.Kind.BLANK) out.removeAt(out.size - 1)
        return out
    }

    /** Text the user has already cleaned up (in the import preview): classify every line, drop nothing. */
    fun parseCurated(text: String): List<SheetLine> {
        val out = ArrayList<SheetLine>()
        for (l in text.replace("\r", "").lines()) {
            out.add(when {
                l.isBlank() -> SheetLine(SheetLine.Kind.BLANK, "")
                isChordLine(l) -> SheetLine(SheetLine.Kind.CHORDS, l.trimEnd())
                isLabel(l) -> SheetLine(SheetLine.Kind.LABEL, l.trim())
                else -> SheetLine(SheetLine.Kind.LYRICS, l.trim())
            })
        }
        while (out.isNotEmpty() && out.first().kind == SheetLine.Kind.BLANK) out.removeAt(0)
        while (out.isNotEmpty() && out.last().kind == SheetLine.Kind.BLANK) out.removeAt(out.size - 1)
        return out
    }

    fun toText(lines: List<SheetLine>): String = lines.joinToString("\n") { it.text }

    /** Page title → (song, artist), for the sites' usual title formats. Editable by the user afterwards. */
    fun titleArtist(pageTitle: String): Pair<String, String> {
        var t = pageTitle
        for (cut in listOf("|", " - Tab4u", " - נגנו", " - שירונט", " - נגינה", " – ")) {
            val i = t.indexOf(cut)
            if (i > 0 && cut == "|") t = t.substring(0, i)
        }
        t = t.replace(Regex("(?i)tab4u|נגנו|שירונט|נגינה|ultimate guitar"), "")
        t = t.replace(Regex("אקורדים ומילים|אקורדים לשיר|אקורדים של|אקורדים ל|אקורדים|מילים לשיר|מילים|chords|lyrics|tabs", RegexOption.IGNORE_CASE), "")
        t = t.replace(Regex("\\s+"), " ").trim(' ', '-', '–', '|', ':')
        Regex("(?i)^(.+?)\\s+(?:chords\\s+)?by\\s+(.+?)(\\s*@.*)?$").find(t)?.let { return it.groupValues[1].trim() to it.groupValues[2].trim() }
        val byOf = t.split(" של ")
        if (byOf.size == 2) return byOf[0].trim() to byOf[1].trim()
        val dash = t.split(Regex("\\s[-–]\\s"))
        if (dash.size >= 2) return dash[0].trim() to dash[1].trim()
        return t to ""
    }

    /** Reads a chord token as a chord the app can draw and play (extensions simplified). */
    fun toChord(tok: String): Chord? {
        var t = tok.trim().trim('(', ')', '*', ',', '.')
        val slash = t.indexOf('/')
        if (slash > 0 && slash + 1 < t.length && t[slash + 1] in 'A'..'G') t = t.substring(0, slash)
        ChordParser.parse(t)?.let { return it }
        // Simplify step by step: Dm7+9 → Dm7 → Dm
        val m = Regex("^([A-G](#|b)?)(.*)$").find(t) ?: return null
        val root = m.groupValues[1]
        val rest = m.groupValues[3]
        val tries = listOf(
            rest.replace(Regex("\\(.*\\)"), ""),
            rest.replace(Regex("(add|\\+|#|b)?(9|11|13)"), ""),
            when {
                rest.startsWith("maj") || rest.startsWith("M") -> "maj7"
                rest.startsWith("m7b5") || rest.contains("ø") -> "m7b5"
                rest.startsWith("dim") || rest.startsWith("°") -> "dim"
                rest.startsWith("aug") || rest.startsWith("+") -> "aug"
                rest.startsWith("sus2") -> "sus2"
                rest.startsWith("sus") -> "sus4"
                rest.startsWith("m7") -> "m7"
                rest.startsWith("m") || rest.startsWith("min") || rest.startsWith("-") -> "m"
                rest.startsWith("7") -> "7"
                else -> ""
            }
        )
        for (r in tries) ChordParser.parse(root + r)?.let { return it }
        return ChordParser.parse(root)
    }

    private val ROOT = Regex("([A-G])(#|b|♯|♭)?")

    /** Moves every chord in a chord line by [n] semitones, keeping its spacing and its extensions. */
    fun transposeLine(line: String, n: Int, key: Key?): String {
        val sp = key?.spelling ?: Spelling.NEUTRAL
        val sb = StringBuilder()
        var i = 0
        // Walk token by token so spacing is preserved; keep each chord in its column
        val parts = Regex("\\S+|\\s+").findAll(line).map { it.value }.toList()
        var pendingShift = 0
        for (p in parts) {
            if (p.isBlank()) {
                // Absorb width changes of the previous chord in the following spaces
                val w = (p.length - pendingShift).coerceAtLeast(1)
                sb.append(" ".repeat(w)); pendingShift = 0; continue
            }
            val tr = if (isChord(p)) transposeToken(p, n, sp) else p
            pendingShift = tr.length - p.length
            sb.append(tr)
            i++
        }
        return sb.toString()
    }

    fun transposeToken(tok: String, n: Int, sp: Spelling): String {
        val q = toChord(tok)?.quality ?: Quality.MAJ
        var first = true
        return ROOT.replace(tok) { m ->
            val letter = m.groupValues[1][0]
            val acc = m.groupValues[2]
            val base = "C D EF G A B".indexOf(letter)
            val pc = ((base + when (acc) { "#", "♯" -> 1; "b", "♭" -> -1; else -> 0 } + n) % 12 + 12) % 12
            // The root is named for its chord; a bass note just by the key
            val name = if (first) sp.rootName(pc, q) else sp.name(pc)
            first = false
            name
        }
    }

    // Shapes that are easy on the guitar (open position)
    private val EASY = setOf("C", "G", "D", "A", "E", "Am", "Em", "Dm", "E7", "A7", "D7", "G7", "C7", "B7", "Fmaj7", "Asus4", "Dsus4", "Esus4", "Am7", "Em7", "Dm7")

    /**
     * Capo positions that make the song easy to play: for each fret, how many of the song's
     * chords become open shapes. Best first; at most [max].
     */
    fun capoOptions(s: SongSheet, max: Int = 3): List<Pair<Int, Int>> {
        val toks = s.chordTokens()
        if (toks.isEmpty()) return emptyList()
        val res = ArrayList<Pair<Int, Int>>()
        for (capo in 0..7) {
            val shift = s.transpose - capo
            var easy = 0
            for (t in toks) {
                val c = toChord(t) ?: continue
                val moved = Chord(((c.root + shift) % 12 + 12) % 12, c.quality)
                if (moved.name(Spelling.NEUTRAL) in EASY || moved.name(Spelling(emptyMap(), false)) in EASY) easy++
            }
            res.add(capo to (100 * easy / toks.size))
        }
        val noCapo = res.first { it.first == 0 }.second
        return res.filter { it.first > 0 && it.second > noCapo + 10 }.sortedByDescending { it.second }.take(max)
    }

    /**
     * Semitones to move the sheet so it matches the key heard in a recording. Compares through the
     * relative major, so a sheet in Em and a recording in G count as the same key.
     */
    fun shiftToMatch(sheetKey: Key, heard: Key): Int {
        fun majorTonic(k: Key) = if ((k.type.steps.getOrNull(2) ?: 4) == 3) (k.tonic + 3) % 12 else k.tonic
        var d = ((majorTonic(heard) - majorTonic(sheetKey)) % 12 + 12) % 12
        if (d > 6) d -= 12
        return d
    }
}

/** The songbook on the phone: one small text file per song. */
class SongbookStore(root: File) {
    private val dir = File(root, "songbook").apply { mkdirs() }

    fun list(): List<SongSheet> = (dir.listFiles() ?: emptyArray())
        .filter { it.name.endsWith(".txt") }
        .mapNotNull { f -> SongSheet.parse(f.name.removeSuffix(".txt"), f.readText()) }
        .sortedBy { (it.title + " " + it.artist).lowercase() }

    fun save(s: SongSheet) {
        s.updated = System.currentTimeMillis()
        val tmp = File(dir, s.id + ".tmp")
        tmp.writeText(s.serialize())
        tmp.renameTo(File(dir, s.id + ".txt"))
    }

    fun delete(s: SongSheet) { File(dir, s.id + ".txt").delete() }

    fun newId() = System.currentTimeMillis().toString()

    /** All songs in one text file, for backup. */
    fun exportAll(): String = buildString {
        append(HEADER).append('\n')
        for (s in list()) append(SEP).append(s.id).append('\n').append(s.serialize())
    }

    fun importAll(text: String): Pair<Int, Int>? {
        if (!text.trimStart().startsWith(HEADER)) return null
        val have = list()
        var added = 0
        var skipped = 0
        for (part in text.split(SEP).drop(1)) {
            val nl = part.indexOf('\n')
            if (nl < 0) continue
            val id = part.substring(0, nl).trim()
            val s = SongSheet.parse(id, part.substring(nl + 1).trim()) ?: continue
            if (have.any { it.id == id || (it.title == s.title && it.artist == s.artist && it.lines.size == s.lines.size) }) { skipped++; continue }
            save(s); added++
        }
        return added to skipped
    }

    companion object {
        const val HEADER = "ChordFinder songbook v1"
        const val SEP = "#### SONG "
    }
}
