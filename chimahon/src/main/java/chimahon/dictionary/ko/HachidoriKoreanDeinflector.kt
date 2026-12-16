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

    override fun preProcess(text: String): List<String> = KoreanTextProcessors.allVariants(text)

    override fun deinflect(
        text: String,
        languageCode: String,
    ): List<DeinflectionResult> {
        return deinflector.deinflect(text).map { result ->
            DeinflectionResult(KoreanTextProcessors.assemble(result.text), result.conditionsOut)
        }
    }

    override fun wrapResults(
        originalQuery: String,
        candidates: List<String>,
        terms: List<TermResult>,
    ): List<LookupResult> = KoreanDeinflector.wrapResults(originalQuery, candidates, terms)
}
