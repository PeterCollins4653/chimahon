package chimahon.dictionary.de

import chimahon.dictionary.DeinflectionResult
import chimahon.dictionary.Deinflector
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Full-parity German deinflector powered by the patched Hachidori German pack
 * (`hachidori-de-transforms.json` + `hachidori-de-language.json` from classpath resources).
 *
 * Supports all 5 Hachidori rule types (`suffix`, `prefix`, `wholeWord`, `circumfix`, `pattern`),
 * character-class constraints, `stemChange`, `then` start-character mapping, `anchorSuffix` /
 * `anchorPrefix`, and condition chaining with `subConditions`.
 */
object HachidoriGermanDeinflector : Deinflector {

    private const val TRANSFORMS_RESOURCE = "hachidori-de-transforms.json"
    private const val LANGUAGE_RESOURCE = "hachidori-de-language.json"
    private const val MAX_STATES = 256

    private val json = Json {
        ignoreUnknownKeys = true
    }

    @Serializable
    private data class LanguageFile(
        val classes: Map<String, String> = emptyMap(),
    )

    @Serializable
    private data class TransformsFile(
        val conditions: Map<String, ConditionDef> = emptyMap(),
        val transforms: List<TransformGroup> = emptyList(),
    )

    @Serializable
    private data class ConditionDef(
        val subConditions: List<String> = emptyList(),
    )

    @Serializable
    private data class TransformGroup(
        val id: String = "",
        val rules: List<RawRule> = emptyList(),
    )

    @Serializable
    private data class StemChangeSpec(
        val from: List<String> = emptyList(),
        val to: String = "",
        val occurrence: String = "last",
        val between: String? = null,
        val betweenMinLength: Int = 0,
    )

    @Serializable
    private data class ThenStep(
        val map: Map<String, String> = emptyMap(),
        val at: String = "start",
    )

    @Serializable
    private data class RawRule(
        val type: String = "suffix",
        val inflected: String = "",
        val deinflected: String = "",
        val inflectedPrefix: String = "",
        val deinflectedPrefix: String = "",
        val inflectedSuffix: String = "",
        val deinflectedSuffix: String = "",
        val prefixes: List<List<String>> = emptyList(),
        val suffixes: List<List<String>> = emptyList(),
        val pattern: String = "",
        val replacement: String = "",
        val anchorSuffix: String? = null,
        val anchorPrefix: String? = null,
        val conditionsIn: List<String> = emptyList(),
        val conditionsOut: List<String> = emptyList(),
        val stemCharacters: String? = null,
        val stemMinLength: Int = 0,
        val stemStartsWith: String? = null,
        val stemNotStartsWith: String? = null,
        val stemEndsWith: String? = null,
        val stemNotEndsWith: String? = null,
        val stemNotStartsWithText: String? = null,
        val stemChange: StemChangeSpec? = null,
        val then: List<ThenStep> = emptyList(),
    )

    private class StemConstraints(
        val minLength: Int,
        val charactersRegex: Regex?,
        val startsWithRegex: Regex?,
        val notStartsWithRegex: Regex?,
        val endsWithRegex: Regex?,
        val notEndsWithRegex: Regex?,
        val notStartsWithText: String?,
        val stemChange: CompiledStemChange?,
        val thenStartMap: Map<Char, Char>?,
    ) {
        fun matches(stem: String): Boolean {
            if (stem.length < minLength) return false
            if (notStartsWithText != null && stem.startsWith(notStartsWithText)) return false
            if (startsWithRegex != null && (stem.isEmpty() || !startsWithRegex.matches(stem.substring(0, 1)))) return false
            if (notStartsWithRegex != null && stem.isNotEmpty() && notStartsWithRegex.matches(stem.substring(0, 1))) return false
            if (endsWithRegex != null && (stem.isEmpty() || !endsWithRegex.matches(stem.substring(stem.length - 1)))) return false
            if (notEndsWithRegex != null && stem.isNotEmpty() && notEndsWithRegex.matches(stem.substring(stem.length - 1))) return false
            if (charactersRegex != null && !charactersRegex.matches(stem)) return false
            return true
        }

        fun transformStem(stem: String): String? {
            if (stemChange == null) return stem
            return stemChange.apply(stem)
        }

        fun applyThen(text: String): String {
            val map = thenStartMap ?: return text
            if (text.isEmpty()) return text
            val mapped = map[text[0]] ?: return text
            return mapped + text.substring(1)
        }
    }

