package app.couchdog.archive

/**
 * An episode's place, read from a name: its season and number, the episode's own name when the name gives one, the
 * text before the number (to check it's the show's name), and why it can't be used, when it can't.
 */
data class EpisodeNumber(val season: Int, val number: Int, val name: String?, val before: String = "", val refused: String? = null)

/** Reading the season and episode from a file's name (or a one-episode item's title), never guessing. */
object EpisodeNames {
    private val sxe = Regex("""(?<![a-z0-9])s[\s._-]{0,2}(\d{1,2})[\s._-]{0,2}e[\s._-]{0,2}(\d{1,3})(?!\d)""", RegexOption.IGNORE_CASE)
    /** `BonanzaS02e02`: digits on both sides of the `e` make the compact form clear even with a letter before it. */
    private val compact = Regex("""(?<!\d)s(\d{1,2})e(\d{1,3})(?!\d)""", RegexOption.IGNORE_CASE)
    private val nxnn = Regex("""(?<![\d.])(\d{1,2})x(\d{2,3})(?![\d])""", RegexOption.IGNORE_CASE)
    private val seasonEpisode = Regex("""season[\s._-]*(\d{1,2})\W{0,5}episode[\s._-]*(\d{1,3})(?!\d)""", RegexOption.IGNORE_CASE)
    /** Words about the copy, not the episode: never part of its name. */
    private val quality = Regex("""(?i)\b(hd|sd|uhd|\d{3,4}p|dvd ?rip|web-?dl|bluray|x264|h\.?264|xvid|remastered|restored|colou?rized)\b""")
    private val number = Regex("""(?<![\d.])(\d{1,3})(?![\d])""")

    /** Right after the number, a second one: `s01e01e02`, `s01e01-e02`, `s01e01-02`, `1x01-1x02`, `s01e01 & e02`. */
    private val double = Regex("""^[\s._]*(e[\s._-]?\d{1,3}(?!\d)|[-&+][\s._]*(e[\s._-]?\d{1,3}|\d{1,2}x\d{2,3}|\d{1,3})(?![\d]))""", RegexOption.IGNORE_CASE)
    /** After the number, a part: "Part 1", "pt.2", "CD1", "Part Two". */
    private val part = Regex("""(?i)\b(part|pt|cd)[\s._-]*(\d{1,2}|one|two|three|four|i{1,3}|iv)\b""")

    /** `S01E02`, `s01e19`, `s-01-e-02`, `2x08`, `Season 1 Episode 2`: its season and episode, or `null`. */
    fun numbered(name: String): EpisodeNumber? {
        val base = stripExtension(name)
        for (re in listOf(sxe, compact, seasonEpisode, nxnn)) {
            val m = re.find(base) ?: continue
            val season = m.groupValues[1].toInt()
            val episode = m.groupValues[2].toInt()
            if (episode == 0) return null
            return found(base, m.range, season, episode)
        }
        return null
    }

    /**
     * Absolute numbering ("Sherlock Holmes 01 The Case of …", "Ep 1"), for a show the curated list marks as one season:
     * the first standalone number of up to three digits, read as season 1. Years (four digits) don't count.
     */
    fun absolute(name: String): EpisodeNumber? {
        val base = stripExtension(name)
        val m = number.find(base) ?: return null
        val n = m.groupValues[1].toInt()
        if (n == 0) return null
        return found(base, m.range, 1, n)
    }

    private fun found(base: String, at: IntRange, season: Int, episode: Int): EpisodeNumber {
        val rest = base.substring(at.last + 1)
        val refused = when {
            double.containsMatchIn(rest) -> "it holds two episodes"
            part.containsMatchIn(rest) -> "it's one part of an episode"
            else -> null
        }
        return EpisodeNumber(season, episode, title(rest), base.substring(0, at.first), refused)
    }

    /** The name without its folder, its extension, or the Archive's `.ia` that marks a derivative copy. */
    private fun stripExtension(name: String) = name.substringAfterLast('/')
        .replace(Regex("""\.(mp4|m4v|mpeg|mpg|avi|ogv|mkv)$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\.ia$""", RegexOption.IGNORE_CASE), "")

    /** What's left after the number, as an episode's name: separators trimmed, all capitals made title case. */
    private fun title(rest: String): String? {
        // Dots between words are spaces ("The.Speckled.Band").
        val t = rest.replace('_', ' ').replace(Regex("""(?<=\p{L})\.(?=\p{L})"""), " ").replace(quality, " ").replace(Regex("""^[\s\-.:)\]]+"""), "").replace(Regex("""\s+"""), " ").trim().trimEnd('.', '-', ' ')
        if (t.isEmpty() || t.none { it.isLetter() }) return null
        return when {
            t == t.uppercase() -> t.lowercase().split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
            t.none { it == ' ' } && joined.containsMatchIn(t) -> spaced(t)
            else -> t
        }
    }

    /** Words run together by their capitals ("DeathOnSunMountain"): a lower-case letter, then a capital that starts a word. */
    private val joined = Regex("""\p{Ll}\p{Lu}\p{Ll}|\p{Ll}\p{Lu}\p{Lu}""")
    private val smallWords = setOf("a", "an", "and", "as", "at", "but", "by", "for", "from", "in", "of", "on", "or", "the", "to", "with")

    /** "DeathOnSunMountain" as the words it's made of, "Death on Sun Mountain": small words in lower case but the first. */
    private fun spaced(joinedWords: String): String {
        val split = joinedWords.replace(Regex("""(?<=\p{Ll})(?=\p{Lu})|(?<=\p{Lu})(?=\p{Lu}\p{Ll})"""), " ").split(' ')
        // A name that starts with Mc or Mac ("McCloud", "MacGyver") is one word.
        val words = mutableListOf<String>()
        for (w in split) if (words.isNotEmpty() && words.last().let { it == "Mc" || it == "Mac" }) words[words.lastIndex] += w else words += w
        return words.mapIndexed { i, w -> if (i > 0 && w.lowercase() in smallWords) w.lowercase() else w }.joinToString(" ")
    }

    /** A name as compared: lower case, letters and digits only, without a leading "the". */
    fun key(s: String): String = s.lowercase().replace(Regex("""^\W*the\b"""), "").replace(Regex("""[^\p{L}\p{N}]"""), "")

    /**
     * Whether the text before an episode's number is its show: nothing, or one of [names] (years, brackets, separators
     * and a trailing "Ep" aside), or one of them followed by a separator and the episode's title ("Bonanza - The
     * Abduction Ep 2x08"). A file of another show inside an item isn't filed under this one.
     */
    fun isShow(before: String, names: Collection<String>): Boolean {
        var b = before.replace('_', ' ').replace(Regex("""\([^)]*\)?"""), " ").replace(Regex("""(?<!\d)(19|20)\d\d(?!\d)"""), " ")
        b = b.replace(Regex("""(?i)\b(ep|episode|no)\.?\s*$"""), " ").trim().trim('-', '–', ':', '.', ' ', '#')
        if (b.isEmpty()) return true
        val k = key(b)
        return names.any { n ->
            val nk = key(n)
            if (nk.isEmpty()) return@any false
            if (k == nk) return@any true
            // The show's name, then a separator, then the episode's title.
            val name = n.lowercase().replace(Regex("""^the\s+"""), "").trim()
            Regex("""^(the\s+)?""" + Regex.escape(name) + """\s*[-–:]""").containsMatchIn(b.lowercase())
        }
    }
}
