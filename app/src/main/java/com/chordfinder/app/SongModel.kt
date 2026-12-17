package com.chordfinder.app

import java.io.File

/** The parts of a song. */
enum class SectionKind(val hebrew: String) {
    VERSE("בית"),
    CHORUS("פזמון"),
    CPART("C part")
}

class Section(val kind: SectionKind) {
    /** The progression used for ideas and loops (from the main take, or entered by hand). */
    val chords = ArrayList<Chord>()
    /** Length of each chord in beats (same order as [chords]); 4 = one bar of 4/4. */
    val beats = ArrayList<Int>()
    /** Length of chord [i] in beats. */
    fun beatsOf(i: Int): Int = beats.getOrNull(i)?.takeIf { it > 0 } ?: 4
    /** Keeps [beats] the same length as [chords] (missing lengths = one bar). */
    fun fixBeats() {
        while (beats.size < chords.size) beats.add(4)
        while (beats.size > chords.size) beats.removeAt(beats.size - 1)
    }
    fun beatList(): List<Int> { fixBeats(); return beats.toList() }
    fun setProgression(c: List<Chord>, b: List<Int>?) {
        chords.clear(); chords.addAll(c)
        beats.clear(); if (b != null) beats.addAll(b)
        fixBeats()
    }
    fun append(c: List<Chord>, b: List<Int>?) {
        fixBeats()
        chords.addAll(c)
        beats.addAll(b ?: c.map { 4 })
        fixBeats()
    }
    fun insert(i: Int, c: Chord, b: Int) { fixBeats(); chords.add(i, c); beats.add(i, b) }
    fun removeAt(i: Int) { fixBeats(); chords.removeAt(i); beats.removeAt(i) }
    /** Lyrics or notes. */
    var text = ""
    /** File name of the take chosen as this section's main version. */
    var mainTake: String? = null
}

/**
 * A recorded take, stored compressed (HE-AAC .m4a) inside the song's folder. Once analysed it
 * keeps the chords as played (with timing) and the tempo and beat position.
 */
class Take(val fileName: String, var name: String, val created: Long, var seconds: Double, var section: SectionKind?) {
    var analysis: SongAnalysis? = null
    var bpm = 0.0
    /** Time of the first beat (s); with [bpm] this gives the beat grid. */
    var firstBeat = 0.0
    val analysed: Boolean get() = analysis != null
    /** A sung or hummed melody (not a version of the part): kept as notes for harmonizing. */
    var melody = false
    var melodyNotes: Melody? = null
}

class Song(val id: String) {
    var name = "שיר חדש"
    /** Set by the user; null = worked out from the chords. */
    var manualKey: Key? = null
    var bpm = 90
    var created = System.currentTimeMillis()
    var updated = created
    var instrument = 0  // 0 = guitar, 1 = piano, for playing progressions
    /** The user set the tempo by hand; recordings no longer change it. */
    var bpmManual = false
    /** Metronome when recording: 0 = off, 1 = count-in only, 2 = count-in and clicks, 3 = count-in and drums. */
    var metronome = 0
    /** Accompaniment pattern for loops and ideas. */
    var style = SynthMath.Style.STRUM
    /** Drums under loops and ideas. */
    var drums = SynthMath.Drums.NONE
    val sections = SectionKind.values().map { Section(it) }
    val takes = ArrayList<Take>()

    fun section(k: SectionKind) = sections.first { it.kind == k }

    fun takesOf(k: SectionKind?) = takes.filter { it.section == k && !it.melody }.sortedByDescending { it.created }

    fun melodiesOf(k: SectionKind?) = takes.filter { it.section == k && it.melody }.sortedByDescending { it.created }

    fun mainTake(k: SectionKind): Take? {
        val sec = section(k)
        return takes.firstOrNull { it.section == k && it.fileName == sec.mainTake }
            ?: takesOf(k).firstOrNull()?.also { sec.mainTake = it.fileName }
    }

    /** The song's key: the user's choice, or the key that best fits all its chords. */
    val key: Key? get() = manualKey ?: section(SectionKind.VERSE).chords.let { v ->
        // The verse sets the key (a chorus in another key must not move it); without a verse, all parts
        if (v.size >= 2) SongKeys.infer(v, v.firstOrNull()) else SongKeys.infer(sections.flatMap { it.chords }, v.firstOrNull())
    }

    val keyIsAuto: Boolean get() = manualKey == null