    private class CompiledStemChange(
        val from: List<String>,
        val to: String,
        val betweenRegex: Regex?,
        val betweenMinLength: Int,
    ) {
        fun apply(stem: String): String? {
            for (needle in from) {
                val idx = stem.lastIndexOf(needle)
                if (idx < 0) continue
                val tail = stem.substring(idx + needle.length)
                if (tail.length < betweenMinLength) continue
                if (betweenRegex != null && tail.isNotEmpty() && !betweenRegex.matches(tail)) continue
                return stem.substring(0, idx) + to + tail
            }
            return null
        }
    }

    private sealed interface CompiledRule {
        val conditionsIn: Set<String>
        val conditionsOut: Set<String>
        fun apply(text: String, out: MutableList<String>)
    }

    private class WholeWordRule(
        val inflected: String,
        val deinflected: String,
        override val conditionsIn: Set<String>,
        override val conditionsOut: Set<String>,
    ) : CompiledRule {
        override fun apply(text: String, out: MutableList<String>) {
            if (text == inflected) out.add(deinflected)
        }
    }

    private class SuffixRule(
        val inflected: String,
        val deinflected: String,
        val constraints: StemConstraints,
        override val conditionsIn: Set<String>,
        override val conditionsOut: Set<String>,
    ) : CompiledRule {
        override fun apply(text: String, out: MutableList<String>) {
            if (inflected.isNotEmpty() && !text.endsWith(inflected)) return
            val stem = if (inflected.isNotEmpty()) text.substring(0, text.length - inflected.length) else text
            if (!constraints.matches(stem)) return
            val changed = constraints.transformStem(stem) ?: return
            val result = constraints.applyThen(changed + deinflected)
            if (result != text && result.isNotEmpty()) out.add(result)
        }
    }

    private class PrefixRule(
        val inflected: String,
        val deinflected: String,
        val constraints: StemConstraints,
        override val conditionsIn: Set<String>,
        override val conditionsOut: Set<String>,
    ) : CompiledRule {
        override fun apply(text: String, out: MutableList<String>) {
            if (!text.startsWith(inflected)) return
            val stem = text.substring(inflected.length)
            if (!constraints.matches(stem)) return
            val changed = constraints.transformStem(stem) ?: return
            val result = constraints.applyThen(deinflected + changed)
            if (result != text && result.isNotEmpty()) out.add(result)
        }
    }

    private class CircumfixRule(
        val prefixes: List<Pair<String, String>>,
        val suffixes: List<Pair<String, String>>,
        val constraints: StemConstraints,
        override val conditionsIn: Set<String>,
        override val conditionsOut: Set<String>,
    ) : CompiledRule {
        override fun apply(text: String, out: MutableList<String>) {
            for ((infPre, dePre) in prefixes) {
                if (infPre.isNotEmpty() && !text.startsWith(infPre)) continue
                for ((infSuf, deSuf) in suffixes) {
                    if (infSuf.isNotEmpty() && !text.endsWith(infSuf)) continue
                    if (infPre.length + infSuf.length > text.length) continue
                    val stem = text.substring(infPre.length, text.length - infSuf.length)
                    if (!constraints.matches(stem)) continue
                    val changed = constraints.transformStem(stem) ?: continue
                    val result = constraints.applyThen(dePre + changed + deSuf)
                    if (result != text && result.isNotEmpty()) out.add(result)
                }
            }
        }
    }

    private class PatternRule(
        val regex: Regex,
        val replacement: String,
        val anchorSuffix: String?,
        val anchorPrefix: String?,
        override val conditionsIn: Set<String>,
        override val conditionsOut: Set<String>,
    ) : CompiledRule {
        override fun apply(text: String, out: MutableList<String>) {
            if (anchorSuffix != null && !text.endsWith(anchorSuffix)) return
            if (anchorPrefix != null && !text.startsWith(anchorPrefix)) return
            val match = regex.matchEntire(text) ?: return
            var replaced = replacement
            for (g in match.groupValues.size - 1 downTo 1) {
                replaced = replaced.replace("$$g", match.groupValues[g])
            }
            if (replaced != text && replaced.isNotEmpty()) out.add(replaced)
        }
    }

