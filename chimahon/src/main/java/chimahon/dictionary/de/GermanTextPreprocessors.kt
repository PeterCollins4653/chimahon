package chimahon.dictionary.de

import java.text.Normalizer
import java.util.Locale

object GermanTextPreprocessors {

    fun normalizeBase(text: String): String {
        return Normalizer.normalize(text, Normalizer.Form.NFKC)
            .replace("\u00AD", "")
            .replace('’', '\'')
            .replace('ʼ', '\'')
    }

    fun eszettVariants(text: String): List<String> = listOf(
        text,
        text.replace("ß", "ss").replace("ẞ", "SS"),
        text.replace("ss", "ß").replace("SS", "ẞ"),
    )

    fun caseVariants(text: String): List<String> {
        if (text.isEmpty()) return listOf(text)
        val lower = text.lowercase(Locale.ROOT)
        val upperFirst = text.substring(0, 1).uppercase(Locale.ROOT) + text.substring(1)
        val titleFromLower = lower.substring(0, 1).uppercase(Locale.ROOT) + lower.substring(1)
        return listOf(text, lower, upperFirst, titleFromLower).distinct()
    }

    fun allVariants(text: String): List<String> {
        val base = normalizeBase(text)
        return caseVariants(base).flatMap { eszettVariants(it) }.distinct()
    }
}