    fun serialize(): String = buildString {
        append("S1\n")
        append("name=").append(esc(name)).append('\n')
        manualKey?.let { append("key=").append(it.tonic).append(';').append(it.type.name).append('\n') }
        append("bpm=").append(bpm).append('\n')
        append("created=").append(created).append('\n')
        append("updated=").append(updated).append('\n')
        append("instrument=").append(instrument).append('\n')
        append("bpmManual=").append(if (bpmManual) 1 else 0).append('\n')
        append("metro=").append(metronome).append('\n')
        append("style=").append(style.name).append('\n')
        append("drums=").append(drums.name).append('\n')
        for (s in sections) {
            append("sec=").append(s.kind.name).append('|')
            append(s.chords.indices.joinToString(",") { i ->
                val c = s.chords[i]; val b = s.beatsOf(i)
                "${c.root}:${c.quality.name}" + if (b != 4) ":$b" else ""
            }).append('|')
            append(esc(s.text)).append('|')
            append(esc(s.mainTake ?: "")).append('\n')
        }
        for (t in takes) {
            append("take=").append(esc(t.fileName)).append('|').append(esc(t.name)).append('|').append(t.created).append('|')
                .append("%.2f".format(java.util.Locale.US, t.seconds)).append('|').append(t.section?.name ?: "-").append('|')
                .append("%.3f".format(java.util.Locale.US, t.bpm)).append('|')
                .append("%.4f".format(java.util.Locale.US, t.firstBeat)).append('|')
                .append(esc(t.analysis?.serialize() ?: "")).append('|')
                .append(if (t.melody) "m" else "").append('|')
                .append(t.melodyNotes?.serialize() ?: "").append('|')
                .append("%.3f".format(java.util.Locale.US, t.melodyNotes?.offset ?: 0.0)).append('|')
                .append("%.2f".format(java.util.Locale.US, t.melodyNotes?.bpm ?: 0.0)).append('\n')
        }
    }

    companion object {
        fun parse(id: String, text: String): Song? = try {
            val s = Song(id)
            val lines = text.lines()
            if (lines.firstOrNull()?.trim() != "S1") throw IllegalArgumentException()
            for (l in lines.drop(1)) {
                val eq = l.indexOf('=')
                if (eq < 0) continue
                val k = l.substring(0, eq)
                val v = l.substring(eq + 1)
                when (k) {
                    "name" -> s.name = unesc(v)
                    "key" -> { val p = v.split(';'); s.manualKey = Key(p[0].toInt(), ScaleType.valueOf(p[1])) }
                    "bpm" -> s.bpm = v.toInt()
                    "created" -> s.created = v.toLong()
                    "updated" -> s.updated = v.toLong()
                    "instrument" -> s.instrument = v.toInt()
                    "bpmManual" -> s.bpmManual = v == "1"
                    "metro" -> s.metronome = v.toIntOrNull()?.coerceIn(0, 3) ?: 0
                    "style" -> s.style = SynthMath.Style.values().firstOrNull { it.name == v } ?: SynthMath.Style.STRUM
                    "drums" -> s.drums = SynthMath.Drums.values().firstOrNull { it.name == v } ?: SynthMath.Drums.NONE
                    "sec" -> {
                        val p = splitTop(v)
                        val sec = s.section(SectionKind.valueOf(p[0]))
                        sec.chords.clear(); sec.beats.clear()
                        if (p[1].isNotEmpty()) for (c in p[1].split(',')) {
                            val f = c.split(':')
                            sec.chords.add(Chord(f[0].toInt(), Quality.valueOf(f[1])))
                            sec.beats.add(f.getOrNull(2)?.toIntOrNull()?.coerceIn(1, 16) ?: 4)
                        }
                        sec.text = unesc(p.getOrElse(2) { "" })
                        sec.mainTake = unesc(p.getOrElse(3) { "" }).ifEmpty { null }
                    }
                    "take" -> {
                        val p = splitTop(v)
                        val t = Take(unesc(p[0]), unesc(p[1]), p[2].toLong(), p[3].toDouble(),
                            if (p[4] == "-") null else SectionKind.valueOf(p[4]))
                        t.bpm = p.getOrElse(5) { "0" }.toDoubleOrNull() ?: 0.0
                        t.firstBeat = p.getOrElse(6) { "0" }.toDoubleOrNull() ?: 0.0
                        val an = unesc(p.getOrElse(7) { "" })
                        if (an.isNotEmpty()) t.analysis = SongAnalysis.parse(an)
                        t.melody = p.getOrElse(8) { "" } == "m"
                        val mn = p.getOrElse(9) { "" }
                        if (t.melody && mn.isNotEmpty()) t.melodyNotes = Melody.parse(mn, p.getOrElse(10) { "0" }.toDoubleOrNull() ?: 0.0, p.getOrElse(11) { "0" }.toDoubleOrNull() ?: 0.0)
                        s.takes.add(t)
                    }
                }
            }
            s
        } catch (e: Exception) {
            null
        }

        /** Escapes text so it fits on one line and never contains the field separator. */
        fun esc(s: String): String = s.replace("\\", "\\\\").replace("\n", "\\n").replace("|", "\\p").replace("\r", "")

        fun unesc(s: String): String {
            val b = StringBuilder()
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    when (s[i + 1]) {
                        'n' -> b.append('\n')
                        'p' -> b.append('|')
                        '\\' -> b.append('\\')
                        else -> b.append(s[i + 1])
                    }
                    i += 2
                } else { b.append(c); i++ }
            }
            return b.toString()
        }

        /** Splits on '|' (escaped bars are written as \p, so a plain split is safe). */
        private fun splitTop(v: String) = v.split('|')
    }
}

