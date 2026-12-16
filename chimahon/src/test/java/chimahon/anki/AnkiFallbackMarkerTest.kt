package chimahon.anki

import android.content.ContextWrapper
import chimahon.GlossaryEntry
import chimahon.LookupResult
import chimahon.TermResult
import chimahon.TransformGroup
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

class AnkiFallbackMarkerTest {

    @AfterEach
    fun tearDown() {
        AnkiCardCreator.resetBridgeFactoryForTests()
        AnkiCardCreator.resetFieldMapParserForTests()
    }

    @Test
    fun `pipe fallback uses first non-blank marker`() {
        val result = lookupResult(
            GlossaryEntry(dictName = "한국어기초사전 영어 [NE]", glossary = "primary def", definitionTags = "", termTags = ""),
            GlossaryEntry(dictName = "KR-EN Dict", glossary = "secondary def", definitionTags = "", termTags = ""),
        )
        val rendered = AnkiCardCreator.renderTemplateForTests(
            template = "{single-glossary-한국어기초사전 영어-brief | single-glossary-KR-EN-brief | glossary-first-brief}",
            result = result,
        )
        assertTrue(rendered.contains("primary def"))
        assertTrue(!rendered.contains("secondary def"))
    }

    @Test
    fun `pipe fallback falls through missing dictionaries to next available candidate`() {
        val result = lookupResult(
            GlossaryEntry(dictName = "KR-EN Dict", glossary = "secondary def", definitionTags = "", termTags = ""),
        )
        val rendered = AnkiCardCreator.renderTemplateForTests(
            template = "{ single-glossary-한국어기초사전 영어-brief | single-glossary-KR-EN-brief | glossary-first-brief }",
            result = result,
        )
        assertTrue(rendered.contains("secondary def"))
    }

    @Test
    fun `pipe fallback falls through multiple missing dictionaries to glossary-first-brief`() {
        val result = lookupResult(
            GlossaryEntry(dictName = "OtherDict", glossary = "other def", definitionTags = "", termTags = ""),
        )
        val rendered = AnkiCardCreator.renderTemplateForTests(
            template = "{single-glossary-MissingA-brief | single-glossary-MissingB-brief | glossary-first-brief}",
            result = result,
        )
        assertTrue(rendered.contains("other def"))
    }

    @Test
    fun `pipe fallback returns empty string when all candidates are blank`() {
        val result = lookupResult(
            GlossaryEntry(dictName = "OtherDict", glossary = "other def", definitionTags = "", termTags = ""),
        )
        val rendered = AnkiCardCreator.renderTemplateForTests(
            template = "{single-glossary-MissingA-brief | single-glossary-MissingB-brief}",
            result = result,
        )
        assertEquals("", rendered)
    }

    @Test
    fun `literal pipe outside braces is preserved`() {
        val result = lookupResult(
            GlossaryEntry(dictName = "DictA", glossary = "def A", definitionTags = "", termTags = ""),
        )
        val rendered = AnkiCardCreator.renderTemplateForTests(
            template = "{expression}|{reading}",
            result = result,
        )
        assertEquals("복습|복습", rendered)
    }

    @Test
    fun `media markers inside pipe fallback trigger media preparation`() = runTest {
        val bridge = CapturingBridge()
        AnkiCardCreator.bridgeFactory = { bridge }
        AnkiCardCreator.fieldMapParser = {
            mapOf(
                "Front" to "{expression}",
                "Picture" to "{screenshot | cover}",
            )
        }
        val context = object : ContextWrapper(null) {
            private val files = Files.createTempDirectory("chimahon-fallback-test").toFile()
            override fun getFilesDir(): File = files
            override fun getExternalFilesDir(type: String?): File = files
        }

        val res = AnkiCardCreator.addToAnki(
            context = context,
            result = lookupResult(
                GlossaryEntry(dictName = "DictA", glossary = "def A", definitionTags = "", termTags = ""),
            ),
            deck = "deck",
            model = "model",
            fieldMapJson = "{}",
            tags = "",
            dupCheck = false,
            dupScope = "collection",
            dupAction = "prevent",
            coverBytes = byteArrayOf(1, 2, 3, 4),
        )

        assertEquals(AnkiResult.Success(1L), res)
        assertTrue(bridge.lastFields.getValue("Picture").contains("<img src=\""))
    }

    private fun lookupResult(vararg glossaries: GlossaryEntry): LookupResult = LookupResult(
        matched = "복습",
        deinflected = "복습",
        process = emptyArray<TransformGroup>(),
        term = TermResult(
            expression = "복습",
            reading = "복습",
            rules = "",
            glossaries = arrayOf(*glossaries),
            frequencies = emptyArray(),
            pitches = emptyArray(),
        ),
        preprocessorSteps = 0,
    )

    private class CapturingBridge : AnkiCardBridge {
        var lastFields: Map<String, String> = emptyMap()
        override fun hasPermission(): Boolean = true
        override suspend fun ensureDefaultDeckName(): String = "deck"
        override suspend fun ensureLapisModelName(): String = "model"
        override suspend fun getDeckId(deckName: String): Long = 1L
        override suspend fun findNotes(expression: String, modelName: String?, deckId: Long?): List<Long> = emptyList()
        override suspend fun storeMedia(filename: String, data: ByteArray): String = filename
        override suspend fun storeMedia(source: AnkiSentenceAudioSource): String = "audio.m4a"
        override suspend fun addNote(deckName: String, modelName: String, fields: Map<String, String>, tags: List<String>): Long {
            lastFields = fields
            return 1L
        }
        override suspend fun updateNoteFields(noteId: Long, fields: Map<String, String>) = Unit
        override fun triggerSync() = Unit
    }
}
