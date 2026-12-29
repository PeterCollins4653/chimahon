package chimahon.dictionary.ko

import chimahon.LookupResult
import chimahon.TermResult
import chimahon.dictionary.DeinflectionResult
import chimahon.dictionary.Deinflector
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.text.Normalizer

/**
 * Korean deinflector powered by the Hachidori Korean ruleset
 * (`hachidori-ko-transforms.json` loaded from module classpath resources).
 *
 * Implements the Hachidori / hoshidicts Korean deinflection pipeline directly:
 * 1. Unicode NFC normalization + full compound-Jamo disassembly (`hangul.disassemble`).
 * 2. Reversed-suffix trie + exact whole-word lookup with condition bitmask chaining
 *    and stem constraints (`stemMinLength`, `stemEndsWith`, `stemNotEndsWith`).
 * 3. Filtering of intermediate-only states (`isDictionaryForm = false`) before
 *    reassembling Jamo back into Hangul syllables (`hangul.assemble`).
 */
object HachidoriKoreanDeinflector : Deinflector {

    private const val RESOURCE_PATH = "hachidori-ko-transforms.json"
    private const val MAX_RESULTS = 200
    private const val MAX_DEPTH = 10

    private class CompiledRule(
        val inflected: String,
        val deinflected: String,
        val conditionsInMask: Int,
        val conditionsOutMask: Int,
        val stemMinLength: Int,
        val stemEndsWith: CharClassMatcher?,
        val stemNotEndsWith: CharClassMatcher?,
    ) {
        fun matchesStem(stem: String): Boolean {
            if (stemMinLength > 0 && stem.length < stemMinLength) return false
            if (stemEndsWith != null && (stem.isEmpty() || !stemEndsWith.matches(stem.last()))) return false
            if (stemNotEndsWith != null && stem.isNotEmpty() && stemNotEndsWith.matches(stem.last())) return false
            return true
        }
    }

    private class SuffixTrieNode {
        val children = HashMap<Char, SuffixTrieNode>()
        val rules = ArrayList<CompiledRule>()
    }

    private class Engine(
        val suffixRoot: SuffixTrieNode,
        val wholeWordRules: Map<String, List<CompiledRule>>,
        val dictionaryFormMask: Int,
    ) {
        data class State(val text: String, val conditions: Int, val depth: Int)
        private data class SeenKey(val text: String, val conditions: Int)

        fun deinflect(text: String): List<State> {
            if (text.isEmpty()) return emptyList()

            val queue = ArrayList<State>(32)
            val seen = HashSet<SeenKey>(64)
            queue.add(State(text, 0, 0))
            seen.add(SeenKey(text, 0))

            var index = 0
            while (index < queue.size && queue.size < MAX_RESULTS) {
                val current = queue[index++]
                if (current.depth >= MAX_DEPTH) continue

                // 1. Exact whole-word rules
                wholeWordRules[current.text]?.let { rules ->
                    for (rule in rules) {
                        if (!conditionsMatch(current.conditions, rule.conditionsInMask)) continue
                        if (enqueue(queue, seen, rule.deinflected, rule.conditionsOutMask, current.depth + 1)) break
                    }
                }
                if (queue.size >= MAX_RESULTS) break

                // 2. Reversed suffix trie walk
                var node: SuffixTrieNode? = suffixRoot
                var pos = current.text.length
                while (node != null && queue.size < MAX_RESULTS) {
                    for (rule in node.rules) {
                        if (!conditionsMatch(current.conditions, rule.conditionsInMask)) continue
                        val stem = current.text.substring(0, pos)
                        if (!rule.matchesStem(stem)) continue
                        val nextText = stem + rule.deinflected
                        if (nextText.isEmpty()) continue
                        if (enqueue(queue, seen, nextText, rule.conditionsOutMask, current.depth + 1)) break
                    }
                    if (pos == 0) break
                    node = node.children[current.text[--pos]]
                }
            }

            return queue.filter { state ->
                state.depth == 0 ||
                    state.conditions == 0 ||
                    (state.conditions and dictionaryFormMask) != 0
            }
        }

        private fun conditionsMatch(current: Int, ruleIn: Int): Boolean {
            return current == 0 || (current and ruleIn) != 0
        }

        private fun enqueue(
            queue: ArrayList<State>,
            seen: HashSet<SeenKey>,
            text: String,
            conditions: Int,
            depth: Int,
        ): Boolean {
            if (seen.add(SeenKey(text, conditions))) {
                queue.add(State(text, conditions, depth))
                return queue.size >= MAX_RESULTS
            }
            return false
        }
    }

    /**
     * Lightweight character-class matcher for `transforms.json` stem constraints
     * (`{vowel}`, `{consonant}`, and bracket classes such as `[ㅏㅓㅕㅡ]` or `[\u3131-\u3138\u313A-\u314E]`).
     */
    private class CharClassMatcher(
        private val ranges: IntArray,
        private val singles: Set<Char>,
    ) {
        fun matches(ch: Char): Boolean {
            if (ch in singles) return true
            val code = ch.code
            var i = 0
            while (i < ranges.size) {
                if (code in ranges[i]..ranges[i + 1]) return true
                i += 2
            }
            return false
        }

        companion object {
            private val VOWEL_RANGE = intArrayOf(0x314F, 0x3163)
            private val CONSONANT_RANGE = intArrayOf(0x3131, 0x314E)

            fun compile(pattern: String): CharClassMatcher {
                when (pattern) {
                    "{vowel}" -> return CharClassMatcher(VOWEL_RANGE, emptySet())
                    "{consonant}" -> return CharClassMatcher(CONSONANT_RANGE, emptySet())
                }
                val body = if (pattern.startsWith("[") && pattern.endsWith("]")) {
                    pattern.substring(1, pattern.length - 1)
                } else {
                    pattern
                }
                val ranges = ArrayList<Int>()
                val singles = HashSet<Char>()
                var i = 0
                while (i < body.length) {
                    val (first, nextIdx) = readClassChar(body, i)
                    if (nextIdx + 1 < body.length && body[nextIdx] == '-') {
                        val (last, afterRange) = readClassChar(body, nextIdx + 1)
                        ranges.add(first.code)
                        ranges.add(last.code)
                        i = afterRange
                    } else {
                        singles.add(first)
                        i = nextIdx
                    }
                }
                return CharClassMatcher(ranges.toIntArray(), singles)
            }

            private fun readClassChar(s: String, index: Int): Pair<Char, Int> {
                if (s[index] == '\\' && index + 5 < s.length && s[index + 1] == 'u') {
                    val hex = s.substring(index + 2, index + 6)
                    return hex.toInt(16).toChar() to (index + 6)
                }
                return s[index] to (index + 1)
            }
        }
    }