/** Songs on the phone: one folder per song with its text file and its takes. */
class SongStore(root: File) {
    val dir = File(root, "mysongs").apply { mkdirs() }

    /** Everything in My Songs (texts and recordings) as one zip, written to [out]. Returns the song count. */
    fun backup(out: java.io.OutputStream): Int {
        var n = 0
        java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(out)).use { z ->
            for (d in dir.listFiles() ?: emptyArray()) {
                if (!d.isDirectory || !File(d, "song.txt").exists()) continue
                n++
                for (f in d.listFiles() ?: emptyArray()) {
                    if (!f.isFile) continue
                    z.putNextEntry(java.util.zip.ZipEntry("mysongs/${d.name}/${f.name}"))
                    f.inputStream().use { it.copyTo(z) }
                    z.closeEntry()
                }
            }
        }
        return n
    }

    /**
     * Restores a backup made by [backup]. Songs that are already here are kept; songs from
     * the backup are added (a song with the same id is replaced only if [replace]). Returns the songs added.
     */
    fun restore(input: java.io.InputStream, replace: Boolean = false): Int {
        val added = HashSet<String>()
        val skip = HashSet<String>()
        java.util.zip.ZipInputStream(java.io.BufferedInputStream(input)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val parts = e.name.split('/')
                // Only "mysongs/<id>/<file>", with safe names
                if (e.isDirectory || parts.size != 3 || parts[0] != "mysongs" ||
                    !parts[1].matches(Regex("[A-Za-z0-9_\\-]+")) || !parts[2].matches(Regex("[A-Za-z0-9_.\\-]+"))) continue
                val id = parts[1]
                if (id in skip) continue
                val folder = File(dir, id)
                if (id !in added) {
                    if (folder.exists() && !replace) { skip.add(id); continue }
                    folder.mkdirs(); added.add(id)
                }
                File(folder, parts[2]).outputStream().use { z.copyTo(it) }
            }
        }
        return added.count { File(File(dir, it), "song.txt").exists() }
    }

    fun list(): List<Song> = (dir.listFiles() ?: emptyArray())
        .filter { it.isDirectory }
        .mapNotNull { d -> File(d, "song.txt").takeIf { it.exists() }?.let { Song.parse(d.name, it.readText()) } }
        .sortedByDescending { it.updated }

    fun create(name: String): Song {
        val id = System.currentTimeMillis().toString()
        val s = Song(id)
        s.name = name.trim().ifEmpty { "שיר חדש" }
        save(s)
        return s
    }

    fun save(s: Song) {
        s.updated = System.currentTimeMillis()
        val d = folder(s)
        d.mkdirs()
        val tmp = File(d, "song.txt.tmp")
        tmp.writeText(s.serialize())
        tmp.renameTo(File(d, "song.txt"))
    }

    fun delete(s: Song) {
        folder(s).deleteRecursively()
    }

    fun folder(s: Song) = File(dir, s.id)

    fun takeFile(s: Song, t: Take) = File(folder(s), t.fileName)

    fun newTakeFile(s: Song): File {
        folder(s).mkdirs()
        return File(folder(s), "take_${System.currentTimeMillis()}.m4a")
    }

    fun deleteTake(s: Song, t: Take) {
        takeFile(s, t).delete()
        s.takes.remove(t)
        save(s)
    }

    fun bytes(s: Song): Long = (folder(s).listFiles() ?: emptyArray()).sumOf { it.length() }

    fun totalBytes(): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}

object SongKeys {
    /** Key that best fits a list of chords (major or minor). The first chord of the verse gets extra weight. */
    fun infer(chords: List<Chord>, first: Chord?): Key? {
        if (chords.isEmpty()) return null
        val h = DoubleArray(12)
        for (c in chords) {
            for (pc in c.pitchClasses()) h[pc] += 1.0
            h[c.root] += 1.0
        }
        if (first != null) { h[first.root] += 2.0; for (pc in first.pitchClasses()) h[pc] += 0.5 }
        return KeyDetector.rank(h, false).firstOrNull()?.key
    }
}

/** One suggested progression. */
class Idea(
    val chords: List<Chord>,
    val title: String,
    val why: String,
    /** Uses chords from a Middle-Eastern scale. */
    val eastern: Boolean,
    /** The scale the chords come from, when there is one (used to check the idea). */
    val source: Key?,
    /** Length of each chord in beats (4 = a bar). */
    val beats: List<Int> = chords.map { 4 },
    /** The idea moves to this key (a key change for the chorus). */
    val newKey: Key? = null
) {
    val totalBeats: Int get() = beats.sum()
    /** Not the plain "one chord per bar, four bars" shape. */
    val rhythmic: Boolean get() = beats.any { it != 4 } || chords.size > 4
}

/** Chords written by bar: "C G | Am F | Dm" (a chord longer than a bar continues with "–"). */
object BarText {
    fun of(chords: List<Chord>, beats: List<Int>, sp: Spelling): String {
        val sb = StringBuilder()
        var pos = 0
        for ((i, c) in chords.withIndex()) {
            val b = beats.getOrElse(i) { 4 }
            if (i > 0) sb.append(if (pos % 4 == 0) "  |  " else "  ")
            sb.append(c.name(sp))
            var left = b
            var p = pos
            // Further bars of a long chord
            while (true) {
                val toBar = 4 - p % 4
                if (left <= toBar) break
                left -= toBar; p += toBar
                sb.append("  |  –")
            }
            pos += b
        }
        return sb.toString()
    }
}