    private class LoadedEngine(
        val rules: List<CompiledRule>,
        val wholeWordIndex: Map<String, List<WholeWordRule>>,
        val patternRules: List<PatternRule>,
        val otherRules: List<CompiledRule>,
        val conditionExpansion: Map<String, Set<String>>,
    )

    private val engine: LoadedEngine by lazy { loadEngine() }

    private fun expandClasses(expr: String, classes: Map<String, String>): String {
        var current = expr
        repeat(4) {
            var changed = false
            for ((name, value) in classes) {
                val token = "{$name}"
                if (current.contains(token)) {
                    // Strip outer [...] when embedding inside another [...]
                    val inner = if (value.startsWith("[") && value.endsWith("]")) {
                        value.substring(1, value.length - 1)
                    } else {
                        value
                    }
                    val replacement = if (current == token) value else inner
                    current = current.replace(token, replacement)
                    changed = true
                }
            }
            if (!changed) return@repeat
        }
        return current
    }

    private fun loadEngine(): LoadedEngine {
        val loader = HachidoriGermanDeinflector::class.java.classLoader
        val langText = loader?.getResourceAsStream(LANGUAGE_RESOURCE)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        val transText = loader?.getResourceAsStream(TRANSFORMS_RESOURCE)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: return LoadedEngine(emptyList(), emptyMap(), emptyList(), emptyList(), emptyMap())

        val rawClasses = langText?.let { json.decodeFromString<LanguageFile>(it).classes }.orEmpty()
        val resolvedClasses = rawClasses.mapValues { (_, v) -> expandClasses(v, rawClasses) }
        val parsed = json.decodeFromString<TransformsFile>(transText)

        val condExpansion = buildMap<String, Set<String>> {
            for ((cond, def) in parsed.conditions) {
                put(cond, setOf(cond) + def.subConditions)
            }
        }

        val regexCache = HashMap<String, Regex>()
        fun compileCharClass(spec: String?, fullString: Boolean = false): Regex? {
            if (spec.isNullOrEmpty()) return null
            val expanded = expandClasses(spec, resolvedClasses)
            // Use `*` for fullString so empty stems are permitted when stemMinLength == 0
            // (e.g. bare irregular/umlaut comparatives & superlatives like älter→alt, besser→gut).
            val pattern = if (fullString) "^$expanded*$" else "^$expanded$"
            return regexCache.getOrPut(pattern) { Regex(pattern) }
        }

        val allRules = mutableListOf<CompiledRule>()
        val wholeWords = mutableMapOf<String, MutableList<WholeWordRule>>()
        val patterns = mutableListOf<PatternRule>()
        val others = mutableListOf<CompiledRule>()

        for (group in parsed.transforms) {
            for (r in group.rules) {
                val cIn = r.conditionsIn.toSet()
                val cOut = r.conditionsOut.toSet()
                val thenStartMap = r.then.firstOrNull { it.at == "start" }?.map?.entries
                    ?.mapNotNull { (k, v) -> if (k.length == 1 && v.length == 1) k[0] to v[0] else null }
                    ?.toMap()
                val stemChange = r.stemChange?.let { sc ->
                    CompiledStemChange(
                        from = sc.from,
                        to = sc.to,
                        betweenRegex = compileCharClass(sc.between, fullString = true),
                        betweenMinLength = sc.betweenMinLength,
                    )
                }
                val constraints = StemConstraints(
                    minLength = r.stemMinLength,
                    charactersRegex = compileCharClass(r.stemCharacters, fullString = true),
                    startsWithRegex = compileCharClass(r.stemStartsWith, fullString = false),
                    notStartsWithRegex = compileCharClass(r.stemNotStartsWith, fullString = false),
                    endsWithRegex = compileCharClass(r.stemEndsWith, fullString = false),
                    notEndsWithRegex = compileCharClass(r.stemNotEndsWith, fullString = false),
                    notStartsWithText = r.stemNotStartsWithText,
                    stemChange = stemChange,
                    thenStartMap = thenStartMap,
                )

                when (r.type) {
                    "wholeWord" -> {
                        val rule = WholeWordRule(r.inflected, r.deinflected, cIn, cOut)
                        allRules.add(rule)
                        wholeWords.getOrPut(r.inflected) { mutableListOf() }.add(rule)
                    }
                    "suffix" -> {
                        val rule = SuffixRule(r.inflected, r.deinflected, constraints, cIn, cOut)
                        allRules.add(rule)
                        others.add(rule)
                    }
                    "prefix" -> {
                        val rule = PrefixRule(r.inflected, r.deinflected, constraints, cIn, cOut)
                        allRules.add(rule)
                        others.add(rule)
                    }
                    "circumfix" -> {
                        val prePairs = if (r.prefixes.isNotEmpty()) {
                            r.prefixes.mapNotNull { if (it.size >= 2) it[0] to it[1] else null }
                        } else {
                            listOf(r.inflectedPrefix to r.deinflectedPrefix)
                        }
                        val sufPairs = if (r.suffixes.isNotEmpty()) {
                            r.suffixes.mapNotNull { if (it.size >= 2) it[0] to it[1] else null }
                        } else {
                            listOf(r.inflectedSuffix to r.deinflectedSuffix)
                        }
                        val rule = CircumfixRule(prePairs, sufPairs, constraints, cIn, cOut)
                        allRules.add(rule)
                        others.add(rule)
                    }
                    "pattern" -> {
                        if (r.pattern.isNotEmpty()) {
                            val rule = PatternRule(
                                regex = Regex(r.pattern),
                                replacement = r.replacement,
                                anchorSuffix = r.anchorSuffix,
                                anchorPrefix = r.anchorPrefix,
                                conditionsIn = cIn,
                                conditionsOut = cOut,
                            )
                            allRules.add(rule)
                            patterns.add(rule)
                        }
                    }
                }
            }
        }

        return LoadedEngine(allRules, wholeWords, patterns, others, condExpansion)
    }

