package chimahon.dictionary.ko

import chimahon.LookupResult
import chimahon.TermResult
import chimahon.dictionary.DeinflectionResult
import chimahon.dictionary.Deinflector
import chimahon.dictionary.Rule
import chimahon.dictionary.RuleDeinflector
import chimahon.dictionary.prefixInflection
import chimahon.dictionary.suffixInflection
import chimahon.dictionary.wholeWordInflection
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Korean deinflector powered by the patched Hachidori Korean ruleset
 * (`hachidori-ko-transforms.json` loaded from module classpath resources).
 *
 * Combines Hachidori's corpus-tested modern spoken/quotative/polite-stack rules
 * with archaic/web-novel endings and unspaced auxiliary verb rules, executed
 * through Chimahon's algorithmic [RuleDeinflector] (avoiding Wiktionary formOf
 * honorific ranking regressions).
 */
object HachidoriKoreanDeinflector : Deinflector {

    private const val RESOURCE_PATH = "hachidori-ko-transforms.json"

    private val json = Json {
        ignoreUnknownKeys = true
    }

    @Serializable
    private data class TransformsFile(
        val transforms: List<TransformGroup> = emptyList(),
    )

    @Serializable
    private data class TransformGroup(
        val id: String = "",
        val name: String = "",
        val rules: List<TransformRule> = emptyList(),
    )

    @Serializable
    private data class TransformRule(
        val type: String = "suffix",
        val inflected: String = "",
        val deinflected: String = "",
        val conditionsIn: List<String> = emptyList(),
        val conditionsOut: List<String> = emptyList(),
    )

    private val deinflector: RuleDeinflector by lazy {
        val rules = loadRules()
        if (rules.isNotEmpty()) {
            RuleDeinflector(rules)
        } else {
            // Safe fallback if resource is unavailable
            RuleDeinflector(emptyList())
        }
    }

    private fun loadRules(): List<Rule> {
        val stream = HachidoriKoreanDeinflector::class.java.classLoader
            ?.getResourceAsStream(RESOURCE_PATH)
            ?: return emptyList()

        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val parsed = json.decodeFromString<TransformsFile>(text)

        return buildList(capacity = 4096) {
            for (group in parsed.transforms) {
                for (r in group.rules) {
                    if (r.inflected.isEmpty()) continue
                    val cIn = r.conditionsIn.toSet()
                    val cOut = r.conditionsOut.toSet()
                    when (r.type) {
                        "suffix" -> add(suffixInflection(r.inflected, r.deinflected, cIn, cOut))
                        "prefix" -> add(prefixInflection(r.inflected, r.deinflected, cIn, cOut))
                        "wholeWord" -> add(wholeWordInflection(r.inflected, r.deinflected, cIn, cOut))
                    }
                }
            }
        }
    }

    override fun preProcess(text: String): List<String> {
        val disassembled = disassembleFull(text)
        return if (disassembled != text) listOf(text, disassembled) else listOf(text)
    }

    override fun deinflect(
        text: String,
        languageCode: String,
    ): List<DeinflectionResult> {
        return deinflector.deinflect(text).map { result ->
            DeinflectionResult(assembleFull(result.text), result.conditionsOut)
        }
    }

    override fun wrapResults(
        originalQuery: String,
        candidates: List<String>,
        terms: List<TermResult>,
    ): List<LookupResult> {
        val assembledCandidates = candidates.map { assembleFull(it) }
        val allLookups = (assembledCandidates + candidates).distinct()
        val termsByText = terms.groupBy { it.expression }
        return allLookups.flatMap { candidate ->
            val termList = termsByText[candidate]
            if (termList != null && termList.isNotEmpty()) {
                termList.map { term ->
                    LookupResult(
                        matched = originalQuery,
                        deinflected = candidate,
                        process = emptyArray(),
                        term = term,
                        preprocessorSteps = 0,
                    )
                }
            } else {
                emptyList()
            }
        }
    }