/**
 * Suggests chord progressions for a section, from music theory: the song's key, its
 * related keys, and nearby Middle-Eastern scales (Hijaz, Kurd, Nahawand). Works offline.
 */
object IdeaGen {
    private class T(val title: String, val why: String, val eastern: Boolean, val chords: List<Pair<Int, Quality>>,
                    val fits: Set<SectionKind>, val source: ((Int) -> Key?)? = null)

    private val M = Quality.MAJ
    private val m = Quality.MIN
    private val D7 = Quality.DOM7
    private val ALL = SectionKind.values().toSet()
    private val CH = setOf(SectionKind.CHORUS, SectionKind.CPART)
    private val CP = setOf(SectionKind.CPART)
    private val VC = setOf(SectionKind.VERSE, SectionKind.CHORUS)

    private fun p(vararg x: Pair<Int, Quality>) = x.toList()

    // Templates are written as (semitones above the tonic, chord quality)
    private val MAJOR = listOf(
        T("פתיחה בדרגה IV", "הפזמון מתחיל מ-IV ונותן תחושת 'הרמה' לעומת הבית", false, p(5 to M, 7 to M, 0 to M, 9 to m), CH, { Key(it, ScaleType.MAJOR) }),
        T("המהלך הקלאסי", "I–V–vi–IV, המהלך הנפוץ ביותר בפופ", false, p(0 to M, 7 to M, 9 to m, 5 to M), VC, { Key(it, ScaleType.MAJOR) }),
        T("פתיחה במינור המקביל", "מתחיל ב-vi: אותו סולם, צבע רגשי יותר", false, p(9 to m, 5 to M, 0 to M, 7 to M), ALL, { Key(it, ScaleType.MAJOR) }),
        T("ii–V–I", "מהלך שמוביל בבטחה חזרה לטוניקה", false, p(2 to m, 7 to M, 0 to M, 9 to m), ALL, { Key(it, ScaleType.MAJOR) }),
        T("מעגל קווינטות", "vi–ii–V–I: כל אקורד מושך לבא אחריו", false, p(9 to m, 2 to m, 7 to M, 0 to M), CH, { Key(it, ScaleType.MAJOR) }),
        T("דומיננט משני", "III7 (מז'ור עם ספטימה) מושך בחוזקה ל-vi", false, p(0 to M, 4 to D7, 9 to m, 5 to M), CH, null),
        T("שאולים מהמינור (bVI–bVII)", "אקורדים מהמינור המקביל: סיום אפי ורחב", false, p(8 to M, 10 to M, 0 to M, 0 to M), CH, null),
        T("iv מינורי", "IV ואז iv: רגע נוגה לפני החזרה הביתה", false, p(0 to M, 5 to M, 5 to m, 0 to M), CH, null),
        T("bVII מיקסולידי", "I–bVII–IV–I, צליל רוק פתוח", false, p(0 to M, 10 to M, 5 to M, 0 to M), ALL, { Key(it, ScaleType.MIXOLYDIAN) }),
        // Eastern
        T("קדנצה אנדלוסית", "ירידה מהמינור המקביל עד אקורד מז'ור על V שלו (חיג'אז), צליל ספרדי-מזרחי", true, p(9 to m, 7 to M, 5 to M, 4 to M), CH, null),
        T("חיג'אז על הטוניקה", "אותו בסיס, סולם חיג'אז: הדרגה b2 נותנת את הצבע המזרחי", true, p(0 to M, 1 to M, 10 to m, 0 to M), CP, { Key(it, ScaleType.HIJAZ) }),
        T("חיג'אז על V", "iv מינורי ו-bVI שייכים לחיג'אז על V, וחוזרים הביתה דרך V", true, p(0 to M, 5 to m, 8 to M, 7 to M), CH, null),
        T("כורד על המינור המקביל", "האקורד שחצי טון מעל ה-vi נותן צבע מזרחי עדין", true, p(9 to m, 10 to M, 0 to M, 9 to m), CP, { Key((it + 9) % 12, ScaleType.KURD) }),
        T("נהוונד של המקביל", "המינור ההרמוני של vi: אקורד מז'ור על V שלו", true, p(9 to m, 2 to m, 4 to M, 9 to m), CH, { Key((it + 9) % 12, ScaleType.HARMONIC_MINOR) }),
        T("נהוונד על הטוניקה", "אותה טוניקה במינור הרמוני: מעבר דרמטי למינור", true, p(0 to m, 5 to m, 7 to M, 0 to m), CP, { Key(it, ScaleType.HARMONIC_MINOR) })
    )

