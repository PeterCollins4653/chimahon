package chimahon.dictionary.de

import java.text.Normalizer
import java.util.Locale

/**
 * Dictionary-backed German compound noun (Komposita) splitter.
 * Pure Kotlin/JVM mirror of Hachidori KO's `german-compound.js`.
 */
object GermanCompoundSplitter {

    data class CompoundSplit(
        val head: String,
        val modifier: String,
    )

    private val GERMAN_WORD_REGEX = Regex("^[A-Za-zÄÖÜäöüßẞ-]+")
    private val FUGEN = listOf("", "s", "es", "n", "en", "er", "e")
    private val UMLAUT_PAIRS = listOf(
        "äu" to "au",
        "ä" to "a",
        "ö" to "o",
        "ü" to "u",
        "Äu" to "Au",
        "Ä" to "A",
        "Ö" to "O",
        "Ü" to "U",
    )
    private val HEAD_SUFFIX_RULES = listOf(
        "ern" to "",
        "er" to "",
        "en" to "",
        "en" to "e",
        "es" to "",
        "e" to "",
        "n" to "",
        "s" to "",
    )

    private fun toTitleCase(s: String): String {
        if (s.isEmpty()) return s
        val lower = s.lowercase(Locale.ROOT)
        return lower.substring(0, 1).uppercase(Locale.ROOT) + lower.substring(1)
    }

    private fun reverseLastUmlaut(word: String): List<String> = buildList {
        for ((from, to) in UMLAUT_PAIRS) {
            val idx = word.lastIndexOf(from)
            if (idx >= 0) {
                add(word.substring(0, idx) + to + word.substring(idx + from.length))
            }
        }
    }

    private fun headCandidates(rawHead: String): List<String> {
        val cands = LinkedHashSet<String>()
        cands.add(toTitleCase(rawHead))
        val lower = rawHead.lowercase(Locale.ROOT)
        for ((suf, rep) in HEAD_SUFFIX_RULES) {
            if (lower.endsWith(suf) && lower.length - suf.length >= 3) {
                val base = toTitleCase(lower.substring(0, lower.length - suf.length) + rep)
                cands.add(base)
                if (suf == "er" || suf == "ern" || suf == "e") {
                    cands.addAll(reverseLastUmlaut(base))
                }
            }
        }
        return cands.toList()
    }

    private fun modifierCandidates(rawMod: String): List<String> {
        val lower = rawMod.lowercase(Locale.ROOT)
        val cands = LinkedHashSet<String>()
        for (fuge in FUGEN) {
            if (fuge.isNotEmpty() && !lower.endsWith(fuge)) continue
            val stem = if (fuge.isNotEmpty()) lower.substring(0, lower.length - fuge.length) else lower
            if (stem.length < 3) continue
            val title = toTitleCase(stem)
            cands.add(title)
            cands.add(stem)
            cands.add(toTitleCase(stem + "e"))
            cands.add(stem + "en")
            if (fuge == "er" || fuge == "e" || fuge.isEmpty()) {
                cands.addAll(reverseLastUmlaut(title))
            }
        }
        return cands.toList()
    }

    fun leadingGermanWord(text: String): String {
        val trimmed = text.trimStart()
        return GERMAN_WORD_REGEX.find(trimmed)?.value.orEmpty()
    }

    /**
     * Splits a German compound word into [CompoundSplit] (`head` + `modifier`),
     * validating both components against [hasEntry].
     *
     * Returns `null` if the word is shorter than 7 chars or no valid split exists.
     */
    fun split(word: String, hasEntry: (String) -> Boolean): CompoundSplit? {
        val clean = Normalizer.normalize(word, Normalizer.Form.NFKC)
            .replace("\u00AD", "")
            .trim()
        if (clean.length < 7) return null

        // 1. Hyphenated compounds (E-Mail-Adresse, U-Bahn-Station, Deutsch-Kurs)
        val lastHyphen = clean.lastIndexOf('-')
        if (lastHyphen > 0 && lastHyphen < clean.length - 2) {
            val rawMod = clean.substring(0, lastHyphen)
            val rawHead = clean.substring(lastHyphen + 1)
            val matchedHead = headCandidates(rawHead).firstOrNull(hasEntry)
            if (matchedHead != null) {
                val modTries = LinkedHashSet<String>().apply {
                    add(rawMod)
                    add(toTitleCase(rawMod))
                    add(rawMod.lowercase(Locale.ROOT))
                    addAll(modifierCandidates(rawMod))
                }
                val matchedMod = modTries.firstOrNull { it.length >= 2 && hasEntry(it) }
                if (matchedMod != null) {
                    return CompoundSplit(head = matchedHead, modifier = matchedMod)
                }
            }
        }

        // 2. Solid compounds: prefer longest valid head (smallest split index)
        for (i in 3..(clean.length - 3)) {
            val rawMod = clean.substring(0, i)
            val rawHead = clean.substring(i)
            if ('-' in rawHead) continue

            val matchedHead = headCandidates(rawHead).firstOrNull(hasEntry) ?: continue
            val matchedMod = modifierCandidates(rawMod).firstOrNull(hasEntry)
            if (matchedMod != null) {
                return CompoundSplit(head = matchedHead, modifier = matchedMod)
            }
        }

        return null
    }
}