    // Full Jamo disassembly/assembly matching Hachidori's `hangul.disassemble` / `hangul.assemble`:
    // splits and rejoins compound vowels (ㅘ→ㅗㅏ, ㅝ→ㅜㅓ, ...) and compound finals (ㄶ→ㄴㅎ, ㄺ→ㄹㄱ, ...).
    private const val S_BASE = 0xAC00
    private const val CHO = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
    private const val JUNG = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"
    private val JONG = arrayOf(
        "", "ㄱ", "ㄲ", "ㄳ", "ㄴ", "ㄵ", "ㄶ", "ㄷ", "ㄹ", "ㄺ", "ㄻ", "ㄼ", "ㄽ", "ㄾ",
        "ㄿ", "ㅀ", "ㅁ", "ㅂ", "ㅄ", "ㅅ", "ㅆ", "ㅇ", "ㅈ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ",
    )
    private val JONG_INDEX = JONG.withIndex().associate { (idx, s) -> s to idx }

    private val VOWEL_SPLIT = mapOf(
        'ㅘ' to "ㅗㅏ", 'ㅙ' to "ㅗㅐ", 'ㅚ' to "ㅗㅣ",
        'ㅝ' to "ㅜㅓ", 'ㅞ' to "ㅜㅔ", 'ㅟ' to "ㅜㅣ", 'ㅢ' to "ㅡㅣ",
    )
    private val VOWEL_JOIN = VOWEL_SPLIT.entries.associate { (k, v) -> v to k }

    private val JONG_SPLIT = mapOf(
        "ㄳ" to "ㄱㅅ", "ㄵ" to "ㄴㅈ", "ㄶ" to "ㄴㅎ",
        "ㄺ" to "ㄹㄱ", "ㄻ" to "ㄹㅁ", "ㄼ" to "ㄹㅂ", "ㄽ" to "ㄹㅅ",
        "ㄾ" to "ㄹㅌ", "ㄿ" to "ㄹㅍ", "ㅀ" to "ㄹㅎ", "ㅄ" to "ㅂㅅ",
    )
    private val JONG_JOIN = JONG_SPLIT.entries.associate { (k, v) -> v to k }

    internal fun disassembleFull(text: String): String {
        val sb = StringBuilder(text.length * 3)
        for (ch in text) {
            val code = ch.code - S_BASE
            if (code in 0 until 11172) {
                val ci = code / 588
                val ji = (code % 588) / 28
                val ti = code % 28
                sb.append(CHO[ci])
                val v = JUNG[ji]
                sb.append(VOWEL_SPLIT[v] ?: v)
                if (ti > 0) {
                    val j = JONG[ti]
                    sb.append(JONG_SPLIT[j] ?: j)
                }
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    internal fun assembleFull(text: String): String {
        val sb = StringBuilder(text.length)
        val n = text.length
        var i = 0
        while (i < n) {
            val ci = CHO.indexOf(text[i])
            if (ci >= 0 && i + 1 < n) {
                var vLen = 1
                var vChar = text[i + 1]
                if (i + 2 < n) {
                    val joinedV = VOWEL_JOIN["${text[i + 1]}${text[i + 2]}"]
                    if (joinedV != null) {
                        vChar = joinedV
                        vLen = 2
                    }
                }
                val ji = JUNG.indexOf(vChar)
                if (ji >= 0) {
                    var ti = 0
                    var step = 1 + vLen
                    val p = i + step
                    val compoundJ = if (p + 1 < n) JONG_JOIN["${text[p]}${text[p + 1]}"] else null
                    val nextAfterCompoundIsVowel = p + 2 < n && JUNG.indexOf(text[p + 2]) >= 0
                    if (compoundJ != null && !nextAfterCompoundIsVowel) {
                        ti = JONG_INDEX[compoundJ] ?: 0
                        step += 2
                    } else if (p < n) {
                        val singleTi = JONG_INDEX[text[p].toString()] ?: 0
                        val nextAfterSingleIsVowel = p + 1 < n && JUNG.indexOf(text[p + 1]) >= 0
                        if (singleTi > 0 && !nextAfterSingleIsVowel) {
                            ti = singleTi
                            step += 1
                        }
                    }
                    sb.append((S_BASE + ci * 588 + ji * 28 + ti).toChar())
                    i += step
                    continue
                }
            }
            sb.append(text[i++])
        }
        return sb.toString()
    }
}