    private val MINOR = listOf(
        T("המז'ור המקביל", "הפזמון עובר לצד המז'ורי של אותו סולם", false, p(3 to M, 10 to M, 0 to m, 8 to M), CH, { Key(it, ScaleType.MINOR) }),
        T("VI–VII–i", "עלייה אפית שנוחתת על הטוניקה", false, p(8 to M, 10 to M, 0 to m, 0 to m), CH, { Key(it, ScaleType.MINOR) }),
        T("פופ מינורי", "i–VI–III–VII, מהלך מינורי מוכר", false, p(0 to m, 8 to M, 3 to M, 10 to M), ALL, { Key(it, ScaleType.MINOR) }),
        T("מעגל קווינטות", "iv–VII–III–VI: כל אקורד מושך לבא אחריו", false, p(5 to m, 10 to M, 3 to M, 8 to M), CH, { Key(it, ScaleType.MINOR) }),
        T("VI–iv–i–V", "סיום על V מז'ור שמחזיר בחוזקה לבית", false, p(8 to M, 5 to m, 0 to m, 7 to M), CH, { Key(it, ScaleType.HARMONIC_MINOR) }),
        T("דורי", "IV מז'ור בתוך מינור: צבע פתוח ואופטימי", false, p(0 to m, 5 to M, 10 to M, 0 to m), ALL, { Key(it, ScaleType.DORIAN) }),
        T("דומיננט משני ל-iv", "הטוניקה הופכת למז'ור עם ספטימה ומושכת ל-iv", false, p(0 to m, 0 to D7, 5 to m, 7 to M), CP, null),
        // Eastern
        T("קדנצה אנדלוסית", "i–VII–VI–V, ירידה שנגמרת באקורד מז'ור על V (חיג'אז)", true, p(0 to m, 10 to M, 8 to M, 7 to M), ALL, null),
        T("חיג'אז על V", "כל האקורדים מחיג'אז על V: הצליל של מוזיקה מזרחית ויוונית", true, p(7 to M, 8 to M, 5 to m, 7 to M), CH, { Key((it + 7) % 12, ScaleType.HIJAZ) }),
        T("נהוונד", "i–iv–V7–i: המינור ההרמוני, בסיס להרבה שירים מזרחיים", true, p(0 to m, 5 to m, 7 to D7, 0 to m), ALL, { Key(it, ScaleType.HARMONIC_MINOR) }),
        T("כורד על הטוניקה", "האקורד חצי טון מעל הטוניקה (bII) נותן צבע כורד מובהק", true, p(0 to m, 1 to M, 0 to m, 10 to m), CP, { Key(it, ScaleType.KURD) }),
        T("חיג'אז על הטוניקה", "מעבר לטוניקה מז'ורית עם bII: תחושה מזרחית חזקה", true, p(0 to M, 1 to M, 10 to m, 0 to M), CP, { Key(it, ScaleType.HIJAZ) })
    )

    private val HIJAZ = listOf(
        T("חיג'אז בסיסי", "I–bII–I: הלב של החיג'אז", true, p(0 to M, 1 to M, 0 to M, 0 to M), ALL, { Key(it, ScaleType.HIJAZ) }),
        T("דרך iv", "iv מינורי ואז bII בחזרה לטוניקה", true, p(0 to M, 5 to m, 1 to M, 0 to M), ALL, { Key(it, ScaleType.HIJAZ) }),
        T("iv–bVII–bII–I", "מסלול ארוך יותר בתוך החיג'אז", true, p(5 to m, 10 to m, 1 to M, 0 to M), CH, { Key(it, ScaleType.HIJAZ) }),
        T("המינור של הסולם", "החיג'אז הוא V של מינור הרמוני: ביקור במינור וחזרה", true, p(5 to m, 10 to m, 0 to M, 0 to M), CH, { Key((it + 5) % 12, ScaleType.HARMONIC_MINOR) }),
        T("קדנצה אנדלוסית", "ירידה מה-iv עד הטוניקה המז'ורית", true, p(5 to m, 3 to M, 1 to M, 0 to M), CP, null),
        T("מעבר למז'ור", "ביקור באקורדים מז'וריים 'רגילים' לניגוד", false, p(3 to M, 8 to M, 1 to M, 0 to M), CP, null)
    )

