package chimahon.dictionary.de

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GermanDeinflectorTest {

    @Serializable
    private data class Fixtures(
        val deinflectCases: List<DeinflectCase>,
        val compoundLexicon: List<String>,
        val compoundCases: List<CompoundCase>,
    )

    @Serializable
    private data class DeinflectCase(
        val cat: String,
        val input: String,
        val expected: String,
    )

    @Serializable
    private data class CompoundCase(
        val input: String,
        val expectedHead: String,
        val expectedModifier: String,
    )

    private val json = Json { ignoreUnknownKeys = true }

    private fun loadFixtures(): Fixtures {
        val stream = requireNotNull(
            GermanDeinflectorTest::class.java.classLoader?.getResourceAsStream("german_parser_fixtures.json"),
        ) { "Missing german_parser_fixtures.json in test resources" }
        return stream.bufferedReader(Charsets.UTF_8).use { json.decodeFromString(it.readText()) }
    }

    @Test
    fun `HachidoriGermanDeinflector passes all canonical fixtures with lean candidate count`() {
        val fixtures = loadFixtures()
        val failures = mutableListOf<String>()
        var totalCandidates = 0

        for (c in fixtures.deinflectCases) {
            val candidates = LinkedHashSet<String>()
            for (variant in HachidoriGermanDeinflector.preProcess(c.input)) {
                for (res in HachidoriGermanDeinflector.deinflect(variant, "de")) {
                    candidates.add(res.text)
                }
            }
            totalCandidates += candidates.size
            if (c.expected !in candidates) {
                failures.add("[${c.cat}] \"${c.input}\" -> expected \"${c.expected}\", got ${candidates.take(6)}")
            }
        }

        assertTrue(
            failures.isEmpty(),
            "German deinflection failures (${failures.size}/${fixtures.deinflectCases.size}):\n${failures.joinToString("\n")}",
        )
        val avg = totalCandidates.toDouble() / fixtures.deinflectCases.size
        assertTrue(avg < 15.0, "Average candidate count too high: $avg")
    }

    @Test
    fun `GermanCompoundSplitter passes all canonical compound cases`() {
        val fixtures = loadFixtures()
        val lexicon = fixtures.compoundLexicon.toSet()
        val hasEntry: (String) -> Boolean = { it in lexicon }

        for (c in fixtures.compoundCases) {
            val split = GermanCompoundSplitter.split(c.input, hasEntry)
            assertNotNull(split, "Expected compound split for \"${c.input}\", got null")
            assertEquals(c.expectedHead, split!!.head, "Wrong head for \"${c.input}\"")
            assertEquals(c.expectedModifier, split.modifier, "Wrong modifier for \"${c.input}\"")
        }

        assertNull(GermanCompoundSplitter.split("Haus", hasEntry))
        assertNull(GermanCompoundSplitter.split("Tage", hasEntry))
    }
}