    private val engine: Engine by lazy { loadEngine() }

    private fun loadEngine(): Engine {
        val stream = HachidoriKoreanDeinflector::class.java.classLoader
            ?.getResourceAsStream(RESOURCE_PATH)
            ?: return Engine(SuffixTrieNode(), emptyMap(), 0)

        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = Json.parseToJsonElement(text).jsonObject

        val conditionsObj = root["conditions"]?.jsonObject.orEmpty()
        val conditionBits = HashMap<String, Int>(conditionsObj.size)
        var dictFormMask = 0
        var bit = 0
        for ((key, value) in conditionsObj) {
            val mask = 1 shl bit++
            conditionBits[key] = mask
            if (value.jsonObject["isDictionaryForm"]?.jsonPrimitive?.booleanOrNull == true) {
                dictFormMask = dictFormMask or mask
            }
        }

        fun toMask(names: List<String>): Int {
            var mask = 0
            for (name in names) {
                val b = conditionBits[name]
                if (b != null) mask = mask or b
            }
            return mask
        }

        val matcherCache = HashMap<String, CharClassMatcher>()
        fun matcher(pattern: String?): CharClassMatcher? {
            if (pattern.isNullOrEmpty()) return null
            return matcherCache.getOrPut(pattern) { CharClassMatcher.compile(pattern) }
        }

        val suffixRoot = SuffixTrieNode()
        val wholeWordMap = HashMap<String, MutableList<CompiledRule>>()

        for (groupEl in root["transforms"]?.jsonArray.orEmpty()) {
            val rulesArr = groupEl.jsonObject["rules"]?.jsonArray ?: continue
            for (ruleEl in rulesArr) {
                val r = ruleEl.jsonObject
                val inflected = r["inflected"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (inflected.isEmpty()) continue
                val type = r["type"]?.jsonPrimitive?.contentOrNull ?: "suffix"
                val deinflected = r["deinflected"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val cIn = r["conditionsIn"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                val cOut = r["conditionsOut"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                val stemMinLength = r["stemMinLength"]?.jsonPrimitive?.intOrNull ?: 0
                val stemEndsWith = r["stemEndsWith"]?.jsonPrimitive?.contentOrNull
                val stemNotEndsWith = r["stemNotEndsWith"]?.jsonPrimitive?.contentOrNull

                val compiled = CompiledRule(
                    inflected = inflected,
                    deinflected = deinflected,
                    conditionsInMask = toMask(cIn),
                    conditionsOutMask = toMask(cOut),
                    stemMinLength = stemMinLength,
                    stemEndsWith = matcher(stemEndsWith),
                    stemNotEndsWith = matcher(stemNotEndsWith),
                )
                when (type) {
                    "suffix" -> {
                        var node = suffixRoot
                        for (i in inflected.lastIndex downTo 0) {
                            node = node.children.getOrPut(inflected[i]) { SuffixTrieNode() }
                        }
                        node.rules.add(compiled)
                    }
                    "wholeWord" -> {
                        wholeWordMap.getOrPut(inflected) { ArrayList() }.add(compiled)
                    }
                }
            }
        }

        return Engine(suffixRoot, wholeWordMap, dictFormMask)
    }

    override fun preProcess(text: String): List<String> {
        // Matches hoshidicts `composeHangul` (NFC) + `disassembleHangul` (`keepInput: false`).
        // Root input is always reassembled back as the first deinflection candidate.
        return listOf(disassembleFull(text))
    }

    override fun deinflect(
        text: String,
        languageCode: String,
    ): List<DeinflectionResult> {
        val seen = HashSet<String>()
        val results = ArrayList<DeinflectionResult>()
        for (state in engine.deinflect(text)) {
            val assembled = assembleFull(state.text)
            if (seen.add(assembled)) {
                results.add(DeinflectionResult(assembled, state.conditions))
            }
        }
        return results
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
    // normalizes NFC first (handling NFD conjoining Jamo) and splits/rejoins compound vowels
    // (ㅘ→ㅗㅏ, ㅝ→ㅜㅓ, ...) and compound finals (ㄶ→ㄴㅎ, ㄺ→ㄹㄱ, ...).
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
        val normalized = if (Normalizer.isNormalized(text, Normalizer.Form.NFC)) {
            text
        } else {
            Normalizer.normalize(text, Normalizer.Form.NFC)
        }
        val sb = StringBuilder(normalized.length * 3)
        for (ch in normalized) {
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
                val splitV = VOWEL_SPLIT[ch]
                val splitJ = if (splitV == null) JONG_SPLIT[ch.toString()] else null
                when {
                    splitV != null -> sb.append(splitV)
                    splitJ != null -> sb.append(splitJ)
                    else -> sb.append(ch)
                }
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