    /**
     * Ideas for [target], best first. [existing] are the song's current progressions, used to
     * build variations of the user's own chords and to avoid repeating a section.
     */
    fun ideas(key: Key, target: SectionKind, existing: Map<SectionKind, List<Chord>>, existingBeats: Map<SectionKind, List<Int>>? = null): List<Idea> {
        val t = key.tonic
        val third = key.type.steps.getOrNull(2) ?: 4
        val family = when {
            key.type == ScaleType.HIJAZ || key.type == ScaleType.HIJAZ_KAR -> HIJAZ
            third == 3 -> MINOR
            else -> MAJOR
        }
        val avoid = existing.values.filter { it.isNotEmpty() }.toSet()
        val verse = existing[SectionKind.VERSE].orEmpty()
        val out = ArrayList<Pair<Double, Idea>>()
        for ((i, tpl) in family.withIndex()) {
            val chords = tpl.chords.map { (off, q) -> Chord((t + off) % 12, q) }
            if (chords in avoid) continue
            var score = 100.0 - i
            if (target in tpl.fits) score += 50
            // A chorus or C part should not open on the same chord as the verse
            if (target != SectionKind.VERSE && verse.isNotEmpty() && chords.first() == verse.first()) score -= 30
            if (target == SectionKind.CPART && tpl.eastern) score += 15
            out.add(score to Idea(chords, tpl.title, tpl.why, tpl.eastern, tpl.source?.invoke(t)))
        }
        // Variations of the user's own verse
        if (target != SectionKind.VERSE && verse.size >= 2) {
            val rot = verse.drop(verse.size / 2) + verse.take(verse.size / 2)
            if (rot != verse && rot !in avoid) out.add(140.0 to Idea(rot, "הבית שלך, מנקודה אחרת", "אותם אקורדים, מתחילים מאמצע המהלך: מוכר אבל חדש", false, null))
            val sub = verse.mapIndexed { i, c -> if (i % 2 == 1) relative(c) else c }
            if (sub != verse && sub !in avoid) out.add(135.0 to Idea(sub, "הבית שלך עם החלפות", "כל אקורד שני הוחלף במקביל שלו (מז'ור ↔ מינור): אותה תנועה, צבע אחר", false, null))
        }
        // Ideas with other rhythms and lengths: two chords in a bar, passing chords, 8 bars
        val best = family.withIndex().sortedByDescending { (i, tpl) -> (if (target in tpl.fits) 50 else 0) - i }
            .map { (_, tpl) -> tpl.chords.map { (off, q) -> Chord((t + off) % 12, q) } }
            .filter { it !in avoid }
        out.addAll(rhythmIdeas(key, family, target, best, existing[target].orEmpty(), existingBeats?.get(target)))
        if (target != SectionKind.VERSE) out.addAll(keyChangeIdeas(key, target, avoid))

        // Interleave so the first screen has plain ideas, new rhythms and Eastern colours
        val sorted = out.sortedByDescending { it.first }.map { it.second }
        val special = ArrayDeque(sorted.filter { it.rhythmic })
        val west = ArrayDeque(sorted.filter { !it.eastern && !it.rhythmic })
        val east = ArrayDeque(sorted.filter { it.eastern && !it.rhythmic })
        val result = ArrayList<Idea>()
        val order = listOf(west, special, east, west, special, east)
        while (west.isNotEmpty() || east.isNotEmpty() || special.isNotEmpty()) {
            for (q in order) {
                val x = q.removeFirstOrNull() ?: listOf(west, special, east).firstNotNullOfOrNull { it.removeFirstOrNull() }
                if (x != null && result.none { it.chords == x.chords && it.beats == x.beats }) result.add(x)
            }
        }
        return result
    }

    /**
     * The chorus in another key. The first bar is the dominant (V7) of the new key: played at
     * the end of the verse it opens the door to the new key. The new key's progression follows.
     */
    private fun keyChangeIdeas(key: Key, target: SectionKind, avoid: Set<List<Chord>>): List<Pair<Double, Idea>> {
        val res = ArrayList<Pair<Double, Idea>>()
        val minor = (key.type.steps.getOrNull(2) ?: 4) == 3 && key.type != ScaleType.HIJAZ && key.type != ScaleType.HIJAZ_KAR
        val hijaz = key.type == ScaleType.HIJAZ || key.type == ScaleType.HIJAZ_KAR
        val t = key.tonic
        class Move(val shift: Int, val type: ScaleType, val title: String, val why: String, val score: Double)
        val moves = if (minor) listOf(
            Move(3, ScaleType.MAJOR, "פזמון במז'ור המקביל", "הפזמון עובר למז'ור של אותם תווים: פתאום מואר ופתוח", 122.0),
            Move(2, ScaleType.MINOR, "פזמון טון למעלה", "אותו מצב רוח, גבוה יותר: הפזמון 'מרים' את השיר", 116.0),
            Move(1, ScaleType.MINOR, "פזמון חצי טון למעלה", "קפיצה דרמטית, כמו בסוף שירי פופ ואירוויזיון", 106.0),
            Move(7, ScaleType.MINOR, "פזמון בסולם הדומיננטה", "מינור על V: מתח, ומשם חזרה טבעית לבית", 100.0)
        ) else if (hijaz) listOf(
            Move(5, ScaleType.MINOR, "פזמון במינור של הסולם", "החיג'אז הוא V של מינור: הפזמון 'נוחת' במינור הזה", 120.0),
            Move(2, ScaleType.HIJAZ, "חיג'אז טון למעלה", "אותו צבע, גבוה יותר: הפזמון מרים", 110.0)
        ) else listOf(
            Move(2, ScaleType.MAJOR, "פזמון טון למעלה", "אותו מצב רוח, גבוה יותר: הפזמון 'מרים' את השיר", 120.0),
            Move(1, ScaleType.MAJOR, "פזמון חצי טון למעלה", "קפיצה דרמטית, כמו בסוף שירי פופ ואירוויזיון", 110.0),
            Move(5, ScaleType.MAJOR, "פזמון בסולם הדרגה IV", "מעבר רך: הסולם החדש קרוב מאוד, הפזמון נשמע 'פתוח'", 112.0),
            Move(9, ScaleType.MINOR, "פזמון במינור המקביל", "אותם תווים, מרכז אחר: הפזמון נעשה רגשי יותר", 104.0)
        )
        for (mv in moves) {
            val nk = Key((t + mv.shift) % 12, mv.type)
            val fam = when (mv.type) { ScaleType.HIJAZ -> HIJAZ; ScaleType.MINOR -> MINOR; else -> MAJOR }
            // A progression that starts on the new tonic, so the new key is heard at once
            val tpl = fam.firstOrNull { target in it.fits && !it.eastern && it.chords.first().first == 0 }
                ?: fam.firstOrNull { !it.eastern && it.chords.first().first == 0 } ?: fam.first()
            val body = tpl.chords.map { (off, q) -> Chord((nk.tonic + off) % 12, q) }
            if (body in avoid) continue
            val prep = Chord((nk.tonic + 7) % 12, Quality.DOM7)
            val back = Chord((t + 7) % 12, Quality.DOM7)
            val chords = if (body.first() == prep) body else listOf(prep) + body
            val beats = chords.map { 4 }
            val sp = nk.spelling
            res.add(mv.score to Idea(chords, mv.title + " (${nk.name()})",
                "${mv.why}. התיבה הראשונה (${prep.name(sp)}) היא אקורד ההכנה, לנגן בסוף הבית; כדי לחזור לבית: ${back.name(key.spelling)}",
                hijaz || mv.type == ScaleType.HIJAZ, null, beats, nk))
        }
        return res
    }

