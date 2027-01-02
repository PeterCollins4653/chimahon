package chimahon.anki

import android.content.ContextWrapper
import chimahon.GlossaryEntry
import chimahon.LookupResult
import chimahon.TermResult
import chimahon.TransformGroup
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

class MeaningPickerTest {

    @AfterEach
    fun tearDown() {
        AnkiCardCreator.resetBridgeFactoryForTests()
        AnkiCardCreator.resetFieldMapParserForTests()
    }

    private fun krdictJson(
        word: String,
        homonym: String,
        hanja: String = "",
        pos: String = "명사",
        level: String = "초급",
        pron: String = "[$word]",
        senses: List<String>,
        withExamples: Boolean = false,
    ): String {
        fun makeLi(sense: String, idx: Int) = buildJsonObject {
            put("tag", "li")
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("tag", "div")
                    put("content", sense)
                })
                if (withExamples) {
                    add(buildJsonObject {
                        put("tag", "details")
                        put("content", buildJsonArray {
                            add(buildJsonObject { put("tag", "summary"); put("content", "용례") })
                            add(buildJsonObject { put("tag", "div"); put("content", "예문 ${idx + 1}: $sense") })
                        })
                    })
                }
            })
        }
        return buildJsonArray {
            add(buildJsonObject {
                put("type", "structured-content")
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("tag", "div")
                        put("content", buildJsonArray {
                            add(buildJsonObject {
                                put("tag", "span")
                                put("content", buildJsonArray {
                                    add(JsonPrimitive(word))
                                    add(buildJsonObject { put("tag", "span"); put("content", homonym) })
                                })
                            })
                            if (hanja.isNotEmpty()) {
                                add(buildJsonObject {
                                    put("tag", "span")
                                    put("title", "word origin")
                                    put("content", "($hanja)")
                                })
                            }
                            add(JsonPrimitive(" "))
                            add(buildJsonObject { put("tag", "span"); put("content", pos) })
                            add(JsonPrimitive(" "))
                            add(buildJsonObject { put("tag", "span"); put("content", level) })
                        })
                    })
                    add(buildJsonObject {
                        put("tag", "div")
                        put("content", buildJsonArray {
                            add(buildJsonObject { put("tag", "span"); put("content", "발음") })
                            add(JsonPrimitive(" "))
                            add(buildJsonObject { put("tag", "span"); put("content", pron) })
                        })
                    })
                    add(buildJsonObject {
                        put("tag", "ol")
                        if (senses.size == 1) {
                            put("content", makeLi(senses[0], 0))
                        } else {
                            put("content", buildJsonArray {
                                senses.forEachIndexed { i, s -> add(makeLi(s, i)) }
                            })
                        }
                    })
                })
            })
        }.toString()
    }

    private fun naverJson(hanja: String, senses: List<String>): String = buildJsonArray {
        add(buildJsonObject {
            put("type", "structured-content")
            put("content", buildJsonArray {
                if (hanja.isNotEmpty()) {
                    add(buildJsonObject {
                        put("tag", "div")
                        put("data", buildJsonObject { put("content", "h") })
                        put("content", "($hanja)")
                    })
                }
                add(buildJsonObject {
                    put("tag", "ol")
                    put("content", buildJsonArray {
                        senses.forEach { s ->
                            add(buildJsonObject {
                                put("tag", "li")
                                put("content", buildJsonArray {
                                    add(buildJsonObject { put("tag", "div"); put("content", s) })
                                })
                            })
                        }
                    })
                })
            })
        })
    }.toString()

    private fun hanjaJson(hanja: String, breakdown: List<String>): String = buildJsonArray {
        add(buildJsonObject {
            put("type", "structured-content")
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("tag", "div")
                    put("data", buildJsonObject { put("content", "h") })
                    put("content", "【$hanja】")
                })
                breakdown.forEach { line ->
                    add(buildJsonObject {
                        put("tag", "div")
                        put("data", buildJsonObject { put("content", "r") })
                        put("content", line)
                    })
                }
            })
        })
    }.toString()

    private fun lookupResult(expression: String, vararg glossaries: GlossaryEntry): LookupResult = LookupResult(
        matched = expression,
        deinflected = expression,
        process = emptyArray<TransformGroup>(),
        term = TermResult(
            expression = expression,
            reading = expression,
            rules = "",
            glossaries = arrayOf(*glossaries),
            frequencies = emptyArray(),
            pitches = emptyArray(),
        ),
        preprocessorSteps = 0,
    )

    @Test
    fun `multi-sense krdict pruning and Pick Mode splitting preserve header, pronunciation, and sense numbers`() {
        val raw = krdictJson(
            word = "보다",
            homonym = "¹",
            pos = "동사",
            pron = "[보다] │ 활용 보아(봐)",
            senses = listOf("see; look at", "watch; read", "take care of"),
            withExamples = true,
        )
        val analysis = MeaningPicker.analyzeGlossarySenses(raw)
        assertTrue(analysis is MeaningPicker.GlossarySenseAnalysis.Ol)
        assertEquals(3, analysis!!.count)

        val pruned = MeaningPicker.pruneGlossaryBySenses(raw, setOf(1))
        assertTrue(pruned.contains("[보다] │ 활용 보아(봐)"))
        assertTrue(pruned.contains("watch; read"))
        assertFalse(pruned.contains("see; look at"))
        assertFalse(pruned.contains("take care of"))

        val split = MeaningPicker.splitGlossaryForPickMode(raw)
        assertNotNull(split)
        assertNotNull(split!!.headerJson)
        assertTrue(split.headerJson!!.contains("[보다] │ 활용 보아(봐)"))
        assertEquals(3, split.senseJsons.size)
        // Each split <ol><li> carries inline listStyleType "\"1.\"", "\"2.\"", "\"3.\"" for dictionary-renderer-core.
        split.senseJsons.forEachIndexed { idx, senseJson ->
            val parsed = Json.parseToJsonElement(senseJson).jsonArray[0].jsonObject["content"]!!.jsonArray
            val li = parsed[0].jsonObject["content"]!!.jsonArray[0].jsonObject
            assertEquals("\"${idx + 1}.\"", li["style"]!!.jsonObject["listStyleType"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `korean grammar numbered sections split cleanly and hanja rows never split`() {
        val grammar = buildJsonArray {
            add(buildJsonObject {
                put("type", "structured-content")
                put("content", buildJsonArray {
                    add(buildJsonObject { put("tag", "div"); put("data", buildJsonObject { put("content", "h") }); put("content", "【-랑/이랑】") })
                    add(buildJsonObject { put("tag", "div"); put("data", buildJsonObject { put("content", "h") }); put("content", "1. Enumeration (and)") })
                    add(buildJsonObject { put("tag", "div"); put("content", "Connects two nouns.") })
                    add(buildJsonObject { put("tag", "div"); put("data", buildJsonObject { put("content", "h") }); put("content", "2. Companionship (with)") })
                    add(buildJsonObject { put("tag", "div"); put("content", "Doing together.") })
                    add(buildJsonObject { put("tag", "div"); put("data", buildJsonObject { put("content", "h") }); put("content", "Usage") })
                    add(buildJsonObject { put("tag", "div"); put("content", "Attaches to nouns.") })
                })
            })
        }.toString()

        val analysis = MeaningPicker.analyzeGlossarySenses(grammar)
        assertTrue(analysis is MeaningPicker.GlossarySenseAnalysis.Sections)
        assertEquals(2, analysis!!.count)
        val pruned = MeaningPicker.pruneGlossaryBySenses(grammar, setOf(1))
        assertTrue(pruned.contains("【-랑/이랑】"))
        assertTrue(pruned.contains("2. Companionship (with)"))
        assertTrue(pruned.contains("Usage"))
        assertFalse(pruned.contains("1. Enumeration (and)"))

        val hj = hanjaJson("湖水", listOf("湖 호수 호", "水 물 수"))
        assertNull(MeaningPicker.analyzeGlossarySenses(hj))
    }

    @Test
    fun `NFKC Hanja extraction matches Korean Compatibility Ideographs and respects manual override`() {
        // U+F90A (金 Compatibility) should match U+91D1 (金 Unified) after NFKC normalization.
        assertEquals(listOf("金"), MeaningPicker.extractHanjaVariantsFromText("(\uF90A)"))

        val krCompat = GlossaryEntry("한국어기초사전 영어", krdictJson("김", "¹", "\uF90A", senses = listOf("Kim")), "", "")
        val hjUnified = GlossaryEntry("Hanja Dictionary", hanjaJson("\u91D1", listOf("金 쇠 금")), "", "")
        val hjOther = GlossaryEntry("Hanja Dictionary", hanjaJson("氣", listOf("氣 기운 기")), "", "")

        var session = MeaningPicker.PickSession.create(listOf(krCompat, hjUnified, hjOther))
        session = session.toggleRow(0)
        assertTrue(session.isRowPickedAll(1), "Hanja U+91D1 should auto-match compatibility U+F90A")
        assertFalse(session.isRowPickedAll(2))
        assertEquals(1, session.summary().manualPicked)
        assertEquals(1, session.summary().autoHanjaCount)

        // Manually unpick the auto-matched Hanja; toggling another sense must respect the override.
        session = session.toggleRow(1)
        assertFalse(session.isRowPickedAll(1))
        assertTrue(1 in session.manualHanjaOverrides)
    }

    @Test
    fun `companion full and NE dictionaries mirror bidirectionally, deduplicate badge count, and prioritize NE for Anki`() {
        val krFull1 = GlossaryEntry("한국어기초사전 영어", krdictJson("호수", "¹", "戶數", senses = listOf("number of houses"), withExamples = true), "", "")
        val krFull2 = GlossaryEntry("한국어기초사전 영어", krdictJson("호수", "²", "湖水", senses = listOf("lake"), withExamples = true), "", "")
        val nv = GlossaryEntry("Naver KO-EN ｜ EN-KO", naverJson("好手", listOf("a good move")), "", "")
        val hj1 = GlossaryEntry("Hanja Dictionary", hanjaJson("戶數", listOf("戶 house", "數 count")), "", "")
        val hj2 = GlossaryEntry("Hanja Dictionary", hanjaJson("湖水", listOf("湖 lake", "水 water")), "", "")
        val krNe1 = GlossaryEntry("한국어기초사전 영어 [NE]", krdictJson("호수", "¹", "戶數", senses = listOf("number of houses")), "", "")
        val krNe2 = GlossaryEntry("한국어기초사전 영어 [NE]", krdictJson("호수", "²", "湖水", senses = listOf("lake")), "", "")

        val glossaries = listOf(krFull1, krFull2, nv, hj1, hj2, krNe1, krNe2)
        var session = MeaningPicker.PickSession.create(glossaries)

        // Tap 호수² in full krdict → mirrors to krNe2 AND auto-picks hj2!
        session = session.toggleRow(1)
        assertTrue(session.isRowPickedAll(1))
        assertTrue(session.isRowPickedAll(6), "Twin row in [NE] must auto-select")
        assertTrue(session.isRowPickedAll(4), "Matching Hanja 【湖水】 must auto-select")
        assertFalse(session.isRowPickedAll(0))
        assertFalse(session.isRowPickedAll(5))

        // Summary must NOT double-count mirrored twins!
        val summary = session.summary()
        assertEquals(1, summary.manualPicked)
        assertEquals(1, summary.autoHanjaCount)
        assertEquals(listOf("湖水"), summary.autoHanjaLabels)
        assertTrue(summary.usesNoExamplesCompanion)

        val base = lookupResult("호수", krFull1, krFull2) // Simulates groupTerms where base only held first result!
        val projected = MeaningPicker.projectForMining(base, session)
        assertEquals(
            listOf("한국어기초사전 영어 [NE]", "한국어기초사전 영어", "Hanja Dictionary"),
            projected.pickedDictionaries,
        )
        assertEquals(setOf("한국어기초사전 영어"), projected.suppressedCompanionDictionaries)
        assertEquals(mapOf("한국어기초사전 영어 [NE]" to "한국어기초사전 영어"), projected.companionCategoryFallback)
        // Filtered glossaries: only 호수² in full & [NE], only 【湖水】 in Hanja, untouched Naver.
        assertEquals(4, projected.result.term.glossaries.size)
        assertTrue(projected.result.term.glossaries.any { it.dictName == "한국어기초사전 영어 [NE]" && it.glossary.contains("lake") })
        assertFalse(projected.result.term.glossaries.any { it.dictName == "한국어기초사전 영어 [NE]" && it.glossary.contains("number of houses") })

        // Tapping krNe2 directly toggles BOTH off and clears auto-Hanja.
        session = session.toggleRow(6)
        assertFalse(session.hasPicks)
    }

    @Test
    fun `AnkiCardCreator prioritizes NE companion across pipe fallback, glossary, glossary-first, bilingual, and selected-glossary`() {
        val fullEntry = GlossaryEntry("한국어기초사전 영어", "full-with-examples", "", "")
        val neEntry = GlossaryEntry("한국어기초사전 영어 [NE]", "ne-no-examples", "", "")
        val naverEntry = GlossaryEntry("Naver KO-EN", "naver-def", "", "")
        val hanjaEntry = GlossaryEntry("Hanja Dictionary", "hanja-lake", "", "")
        val result = lookupResult("호수", fullEntry, naverEntry, hanjaEntry, neEntry)

        val picked = listOf("한국어기초사전 영어 [NE]", "한국어기초사전 영어", "Hanja Dictionary")
        val suppressed = setOf("한국어기초사전 영어")
        val catFallback = mapOf("한국어기초사전 영어 [NE]" to "한국어기초사전 영어")
        val categories = mapOf(
            "한국어기초사전 영어" to DictionaryCategory.BILINGUAL,
            "한국어기초사전 영어 [NE]" to DictionaryCategory.EXCLUDE,
            "Naver KO-EN" to DictionaryCategory.BILINGUAL,
        )

        // 1. Pipe fallback with full listed BEFORE [NE]: [NE] still wins!
        val pipeFullFirst = AnkiCardCreator.renderTemplateForTests(
            template = "{single-glossary-한국어기초사전 영어 | single-glossary-한국어기초사전 영어 [NE]}",
            result = result,
            dictionaryCategories = categories,
            pickedDictionaries = picked,
            suppressedCompanionDictionaries = suppressed,
            companionCategoryFallback = catFallback,
        )
        assertTrue(pipeFullFirst.contains("ne-no-examples"))
        assertFalse(pipeFullFirst.contains("full-with-examples"))

        // 2. Pipe fallback with [NE] | Naver: [NE] wins when krdict picked, Naver wins when Naver picked!
        val pipeNe = AnkiCardCreator.renderTemplateForTests(
            template = "{single-glossary-한국어기초사전 영어 [NE] | single-glossary-Naver KO-EN}",
            result = result,
            dictionaryCategories = categories,
            pickedDictionaries = picked,
            suppressedCompanionDictionaries = suppressed,
            companionCategoryFallback = catFallback,
        )
        assertTrue(pipeNe.contains("ne-no-examples"))
        assertFalse(pipeNe.contains("naver-def"))

        val pipeNaverPicked = AnkiCardCreator.renderTemplateForTests(
            template = "{single-glossary-한국어기초사전 영어 [NE] | single-glossary-Naver KO-EN}",
            result = result,
            dictionaryCategories = categories,
            pickedDictionaries = listOf("Naver KO-EN"),
        )
        assertTrue(pipeNaverPicked.contains("naver-def"))
        assertFalse(pipeNaverPicked.contains("ne-no-examples"))

        // 3. General {glossary} suppresses mirrored full companion (no double-export!).
        val generalGlossary = AnkiCardCreator.renderTemplateForTests(
            template = "{glossary}",
            result = result,
            dictionaryCategories = categories,
            pickedDictionaries = picked,
            suppressedCompanionDictionaries = suppressed,
            companionCategoryFallback = catFallback,
        )
        assertTrue(generalGlossary.contains("ne-no-examples"))
        assertFalse(generalGlossary.contains("full-with-examples"))

        // 4. {glossary-first}, {selected-glossary}, and {bilingual-definition} (inheriting category even though [NE] was EXCLUDE!).
        for (marker in listOf("{glossary-first}", "{selected-glossary}", "{bilingual-definition}")) {
            val out = AnkiCardCreator.renderTemplateForTests(
                template = marker,
                result = result,
                dictionaryCategories = categories,
                pickedDictionaries = picked,
                suppressedCompanionDictionaries = suppressed,
                companionCategoryFallback = catFallback,
            )
            assertTrue(out.contains("ne-no-examples"), "$marker should export [NE] companion")
            assertFalse(out.contains("full-with-examples"), "$marker must not export full version")
        }

        // 5. Explicit single-glossary-한국어기초사전 영어 does NOT double-match [NE] when exact match exists.
        val exactFull = AnkiCardCreator.renderTemplateForTests(
            template = "{single-glossary-한국어기초사전 영어}",
            result = result,
        )
        assertTrue(exactFull.contains("full-with-examples"))
        assertFalse(exactFull.contains("ne-no-examples"))
    }

    @Test
    fun `addToAnki exports picked NE definition on fresh cards, duplicate add, and duplicate overwrite`() = runTest {
        val bridge = DuplicateCapturingBridge()
        AnkiCardCreator.bridgeFactory = { bridge }
        AnkiCardCreator.fieldMapParser = {
            mapOf(
                "Word" to "{expression}",
                "Definition" to "{single-glossary-한국어기초사전 영어 [NE] | single-glossary-Naver KO-EN}",
                "Hanja" to "{single-glossary-Hanja Dictionary}",
            )
        }
        val context = object : ContextWrapper(null) {
            private val files = Files.createTempDirectory("chimahon-pick-anki-test").toFile()
            override fun getFilesDir(): File = files
            override fun getExternalFilesDir(type: String?): File = files
        }

        val projectedResult = lookupResult(
            "호수",
            GlossaryEntry("한국어기초사전 영어", "lake-with-examples", "", ""),
            GlossaryEntry("한국어기초사전 영어 [NE]", "lake-only-no-examples", "", ""),
            GlossaryEntry("Hanja Dictionary", "hanja-lake-only", "", ""),
        )
        val picked = listOf("한국어기초사전 영어 [NE]", "한국어기초사전 영어", "Hanja Dictionary")
        val suppressed = setOf("한국어기초사전 영어")

        // 1. Fresh card
        val fresh = AnkiCardCreator.addToAnki(
            context = context,
            result = projectedResult,
            deck = "Korean",
            model = "Korean",
            fieldMapJson = "{}",
            tags = "",
            dupCheck = true,
            dupScope = "collection",
            dupAction = "add",
            pickedDictionaries = picked,
            suppressedCompanionDictionaries = suppressed,
        )
        assertEquals(AnkiResult.Success(1L), fresh)
        assertEquals(1, bridge.addedNotes.size)
        assertTrue(bridge.addedNotes[0].getValue("Definition").contains("lake-only-no-examples"))
        assertFalse(bridge.addedNotes[0].getValue("Definition").contains("lake-with-examples"))
        assertTrue(bridge.addedNotes[0].getValue("Hanja").contains("hanja-lake-only"))

        // 2. Duplicate card with dupAction = "add"
        val dupAdd = AnkiCardCreator.addToAnki(
            context = context,
            result = projectedResult,
            deck = "Korean",
            model = "Korean",
            fieldMapJson = "{}",
            tags = "",
            dupCheck = true,
            dupScope = "collection",
            dupAction = "add",
            pickedDictionaries = picked,
            suppressedCompanionDictionaries = suppressed,
        )
        assertEquals(AnkiResult.Success(2L), dupAdd)
        assertEquals(2, bridge.addedNotes.size)
        assertTrue(bridge.addedNotes[1].getValue("Definition").contains("lake-only-no-examples"))

        // 3. Duplicate card with dupAction = "overwrite"
        val overwriteResult = lookupResult(
            "호수",
            GlossaryEntry("한국어기초사전 영어 [NE]", "room-number-no-examples", "", ""),
            GlossaryEntry("Hanja Dictionary", "hanja-room-only", "", ""),
        )
        val dupOverwrite = AnkiCardCreator.addToAnki(
            context = context,
            result = overwriteResult,
            deck = "Korean",
            model = "Korean",
            fieldMapJson = "{}",
            tags = "",
            dupCheck = true,
            dupScope = "collection",
            dupAction = "overwrite",
            pickedDictionaries = listOf("한국어기초사전 영어 [NE]", "Hanja Dictionary"),
        )
        assertEquals(AnkiResult.Success(1L), dupOverwrite)
        assertEquals(1, bridge.updatedNotes.size)
        assertTrue(bridge.updatedNotes[0].second.getValue("Definition").contains("room-number-no-examples"))
        assertTrue(bridge.updatedNotes[0].second.getValue("Hanja").contains("hanja-room-only"))
    }

    @Test
    fun `unavailable sentence audio falls through pipe fallback while still reporting warning`() = runTest {
        val bridge = DuplicateCapturingBridge()
        AnkiCardCreator.bridgeFactory = { bridge }
        AnkiCardCreator.fieldMapParser = {
            mapOf(
                "Word" to "{expression}",
                "Audio" to "{sentence-audio | reading}",
            )
        }
        val context = object : ContextWrapper(null) {
            private val files = Files.createTempDirectory("chimahon-unavailable-audio-test").toFile()
            override fun getFilesDir(): File = files
            override fun getExternalFilesDir(type: String?): File = files
        }

        val res = AnkiCardCreator.addToAnki(
            context = context,
            result = lookupResult(
                "호수",
                GlossaryEntry("한국어기초사전 영어 [NE]", "lake", "", ""),
            ),
            deck = "Korean",
            model = "Korean",
            fieldMapJson = "{}",
            tags = "",
            dupCheck = false,
            dupScope = "collection",
            dupAction = "prevent",
            mediaRequest = AnkiMediaRequest(
                sentenceAudioProvider = LazyAnkiSentenceAudioProvider {
                    AnkiSentenceAudioPreparation.Unavailable(AnkiSentenceAudioFailure.EXTRACTION_FAILED)
                },
            ),
        )

        val success = res as AnkiResult.Success
        assertEquals("호수", bridge.addedNotes.single().getValue("Audio"))
        assertEquals(
            listOf(AnkiMediaWarning.SentenceAudioGenerationFailed(AnkiSentenceAudioFailure.EXTRACTION_FAILED)),
            success.mediaWarnings,
        )
    }

    private class DuplicateCapturingBridge : AnkiCardBridge {
        private var nextId = 1L
        private val existingIds = mutableListOf<Long>()
        val addedNotes = mutableListOf<Map<String, String>>()
        val updatedNotes = mutableListOf<Pair<Long, Map<String, String>>>()

        override fun hasPermission(): Boolean = true
        override suspend fun ensureDefaultDeckName(): String = "Korean"
        override suspend fun ensureLapisModelName(): String = "Korean"
        override suspend fun getDeckId(deckName: String): Long = 1L
        override suspend fun findNotes(expression: String, modelName: String?, deckId: Long?): List<Long> = existingIds.toList()
        override suspend fun storeMedia(filename: String, data: ByteArray): String = filename
        override suspend fun storeDeduplicatedMedia(filename: String, data: ByteArray): String = filename
        override suspend fun storeMedia(source: AnkiSentenceAudioSource): String = "audio.m4a"
        override suspend fun addNote(deckName: String, modelName: String, fields: Map<String, String>, tags: List<String>): Long {
            val id = nextId++
            existingIds.add(id)
            addedNotes.add(fields)
            return id
        }
        override suspend fun updateNoteFields(noteId: Long, fields: Map<String, String>): Any? {
            updatedNotes.add(noteId to fields)
            return true
        }
        override fun triggerSync() = Unit
    }
}