    private fun conditionMatches(current: Set<String>, required: Set<String>, expansion: Map<String, Set<String>>): Boolean {
        if (current.isEmpty()) return true
        if (required.isEmpty()) return false
        for (c in current) {
            val expanded = expansion[c] ?: setOf(c)
            if (expanded.any { it in required }) return true
        }
        return false
    }

    override fun preProcess(text: String): List<String> = GermanTextPreprocessors.allVariants(text)

    private data class SearchState(
        val text: String,
        val conditions: Set<String>,
    )

    override fun deinflect(
        text: String,
        languageCode: String,
    ): List<DeinflectionResult> {
        val eng = engine
        val results = mutableListOf<DeinflectionResult>()
        val seenStates = HashSet<SearchState>()
        val queue = ArrayDeque<SearchState>()

        val initial = SearchState(text, emptySet())
        results.add(DeinflectionResult(text, 0))
        seenStates.add(initial)
        queue.add(initial)

        val scratchOut = mutableListOf<String>()
        while (queue.isNotEmpty() && results.size < MAX_STATES) {
            val current = queue.removeFirst()

            // 1. Whole-word rules (O(1) lookup)
            eng.wholeWordIndex[current.text]?.forEach { rule ->
                if (conditionMatches(current.conditions, rule.conditionsIn, eng.conditionExpansion)) {
                    val state = SearchState(rule.deinflected, rule.conditionsOut)
                    if (seenStates.add(state)) {
                        results.add(DeinflectionResult(rule.deinflected, 0))
                        queue.add(state)
                    }
                }
            }

            // 2. Pattern rules (fast anchor check; only relevant for phrases with spaces)
            if (current.text.contains(' ')) {
                for (rule in eng.patternRules) {
                    if (!conditionMatches(current.conditions, rule.conditionsIn, eng.conditionExpansion)) continue
                    scratchOut.clear()
                    rule.apply(current.text, scratchOut)
                    for (candidate in scratchOut) {
                        val state = SearchState(candidate, rule.conditionsOut)
                        if (seenStates.add(state)) {
                            results.add(DeinflectionResult(candidate, 0))
                            queue.add(state)
                        }
                    }
                }
            }

            // 3. Suffix / Prefix / Circumfix rules
            for (rule in eng.otherRules) {
                if (!conditionMatches(current.conditions, rule.conditionsIn, eng.conditionExpansion)) continue
                scratchOut.clear()
                rule.apply(current.text, scratchOut)
                for (candidate in scratchOut) {
                    val state = SearchState(candidate, rule.conditionsOut)
                    if (seenStates.add(state)) {
                        results.add(DeinflectionResult(candidate, 0))
                        queue.add(state)
                    }
                }
            }
        }

        return results
    }
}