    /** Dominant seventh that leads to [c] (its V7). */
    private fun dominantOf(c: Chord) = Chord((c.root + 7) % 12, Quality.DOM7)

    /**
     * Progressions that break the "four chords, one per bar" box: two chords in a bar, a bar
     * split at the end (turnaround), secondary dominants between the chords, a chromatic line,
     * a sus4 that resolves, 8-bar question-and-answer phrases, and an answer to your own chords.
     */
    private fun rhythmIdeas(key: Key, family: List<T>, target: SectionKind, best: List<List<Chord>>,
                            own: List<Chord>, ownBeats: List<Int>?): List<Pair<Double, Idea>> {
        val t = key.tonic
        val res = ArrayList<Pair<Double, Idea>>()
        fun c(off: Int, q: Quality) = Chord((t + off) % 12, q)
        val minor = family === MINOR
        val hijaz = family === HIJAZ
        val tonic = when { hijaz -> c(0, M); minor -> c(0, m); else -> c(0, M) }
        val five = when { hijaz -> c(1, M); minor -> c(7, D7); else -> c(7, M) }   // what leads home
        val pre = when { hijaz -> c(5, m); minor -> c(5, m); else -> c(5, M) }     // before it
        val a = best.getOrNull(0) ?: return res
        val b = best.getOrNull(1) ?: a
        val src = if (hijaz) Key(t, ScaleType.HIJAZ) else null
        fun add(score: Double, chords: List<Chord>, beats: List<Int>, title: String, why: String, eastern: Boolean = hijaz, source: Key? = src) {
            if (chords.size != beats.size || chords.isEmpty()) return
            // Two equal chords next to each other are one longer chord
            val cc = ArrayList<Chord>(); val bb = ArrayList<Int>()
            for (i in chords.indices) {
                if (cc.isNotEmpty() && cc.last() == chords[i]) bb[bb.size - 1] += beats[i] else { cc.add(chords[i]); bb.add(beats[i]) }
            }
            // Whole bars only: the last chord rings to the end of its bar
            val rest = (4 - bb.sum() % 4) % 4
            bb[bb.size - 1] += rest
            res.add(score to Idea(cc, title, why, eastern, source, bb))
        }

        // Two chords in each bar: the same moves, twice as fast
        add(118.0, a, a.map { 2 }, "שני אקורדים בתיבה", "אותו מהלך, החלפה כל שתי פעמות: תנועה ואנרגיה, טוב לפזמון או למעבר")
        // Eight chords, two per bar: two progressions one after the other
        if (b != a) add(112.0, a + b, (a + b).map { 2 }, "8 אקורדים ב-4 תיבות", "שני מהלכים ברצף, שניים בכל תיבה: בית עשיר בלי להאריך אותו")
        // Turnaround: the last bar splits and leads back to the start
        run {
            val lead = dominantOf(a.first())
            if (lead != a.last()) add(110.0, a + lead, a.dropLast(1).map { 4 } + listOf(2, 2), "תיבה מפוצלת בסוף",
                "בחצי השני של התיבה האחרונה בא V7 של האקורד הראשון: מושך חזרה להתחלה (turnaround)", eastern = false, source = null)
        }
        // Secondary dominants between the chords
        run {
            val ch = ArrayList<Chord>(); val bt = ArrayList<Int>()
            for (i in a.indices) {
                val next = a.getOrNull(i + 1)
                if (next != null && next.quality != Quality.DIM && dominantOf(next) != a[i]) { ch.add(a[i]); bt.add(2); ch.add(dominantOf(next)); bt.add(2) }
                else { ch.add(a[i]); bt.add(4) }
            }
            add(104.0, ch, bt, "דומיננטות משניות בדרך", "לפני כל אקורד, בחצי התיבה שלפניו, הדומיננט שלו: כל מעבר נשמע 'מוביל'", eastern = false, source = null)
        }
        // Chromatic line over the tonic (line cliché)
        if (minor) add(100.0, listOf(c(0, m), c(0, Quality.MMAJ7), c(0, Quality.MIN7), c(0, Quality.MIN6)), listOf(4, 4, 4, 4),
            "קו כרומטי יורד", "אותו אקורד, ותו אחד בתוכו יורד חצי טון בכל תיבה: מלנכולי וקולנועי", eastern = false, source = null)
        else if (!hijaz) add(100.0, listOf(c(0, M), c(0, Quality.MAJ7), c(0, D7), c(5, M), c(5, m)), listOf(4, 4, 4, 2, 2),
            "קו כרומטי ו-iv מינורי", "I–Imaj7–I7 (קו יורד בתוך האקורד) ואז IV שהופך למינור: מעברים רכים", eastern = false, source = null)
        // sus4 that resolves at the end
        if (!hijaz) {
            val v = c(7, M)
            add(98.0, a.dropLast(1) + listOf(Chord(v.root, Quality.SUS4), if (minor) c(7, D7) else v), a.dropLast(1).map { 4 } + listOf(2, 2),
                "מתח sus4 בסוף", "בתיבה האחרונה V עם sus4 שנפתר: מתח קטן ממש לפני החזרה", eastern = false, source = null)
        }
        // Eight bars: a question and an answer that comes home
        run {
            val answer = listOf(a[0], a[1], pre, five, tonic)
            add(108.0, a + answer, a.map { 4 } + listOf(4, 4, 2, 2, 4), "שאלה ותשובה – 8 תיבות",
                "4 תיבות פתוחות, ואז אותה פתיחה שנסגרת הביתה (${if (hijaz) "iv–bII–I" else if (minor) "iv–V7–i" else "IV–V–I"}): בית ארוך שנשמע שלם",
                eastern = hijaz, source = null)
        }
        // Eastern rhythm: quick bII–I moves
        if (hijaz) add(115.0, listOf(c(0, M), c(1, M), c(0, M), c(5, m), c(1, M), c(0, M)), listOf(2, 2, 4, 2, 2, 4),
            "חיג'אז בתנועה מהירה", "I–bII הלוך ושוב בחצאי תיבות: הצליל הקלאסי של הליווי המזרחי", eastern = true, source = Key(t, ScaleType.HIJAZ))
        else if (minor) add(106.0, listOf(c(7, M), c(8, M), c(7, M), c(5, m), c(8, M), c(7, M)), listOf(2, 2, 4, 2, 2, 4),
            "חיג'אז על V בתנועה", "V–bVI הלוך ושוב בחצאי תיבות: מזרחי וקצבי, טוב לפזמון או לסולו", eastern = true, source = Key((t + 7) % 12, ScaleType.HIJAZ))
        else add(102.0, listOf(c(9, m), c(10, M), c(9, m), c(2, m), c(10, M), c(9, m)), listOf(2, 2, 4, 2, 2, 4),
            "כורד על vi בתנועה", "vi–bVII הלוך ושוב בחצאי תיבות: צבע מזרחי עדין ותנועה", eastern = true, source = Key((t + 9) % 12, ScaleType.KURD))

        // An answer to the chords already in this part: meant to be added after them
        if (own.size >= 2) {
            val ob = (0 until own.size).map { ownBeats?.getOrNull(it) ?: 4 }
            val first = own.take(2)
            val fb = ob.take(2)
            add(145.0, first + listOf(pre, five, tonic), fb + listOf(2, 2, 4), "תשובה למהלך שלך",
                "מתחיל כמו המהלך שכבר יש ב${target.hebrew} ונסגר הביתה. בחר \"הוסף בסוף\" כדי לקבל מהלך כפול", eastern = hijaz, source = null)
            val alt = own.mapIndexed { i, x -> if (i == own.size - 1) five else x }
            if (alt != own) add(140.0, alt, ob, "וריאציה שמובילה הלאה",
                "המהלך שלך, והאקורד האחרון מוחלף ב${five.name(key.spelling)} שמושך חזרה. טוב להוסיף בסוף לפני מעבר לחלק הבא", eastern = hijaz, source = null)
        }
        return res
    }

    /** Relative chord: C ↔ Am, Dm ↔ F. */
    private fun relative(c: Chord): Chord = when (c.quality) {
        Quality.MIN, Quality.MIN7 -> Chord((c.root + 3) % 12, Quality.MAJ)
        Quality.MAJ, Quality.MAJ7, Quality.DOM7 -> Chord((c.root + 9) % 12, Quality.MIN)
        else -> c
    }
}
