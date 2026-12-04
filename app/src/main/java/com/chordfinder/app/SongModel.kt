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
    val sections = SectionKind.values().map { Section(it) }
    val takes = ArrayList<Take>()

    fun section(k: SectionKind) = sections.first { it.kind == k }

    fun takesOf(k: SectionKind?) = takes.filter { it.section == k }.sortedByDescending { it.created }

    fun mainTake(k: SectionKind): Take? {
        val sec = section(k)
        return takes.firstOrNull { it.section == k && it.fileName == sec.mainTake }
            ?: takesOf(k).firstOrNull()?.also { sec.mainTake = it.fileName }
    }

    /** The song's key: the user's choice, or the key that best fits all its chords. */
    val key: Key? get() = manualKey ?: SongKeys.infer(sections.flatMap { it.chords }, section(SectionKind.VERSE).chords.firstOrNull())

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
        for (s in sections) {
            append("sec=").append(s.kind.name).append('|')
            append(s.chords.joinToString(",") { "${it.root}:${it.quality.name}" }).append('|')
            append(esc(s.text)).append('|')
            append(esc(s.mainTake ?: "")).append('\n')
        }
        for (t in takes) {
            append("take=").append(esc(t.fileName)).append('|').append(esc(t.name)).append('|').append(t.created).append('|')
                .append("%.2f".format(java.util.Locale.US, t.seconds)).append('|').append(t.section?.name ?: "-").append('|')
                .append("%.3f".format(java.util.Locale.US, t.bpm)).append('|')
                .append("%.4f".format(java.util.Locale.US, t.firstBeat)).append('|')
                .append(esc(t.analysis?.serialize() ?: "")).append('\n')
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
                    "sec" -> {
                        val p = splitTop(v)
                        val sec = s.section(SectionKind.valueOf(p[0]))
                        sec.chords.clear()
                        if (p[1].isNotEmpty()) for (c in p[1].split(',')) {
                            val (r, q) = c.split(':')
                            sec.chords.add(Chord(r.toInt(), Quality.valueOf(q)))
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
    val source: Key?
)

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
    fun ideas(key: Key, target: SectionKind, existing: Map<SectionKind, List<Chord>>): List<Idea> {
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
        // Interleave so the first screen always has both kinds
        val sorted = out.sortedByDescending { it.first }.map { it.second }
        val west = ArrayDeque(sorted.filter { !it.eastern })
        val east = ArrayDeque(sorted.filter { it.eastern })
        val result = ArrayList<Idea>()
        while (west.isNotEmpty() || east.isNotEmpty()) {
            repeat(2) { west.removeFirstOrNull()?.let { result.add(it) } }
            east.removeFirstOrNull()?.let { result.add(it) }
        }
        return result
    }

    /** Relative chord: C ↔ Am, Dm ↔ F. */
    private fun relative(c: Chord): Chord = when (c.quality) {
        Quality.MIN, Quality.MIN7 -> Chord((c.root + 3) % 12, Quality.MAJ)
        Quality.MAJ, Quality.MAJ7, Quality.DOM7 -> Chord((c.root + 9) % 12, Quality.MIN)
        else -> c
    }
}
