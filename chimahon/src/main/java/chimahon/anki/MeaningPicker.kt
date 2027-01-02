package chimahon.anki

import chimahon.FrequencyEntry
import chimahon.GlossaryEntry
import chimahon.LookupResult
import chimahon.PitchEntry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import java.text.Normalizer

/**
 * Pure Kotlin selective meaning mining engine for Chimahon:
 * - Multi-sense glossary analysis, JSON pruning, and Pick Mode splitting
 * - Korean Hanja extraction & automatic Hanja dictionary matching (NFKC-normalized)
 * - Full ↔ [NE] (no-examples) companion dictionary detection & bidirectional sync
 * - Per-dictionary mining projection with no-examples priority ordering
 */
object MeaningPicker {

    private val json = Json { ignoreUnknownKeys = true }

    private val STRUCTURED_SINGLE_ELEMENT_TAGS = setOf(
        "a", "br", "code", "details", "div", "em", "img", "li", "ol", "p", "rp", "rt",
        "ruby", "small", "span", "strong", "sub", "summary", "sup", "table", "tbody",
        "td", "tfoot", "th", "thead", "tr", "ul",
    )
    private val NUMBERED_SECTION_HEADING = Regex("""^\d+\.\s""")
    private val HANJA_VARIANT_SPLIT = Regex("""[/·ㆍ,;]+""")
    private val BRACKETED_HANJA_PATTERN = Regex("""【([^】]*)】""")
    private val WTY_HANJA_PATTERN = Regex("""\(hanja\s+([^)]+)\)""", RegexOption.IGNORE_CASE)
    private val PAREN_PATTERN = Regex("""\(([^)]+)\)""")
    internal val NO_EXAMPLES_TITLE_PATTERN = Regex(
        """\[\s*ne\s*]|\(\s*no[\s_-]*examples?\s*\)|\[\s*no[\s_-]*examples?\s*]|\bno[\s_-]*examples?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val NO_EXAMPLES_STRIP_PATTERN = Regex(
        """\s*(?:\[\s*ne\s*]|\(\s*no[\s_-]*examples?\s*\)|\[\s*no[\s_-]*examples?\s*]|\bno[\s_-]*examples?\b)\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val MULTI_SPACE = Regex("""\s+""")

    // -------------------------------------------------------------------------
    // Sense analysis, pruning, and Pick Mode splitting
    // -------------------------------------------------------------------------

    data class SectionRange(val start: Int, val end: Int)

    sealed class GlossarySenseAnalysis {
        abstract val count: Int

        data class Items(val indices: List<Int>) : GlossarySenseAnalysis() {
            override val count: Int get() = indices.size
        }

        data class Ol(
            val itemIndex: Int,
            val wrapped: Boolean,
            val listIndex: Int,
            override val count: Int,
        ) : GlossarySenseAnalysis()

        data class Sections(
            val itemIndex: Int,
            val wrapped: Boolean,
            val sections: List<SectionRange>,
        ) : GlossarySenseAnalysis() {
            override val count: Int get() = sections.size
        }
    }

    data class SplitGlossaryPieces(
        val headerJson: String?,
        val senseJsons: List<String>,
        val footerJson: String?,
    )

    private fun parseJsonOrNull(raw: String): JsonElement? {
        val trimmed = raw.trimStart()
        if (trimmed.isEmpty() || (trimmed[0] != '[' && trimmed[0] != '{')) return null
        return runCatching { json.parseToJsonElement(trimmed) }.getOrNull()
    }

    private fun isRenderableGlossItem(item: JsonElement): Boolean = when (item) {
        is JsonNull, is JsonArray -> false
        is JsonPrimitive -> item.isString && item.content.isNotBlank()
        is JsonObject -> true
    }

    private fun isStructuredElementNode(node: JsonElement?, expectedTag: String? = null): Boolean {
        val obj = node as? JsonObject ?: return false
        val tag = (obj["tag"] as? JsonPrimitive)?.contentOrNull?.lowercase() ?: return false
        return if (expectedTag == null) tag in STRUCTURED_SINGLE_ELEMENT_TAGS else tag == expectedTag
    }

    private fun JsonObject.dataContent(): String? =
        ((this["data"] as? JsonObject)?.get("content") as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.titleString(): String? =
        (this["title"] as? JsonPrimitive)?.contentOrNull

    fun analyzeGlossarySenses(rawGlossary: String): GlossarySenseAnalysis? {
        val parsed = parseJsonOrNull(rawGlossary) ?: return null
        val items: List<JsonElement> = if (parsed is JsonArray) parsed else listOf(parsed)
        val renderableIndices = items.indices.filter { isRenderableGlossItem(items[it]) }
        if (renderableIndices.size >= 2) {
            return GlossarySenseAnalysis.Items(renderableIndices)
        }
        if (renderableIndices.size != 1) return null
        val itemIndex = renderableIndices[0]
        val item = items[itemIndex] as? JsonObject ?: return null
        if ((item["type"] as? JsonPrimitive)?.contentOrNull != "structured-content") return null

        var contentNode = item["content"]
        var wrapped = false
        if (isStructuredElementNode(contentNode, "div") && (contentNode as JsonObject)["content"] is JsonArray) {
            contentNode = contentNode["content"]
            wrapped = true
        }
        val nodes = contentNode as? JsonArray ?: return null

        // Case 1: exactly one top-level <ol> with >= 2 <li> children.
        val olIndices = nodes.indices.filter { isStructuredElementNode(nodes[it], "ol") }
        if (olIndices.size == 1) {
            val listIndex = olIndices[0]
            val listContent = (nodes[listIndex] as JsonObject)["content"] as? JsonArray
            if (listContent != null && listContent.size >= 2 && listContent.all { isStructuredElementNode(it, "li") }) {
                return GlossarySenseAnalysis.Ol(
                    itemIndex = itemIndex,
                    wrapped = wrapped,
                    listIndex = listIndex,
                    count = listContent.size,
                )
            }
        }
        if (olIndices.size >= 2) return null

        // Case 2: flat numbered heading sections (`1. ...`, `2. ...`) using div[data-sc-content="h"].
        val headingIndices = nodes.indices.filter { idx ->
            val node = nodes[idx] as? JsonObject ?: return@filter false
            isStructuredElementNode(node, "div") &&
                node.dataContent() == "h" &&
                (node["content"] as? JsonPrimitive)?.contentOrNull?.let { NUMBERED_SECTION_HEADING.containsMatchIn(it) } == true
        }
        if (headingIndices.size >= 2) {
            var footerStart = nodes.size
            for (idx in (headingIndices.last() + 1) until nodes.size) {
                val node = nodes[idx]
                val obj = node as? JsonObject
                if (isStructuredElementNode(node, "details") ||
                    (isStructuredElementNode(node, "div") && obj?.dataContent() in setOf("r", "h"))
                ) {
                    footerStart = idx
                    break
                }
            }
            val sections = headingIndices.mapIndexed { sIdx, start ->
                val end = if (sIdx + 1 < headingIndices.size) headingIndices[sIdx + 1] else footerStart
                SectionRange(start, end)
            }
            return GlossarySenseAnalysis.Sections(itemIndex = itemIndex, wrapped = wrapped, sections = sections)
        }
        return null
    }

    private fun wrapStructuredNodes(
        originalItem: JsonObject,
        wrapped: Boolean,
        newNodes: List<JsonElement>,
        asArray: Boolean,
    ): String {
        val nextContent: JsonElement = if (wrapped) {
            val outerDiv = originalItem["content"] as JsonObject
            JsonObject(outerDiv.toMutableMap().apply { put("content", JsonArray(newNodes)) })
        } else {
            JsonArray(newNodes)
        }
        val nextItem = JsonObject(originalItem.toMutableMap().apply { put("content", nextContent) })
        return if (asArray) JsonArray(listOf(nextItem)).toString() else nextItem.toString()
    }

    fun pruneGlossaryBySenses(rawGlossary: String, selectedIndices: Set<Int>): String {
        if (selectedIndices.isEmpty()) return rawGlossary
        val analysis = analyzeGlossarySenses(rawGlossary) ?: return rawGlossary
        val parsed = parseJsonOrNull(rawGlossary) ?: return rawGlossary
        val isArray = parsed is JsonArray
        val items: List<JsonElement> = if (parsed is JsonArray) parsed else listOf(parsed)

        return when (analysis) {
            is GlossarySenseAnalysis.Items -> {
                val kept = buildList {
                    analysis.indices.forEachIndexed { senseIdx, rawIdx ->
                        if (senseIdx in selectedIndices) add(items[rawIdx])
                    }
                }
                if (kept.isEmpty()) rawGlossary else JsonArray(kept).toString()
            }
            is GlossarySenseAnalysis.Ol -> {
                val item = items[analysis.itemIndex] as JsonObject
                val nodes = (if (analysis.wrapped) (item["content"] as JsonObject)["content"] else item["content"]) as JsonArray
                val listObj = nodes[analysis.listIndex] as JsonObject
                val listContent = listObj["content"] as JsonArray
                val kept = listContent.filterIndexed { senseIdx, _ -> senseIdx in selectedIndices }
                if (kept.isEmpty()) return rawGlossary
                val nextList = JsonObject(listObj.toMutableMap().apply { put("content", JsonArray(kept)) })
                val nextNodes = nodes.mapIndexed { idx, node -> if (idx == analysis.listIndex) nextList else node }
                wrapStructuredNodes(item, analysis.wrapped, nextNodes, isArray)
            }
            is GlossarySenseAnalysis.Sections -> {
                val item = items[analysis.itemIndex] as JsonObject
                val nodes = (if (analysis.wrapped) (item["content"] as JsonObject)["content"] else item["content"]) as JsonArray
                val firstStart = analysis.sections.first().start
                val lastEnd = analysis.sections.last().end
                val nextNodes = mutableListOf<JsonElement>()
                for (i in 0 until firstStart) nextNodes.add(nodes[i])
                var keptAny = false
                analysis.sections.forEachIndexed { sIdx, section ->
                    if (sIdx in selectedIndices) {
                        for (i in section.start until section.end) nextNodes.add(nodes[i])
                        keptAny = true
                    }
                }
                if (!keptAny) return rawGlossary
                for (i in lastEnd until nodes.size) nextNodes.add(nodes[i])
                wrapStructuredNodes(item, analysis.wrapped, nextNodes, isArray)
            }
        }
    }

    /**
     * Splits a multi-sense glossary into header + per-sense display JSONs + optional footer for
     * In-Place Pick Mode. Injects `"listStyleType": "\"N.\""` onto split `<ol><li>` items because
     * `dictionary-renderer-core` ignores HTML `<ol start>`, preserving visual sense numbering `1., 2., 3.`.
     */
    fun splitGlossaryForPickMode(rawGlossary: String): SplitGlossaryPieces? {
        val analysis = analyzeGlossarySenses(rawGlossary) ?: return null
        val parsed = parseJsonOrNull(rawGlossary) ?: return null
        val isArray = parsed is JsonArray
        val items: List<JsonElement> = if (parsed is JsonArray) parsed else listOf(parsed)

        return when (analysis) {
            is GlossarySenseAnalysis.Items -> {
                val senseJsons = analysis.indices.map { idx -> JsonArray(listOf(items[idx])).toString() }
                SplitGlossaryPieces(headerJson = null, senseJsons = senseJsons, footerJson = null)
            }
            is GlossarySenseAnalysis.Ol -> {
                val item = items[analysis.itemIndex] as JsonObject
                val nodes = (if (analysis.wrapped) (item["content"] as JsonObject)["content"] else item["content"]) as JsonArray
                val listObj = nodes[analysis.listIndex] as JsonObject
                val listContent = listObj["content"] as JsonArray
                val headerNodes = nodes.subList(0, analysis.listIndex)
                val footerNodes = nodes.subList(analysis.listIndex + 1, nodes.size)
                val headerJson = headerNodes.takeIf { it.isNotEmpty() }
                    ?.let { wrapStructuredNodes(item, analysis.wrapped, it, isArray) }
                val footerJson = footerNodes.takeIf { it.isNotEmpty() }
                    ?.let { wrapStructuredNodes(item, analysis.wrapped, it, isArray) }
                val olListStyle = ((listObj["style"] as? JsonObject)?.get("listStyleType") as? JsonPrimitive)?.contentOrNull
                val senseJsons = listContent.mapIndexed { senseIdx, liElement ->
                    val liObj = liElement as JsonObject
                    val liStyle = liObj["style"] as? JsonObject
                    val existingLiMarker = (liStyle?.get("listStyleType") as? JsonPrimitive)?.contentOrNull
                    val numberedLi = if (existingLiMarker == null && olListStyle?.lowercase() != "none") {
                        val mergedStyle = JsonObject(
                            (liStyle?.toMutableMap() ?: linkedMapOf()).apply {
                                put("listStyleType", JsonPrimitive("\"${senseIdx + 1}.\""))
                            },
                        )
                        JsonObject(liObj.toMutableMap().apply { put("style", mergedStyle) })
                    } else {
                        liObj
                    }
                    val singleList = JsonObject(listObj.toMutableMap().apply {
                        put("content", JsonArray(listOf(numberedLi)))
                    })
                    wrapStructuredNodes(item, analysis.wrapped, listOf(singleList), isArray)
                }
                SplitGlossaryPieces(headerJson = headerJson, senseJsons = senseJsons, footerJson = footerJson)
            }
            is GlossarySenseAnalysis.Sections -> {
                val item = items[analysis.itemIndex] as JsonObject
                val nodes = (if (analysis.wrapped) (item["content"] as JsonObject)["content"] else item["content"]) as JsonArray
                val firstStart = analysis.sections.first().start
                val lastEnd = analysis.sections.last().end
                val headerJson = nodes.subList(0, firstStart).takeIf { it.isNotEmpty() }
                    ?.let { wrapStructuredNodes(item, analysis.wrapped, it, isArray) }
                val footerJson = nodes.subList(lastEnd, nodes.size).takeIf { it.isNotEmpty() }
                    ?.let { wrapStructuredNodes(item, analysis.wrapped, it, isArray) }
                val senseJsons = analysis.sections.map { section ->
                    wrapStructuredNodes(item, analysis.wrapped, nodes.subList(section.start, section.end), isArray)
                }
                SplitGlossaryPieces(headerJson = headerJson, senseJsons = senseJsons, footerJson = footerJson)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Hanja extraction & matching (NFKC-normalized for Korean Compatibility Ideographs)
    // -------------------------------------------------------------------------

    data class RowHanjaInfo(val isHanjaDict: Boolean, val variants: List<String>)

    private fun containsHan(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private fun keepOnlyHan(text: String): String {
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) {
                sb.appendCodePoint(cp)
            }
            i += Character.charCount(cp)
        }
        return sb.toString()
    }

    fun extractHanjaVariantsFromText(text: String?): List<String> {
        if (text.isNullOrEmpty() || !containsHan(text)) return emptyList()
        val variants = mutableListOf<String>()
        val seen = HashSet<String>()
        for (part in HANJA_VARIANT_SPLIT.split(text)) {
            // NFKC unifies Korean CJK Compatibility Ideographs (e.g. 金 U+F90A → 金 U+91D1).
            val cleaned = keepOnlyHan(Normalizer.normalize(part, Normalizer.Form.NFKC))
            if (cleaned.isNotEmpty() && seen.add(cleaned)) {
                variants.add(cleaned)
            }
        }
        return variants
    }

    private fun findStructuredNode(node: JsonElement?, predicate: (JsonObject) -> Boolean): JsonObject? {
        if (node == null) return null
        if (node is JsonArray) {
            for (child in node) {
                findStructuredNode(child, predicate)?.let { return it }
            }
            return null
        }
        if (node is JsonObject) {
            if (predicate(node)) return node
            return findStructuredNode(node["content"], predicate)
        }
        return null
    }

    private fun extractStructuredText(node: JsonElement?): String = when (node) {
        is JsonPrimitive -> node.contentOrNull.orEmpty()
        is JsonArray -> node.joinToString("") { extractStructuredText(it) }
        is JsonObject -> extractStructuredText(node["content"])
        else -> ""
    }

    fun extractRowHanjaInfo(rawGlossary: String): RowHanjaInfo? {
        val parsed = parseJsonOrNull(rawGlossary) ?: return null
        val items: List<JsonElement> = if (parsed is JsonArray) parsed else listOf(parsed)
        val structured = items.firstOrNull {
            it is JsonObject && (it["type"] as? JsonPrimitive)?.contentOrNull == "structured-content"
        } as? JsonObject ?: return null

        var contentNode = structured["content"]
        if (isStructuredElementNode(contentNode, "div") && (contentNode as JsonObject)["content"] is JsonArray) {
            contentNode = contentNode["content"]
        }
        val nodes = contentNode as? JsonArray ?: return null
        if (nodes.isEmpty()) return null

        val first = nodes[0]
        val firstObj = first as? JsonObject

        // 1. Hanja breakdown dictionary row: leading div[h] with 【Hanja】 + div[r] rows and no <ol>.
        if (firstObj != null && isStructuredElementNode(first, "div") && firstObj.dataContent() == "h") {
            val firstText = (firstObj["content"] as? JsonPrimitive)?.contentOrNull
            if (firstText != null) {
                val bracketed = BRACKETED_HANJA_PATTERN.find(firstText)
                val hasBreakdown = (1 until nodes.size).any { idx ->
                    val n = nodes[idx] as? JsonObject
                    n != null && isStructuredElementNode(n, "div") && n.dataContent() == "r"
                }
                val hasOl = nodes.any { isStructuredElementNode(it, "ol") }
                if (bracketed != null && hasBreakdown && !hasOl) {
                    val variants = extractHanjaVariantsFromText(bracketed.groupValues[1])
                    return if (variants.isNotEmpty()) RowHanjaInfo(isHanjaDict = true, variants = variants) else null
                }
                // 2. Naver KO-EN Hanja header: leading div[h] like (湖水) or (可歎―·可嘆―).
                if (bracketed == null) {
                    val variants = extractHanjaVariantsFromText(firstText)
                    if (variants.isNotEmpty()) return RowHanjaInfo(isHanjaDict = false, variants = variants)
                }
            }
        }

        // 3. krdict-en word origin span inside leading header div.
        val wordOrigin = findStructuredNode(first) { node ->
            node.titleString() == "word origin" && (node["content"] as? JsonPrimitive)?.isString == true
        }
        if (wordOrigin != null) {
            val variants = extractHanjaVariantsFromText((wordOrigin["content"] as JsonPrimitive).content)
            if (variants.isNotEmpty()) return RowHanjaInfo(isHanjaDict = false, variants = variants)
        }

        // 4. wty-ko-en Grammar-content `(hanja 湖水)` or `(hanja 沙果/砂果)`.
        val grammarContent = findStructuredNode(first) { node ->
            node.dataContent() == "Grammar-content" && (node["content"] as? JsonPrimitive)?.isString == true
        }
        if (grammarContent != null) {
            val match = WTY_HANJA_PATTERN.find((grammarContent["content"] as JsonPrimitive).content)
            if (match != null) {
                val variants = extractHanjaVariantsFromText(match.groupValues[1])
                if (variants.isNotEmpty()) return RowHanjaInfo(isHanjaDict = false, variants = variants)
            }
        }

        // 5. Generic parenthesized Hanja in leading header div.
        if (isStructuredElementNode(first, "div")) {
            val match = PAREN_PATTERN.findAll(extractStructuredText(first))
                .firstOrNull { containsHan(it.groupValues[1]) }
            if (match != null) {
                val variants = extractHanjaVariantsFromText(match.groupValues[1])
                if (variants.isNotEmpty()) return RowHanjaInfo(isHanjaDict = false, variants = variants)
            }
        }
        return null
    }

    /** Returns indices into [glossaries] of matched Hanja dictionary rows. */
    fun matchHanjaGlossaries(
        glossaries: List<GlossaryEntry>,
        pickedSourceIndices: Collection<Int>,
        infoByIndex: List<RowHanjaInfo?> = glossaries.map { extractRowHanjaInfo(it.glossary) },
    ): List<Int> {
        val hanjaEntries = mutableListOf<Pair<Int, List<String>>>()
        infoByIndex.forEachIndexed { idx, info ->
            if (info != null && info.isHanjaDict && info.variants.isNotEmpty()) {
                hanjaEntries.add(idx to info.variants)
            }
        }
        if (hanjaEntries.isEmpty()) return emptyList()
        val matched = LinkedHashSet<Int>()
        for (srcIdx in pickedSourceIndices) {
            val info = infoByIndex.getOrNull(srcIdx) ?: continue
            if (info.isHanjaDict || info.variants.isEmpty()) continue
            val srcSet = info.variants.toSet()
            val exact = hanjaEntries.filter { (_, variants) ->
                variants.size == srcSet.size && variants.all { it in srcSet }
            }
            val chosen = if (exact.isNotEmpty()) {
                exact
            } else {
                hanjaEntries.filter { (_, variants) -> variants.any { it in srcSet } }
            }
            for ((idx, _) in chosen) matched.add(idx)
        }
        return matched.toList()
    }

    // -------------------------------------------------------------------------
    // Companion dictionary detection (Full ↔ [NE] no-examples)
    // -------------------------------------------------------------------------

    data class CompanionAnalysis(
        /** Maps a glossary's list index to its paired twin indices in companion dictionaries. */
        val twins: Map<Int, List<Int>>,
        /** Maps a with-examples dictName → set of preferred no-examples companion dictNames. */
        val preferredCompanions: Map<String, Set<String>>,
    ) {
        companion object {
            val Empty = CompanionAnalysis(emptyMap(), emptyMap())
        }
    }

    private class StripState {
        var hadDetails: Boolean = false
        var isStructured: Boolean = false
    }

    private data class CanonicalCompanionInfo(
        val key: String,
        val hadDetails: Boolean,
        val isStructured: Boolean,
    )

    internal fun normalizeCompanionBaseTitle(title: String): String =
        title.replace(NO_EXAMPLES_STRIP_PATTERN, " ")
            .replace(MULTI_SPACE, " ")
            .trim()
            .lowercase()

    internal fun isNoExamplesDictionaryName(name: String): Boolean =
        NO_EXAMPLES_TITLE_PATTERN.containsMatchIn(name)

    private fun isDetailsElement(element: JsonElement?): Boolean {
        val obj = element as? JsonObject ?: return false
        return (obj["tag"] as? JsonPrimitive)?.contentOrNull?.equals("details", ignoreCase = true) == true
    }

    private fun stripStructuredDetails(node: JsonElement, state: StripState): JsonElement = when (node) {
        is JsonArray -> buildJsonArray {
            for (item in node) {
                if (isDetailsElement(item)) {
                    state.hadDetails = true
                    continue
                }
                add(stripStructuredDetails(item, state))
            }
        }
        is JsonObject -> {
            if ((node["type"] as? JsonPrimitive)?.contentOrNull == "structured-content") {
                state.isStructured = true
            }
            buildJsonObject {
                for ((k, v) in node) {
                    if (k == "content") {
                        if (isDetailsElement(v)) {
                            state.hadDetails = true
                            continue
                        }
                        put(k, stripStructuredDetails(v, state))
                    } else {
                        put(k, v)
                    }
                }
            }
        }
        else -> node
    }

    private fun canonicalCompanionInfo(rawGlossary: String): CanonicalCompanionInfo? {
        val parsed = parseJsonOrNull(rawGlossary) ?: return null
        val state = StripState()
        val stripped = stripStructuredDetails(parsed, state)
        return CanonicalCompanionInfo(
            key = stripped.toString(),
            hadDetails = state.hadDetails,
            isStructured = state.isStructured,
        )
    }

    fun analyzeCompanionGlossaries(glossaries: List<GlossaryEntry>): CompanionAnalysis {
        if (glossaries.size < 2) return CompanionAnalysis.Empty
        val dicts = glossaries.mapTo(HashSet()) { it.dictName }
        if (dicts.size < 2) return CompanionAnalysis.Empty

        data class SlotEntry(val index: Int, val dict: String, val info: CanonicalCompanionInfo)

        val dictOccurrences = HashMap<String, MutableMap<String, Int>>()
        val bySlot = LinkedHashMap<String, MutableList<SlotEntry>>()
        glossaries.forEachIndexed { idx, row ->
            val info = canonicalCompanionInfo(row.glossary) ?: return@forEachIndexed
            val counts = dictOccurrences.getOrPut(row.dictName) { HashMap() }
            val occ = counts[info.key] ?: 0
            counts[info.key] = occ + 1
            val slotKey = "$occ\u0000${info.key}"
            bySlot.getOrPut(slotKey) { mutableListOf() }.add(SlotEntry(idx, row.dictName, info))
        }

        val baseTitles = HashMap<String, String>()
        fun baseTitleOf(dict: String): String = baseTitles.getOrPut(dict) { normalizeCompanionBaseTitle(dict) }

        val twins = LinkedHashMap<Int, MutableList<Int>>()
        fun addTwin(a: Int, b: Int) {
            val list = twins.getOrPut(a) { mutableListOf() }
            if (b !in list) list.add(b)
        }

        data class PairStats(val dictA: String, val dictB: String, var detailsA: Int = 0, var detailsB: Int = 0)
        val pairStats = LinkedHashMap<String, PairStats>()

        for (slot in bySlot.values) {
            if (slot.size < 2) continue
            for (i in slot.indices) {
                for (j in (i + 1) until slot.size) {
                    val a = slot[i]
                    val b = slot[j]
                    if (a.dict == b.dict) continue
                    val sameBase = baseTitleOf(a.dict).isNotEmpty() && baseTitleOf(a.dict) == baseTitleOf(b.dict)
                    val eligible = a.info.isStructured || b.info.isStructured || sameBase
                    if (!eligible) continue
                    addTwin(a.index, b.index)
                    addTwin(b.index, a.index)
                    val (first, second) = if (a.dict < b.dict) a to b else b to a
                    val pairKey = "${first.dict}\u0000${second.dict}"
                    val stats = pairStats.getOrPut(pairKey) { PairStats(first.dict, second.dict) }
                    if (first.info.hadDetails) stats.detailsA += 1
                    if (second.info.hadDetails) stats.detailsB += 1
                }
            }
        }

        val preferredCompanions = LinkedHashMap<String, MutableSet<String>>()
        fun markPreferred(baseDict: String, preferredDict: String) {
            preferredCompanions.getOrPut(baseDict) { LinkedHashSet() }.add(preferredDict)
        }

        for (stats in pairStats.values) {
            val neA = isNoExamplesDictionaryName(stats.dictA)
            val neB = isNoExamplesDictionaryName(stats.dictB)
            when {
                neB && !neA -> markPreferred(stats.dictA, stats.dictB)
                neA && !neB -> markPreferred(stats.dictB, stats.dictA)
                stats.detailsB == 0 && stats.detailsA > 0 -> markPreferred(stats.dictA, stats.dictB)
                stats.detailsA == 0 && stats.detailsB > 0 -> markPreferred(stats.dictB, stats.dictA)
            }
        }

        return CompanionAnalysis(
            twins = twins.mapValues { it.value.toList() },
            preferredCompanions = preferredCompanions.mapValues { it.value.toSet() },
        )
    }

    internal fun orderPickedDictionaries(
        pickedDictionaries: List<String>,
        preferredCompanions: Map<String, Set<String>>,
    ): List<String> {
        if (preferredCompanions.isEmpty() || pickedDictionaries.size < 2) return pickedDictionaries
        val pickedSet = pickedDictionaries.toSet()
        val ordered = ArrayList<String>(pickedDictionaries.size)
        val emitted = HashSet<String>()
        for (dict in pickedDictionaries) {
            if (dict in emitted) continue
            preferredCompanions[dict]?.forEach { companion ->
                if (companion in pickedSet && emitted.add(companion)) {
                    ordered.add(companion)
                }
            }
            if (emitted.add(dict)) {
                ordered.add(dict)
            }
        }
        return ordered
    }

    // -------------------------------------------------------------------------
    // Stateful Pick Session (immutable value object for Compose state hoisting)
    // -------------------------------------------------------------------------

    sealed class RowPick {
        data object All : RowPick()
        data class Senses(val indices: Set<Int>) : RowPick()
    }

    data class PickSummary(
        val totalPicked: Int,
        val manualPicked: Int,
        val autoHanjaCount: Int,
        val autoHanjaLabels: List<String>,
        val usesNoExamplesCompanion: Boolean,
    )

    data class PickSession(
        val glossaries: List<GlossaryEntry>,
        val analyses: List<GlossarySenseAnalysis?>,
        val hanjaInfo: List<RowHanjaInfo?>,
        val companions: CompanionAnalysis,
        val picks: Map<Int, RowPick> = emptyMap(),
        val autoPickedHanja: Set<Int> = emptySet(),
        val manualHanjaOverrides: Set<Int> = emptySet(),
    ) {
        val hasPicks: Boolean get() = picks.isNotEmpty()

        fun hasMultiMeaning(): Boolean =
            glossaries.size > 1 || analyses.any { it != null }

        fun dictHasPicks(dictName: String): Boolean =
            glossaries.indices.any { idx -> glossaries[idx].dictName == dictName && idx in picks }

        fun isRowPickedAll(index: Int): Boolean = picks[index] is RowPick.All

        fun isSensePicked(index: Int, senseIndex: Int): Boolean = when (val pick = picks[index]) {
            is RowPick.All -> true
            is RowPick.Senses -> senseIndex in pick.indices
            null -> false
        }

        fun summary(): PickSummary {
            var total = 0
            var manual = 0
            val counted = HashSet<Int>()
            for ((idx, pick) in picks) {
                if (idx in counted) continue
                counted.add(idx)
                companions.twins[idx]?.let { counted.addAll(it) }
                val n = when (pick) {
                    is RowPick.All -> 1
                    is RowPick.Senses -> pick.indices.size
                }
                if (n <= 0) continue
                total += n
                if (idx !in autoPickedHanja) manual += n
            }
            val hanjaLabels = autoPickedHanja.mapNotNull { idx ->
                hanjaInfo.getOrNull(idx)?.variants?.joinToString("/")?.takeIf { it.isNotEmpty() }
            }
            val pickedDicts = picks.keys.mapTo(HashSet()) { glossaries[it].dictName }
            val usesNe = companions.preferredCompanions.any { (base, preferred) ->
                base in pickedDicts && preferred.any { it in pickedDicts }
            }
            return PickSummary(
                totalPicked = total,
                manualPicked = manual,
                autoHanjaCount = autoPickedHanja.size,
                autoHanjaLabels = hanjaLabels,
                usesNoExamplesCompanion = usesNe,
            )
        }

        fun clear(): PickSession = copy(
            picks = emptyMap(),
            autoPickedHanja = emptySet(),
            manualHanjaOverrides = emptySet(),
        )

        fun toggleRow(index: Int): PickSession {
            if (index !in glossaries.indices) return this
            val isHanja = hanjaInfo.getOrNull(index)?.isHanjaDict == true
            val nextPicks = picks.toMutableMap()
            if (nextPicks[index] is RowPick.All) nextPicks.remove(index)
            else nextPicks[index] = RowPick.All
            mirrorToCompanions(index, nextPicks)

            val nextAuto = autoPickedHanja.toMutableSet()
            val nextManualHanja = manualHanjaOverrides.toMutableSet()
            if (isHanja) {
                nextAuto.remove(index)
                nextManualHanja.add(index)
            } else {
                resyncAutoHanja(nextPicks, nextAuto, nextManualHanja)
            }
            if (nextPicks.isEmpty()) {
                return clear()
            }
            return copy(picks = nextPicks, autoPickedHanja = nextAuto, manualHanjaOverrides = nextManualHanja)
        }

        fun toggleSense(index: Int, senseIndex: Int): PickSession {
            if (index !in glossaries.indices) return this
            val analysis = analyses.getOrNull(index) ?: return toggleRow(index)
            val senseCount = analysis.count
            if (senseIndex !in 0 until senseCount) return this

            val nextPicks = picks.toMutableMap()
            when (val current = nextPicks[index]) {
                is RowPick.All -> {
                    val remaining = (0 until senseCount).filterTo(LinkedHashSet()) { it != senseIndex }
                    if (remaining.isNotEmpty()) nextPicks[index] = RowPick.Senses(remaining)
                    else nextPicks.remove(index)
                }
                is RowPick.Senses -> {
                    val updated = current.indices.toMutableSet()
                    if (senseIndex in updated) {
                        updated.remove(senseIndex)
                        if (updated.isEmpty()) nextPicks.remove(index)
                        else nextPicks[index] = RowPick.Senses(updated)
                    } else {
                        updated.add(senseIndex)
                        if (updated.size >= senseCount) nextPicks[index] = RowPick.All
                        else nextPicks[index] = RowPick.Senses(updated)
                    }
                }
                null -> nextPicks[index] = RowPick.Senses(setOf(senseIndex))
            }
            mirrorToCompanions(index, nextPicks)

            val nextAuto = autoPickedHanja.toMutableSet()
            val nextManualHanja = manualHanjaOverrides.toMutableSet()
            resyncAutoHanja(nextPicks, nextAuto, nextManualHanja)
            if (nextPicks.isEmpty()) {
                return clear()
            }
            return copy(picks = nextPicks, autoPickedHanja = nextAuto, manualHanjaOverrides = nextManualHanja)
        }

        private fun mirrorToCompanions(sourceIndex: Int, nextPicks: MutableMap<Int, RowPick>) {
            val twins = companions.twins[sourceIndex] ?: return
            val pick = nextPicks[sourceIndex]
            val sourceCount = analyses.getOrNull(sourceIndex)?.count ?: 0
            for (twinIdx in twins) {
                when (pick) {
                    null -> nextPicks.remove(twinIdx)
                    is RowPick.All -> nextPicks[twinIdx] = RowPick.All
                    is RowPick.Senses -> {
                        val twinCount = analyses.getOrNull(twinIdx)?.count ?: 0
                        if (twinCount == sourceCount && sourceCount > 0) {
                            nextPicks[twinIdx] = RowPick.Senses(pick.indices.toSet())
                        } else {
                            nextPicks[twinIdx] = RowPick.All
                        }
                    }
                }
            }
        }

        private fun resyncAutoHanja(
            nextPicks: MutableMap<Int, RowPick>,
            nextAuto: MutableSet<Int>,
            manualOverrides: Set<Int>,
        ) {
            for (rowIdx in nextAuto) nextPicks.remove(rowIdx)
            nextAuto.clear()
            val pickedSources = nextPicks.keys.filter { idx ->
                hanjaInfo.getOrNull(idx)?.isHanjaDict != true
            }
            if (pickedSources.isEmpty()) return
            for (matchedIdx in matchHanjaGlossaries(glossaries, pickedSources, hanjaInfo)) {
                if (matchedIdx !in manualOverrides && matchedIdx !in nextPicks) {
                    nextPicks[matchedIdx] = RowPick.All
                    nextAuto.add(matchedIdx)
                }
            }
        }

        companion object {
            fun create(glossaries: List<GlossaryEntry>): PickSession = PickSession(
                glossaries = glossaries,
                analyses = glossaries.map { analyzeGlossarySenses(it.glossary) },
                hanjaInfo = glossaries.map { extractRowHanjaInfo(it.glossary) },
                companions = analyzeCompanionGlossaries(glossaries),
            )
        }
    }

    // -------------------------------------------------------------------------
    // Mining projection
    // -------------------------------------------------------------------------

    data class ProjectedMiningResult(
        val result: LookupResult,
        val pickedDictionaries: List<String>,
        /** Full-version dictionary names whose no-examples companion is also picked (suppressed in general `{glossary}` markers to avoid double-export). */
        val suppressedCompanionDictionaries: Set<String> = emptySet(),
        /** Maps prioritized no-examples companion dictName → its with-examples base dictName for category inheritance. */
        val companionCategoryFallback: Map<String, String> = emptyMap(),
    )

    fun projectForMining(
        baseResult: LookupResult,
        session: PickSession,
        mergedFrequencies: List<FrequencyEntry>? = null,
        mergedPitches: List<PitchEntry>? = null,
    ): ProjectedMiningResult {
        if (!session.hasPicks) {
            return ProjectedMiningResult(result = baseResult, pickedDictionaries = emptyList())
        }
        val glossaries = session.glossaries
        val pickedDictionaries = mutableListOf<String>()
        val pickedDictSet = LinkedHashSet<String>()
        for (idx in glossaries.indices) {
            if (idx in session.picks) {
                val dictName = glossaries[idx].dictName
                if (pickedDictSet.add(dictName)) {
                    pickedDictionaries.add(dictName)
                }
            }
        }
        if (pickedDictionaries.isEmpty()) {
            return ProjectedMiningResult(result = baseResult, pickedDictionaries = emptyList())
        }

        val projectedGlossaries = mutableListOf<GlossaryEntry>()
        glossaries.forEachIndexed { idx, entry ->
            if (entry.dictName !in pickedDictSet) {
                projectedGlossaries.add(entry)
            } else {
                when (val pick = session.picks[idx]) {
                    is RowPick.All -> projectedGlossaries.add(entry)
                    is RowPick.Senses -> if (pick.indices.isNotEmpty()) {
                        projectedGlossaries.add(
                            entry.copy(glossary = pruneGlossaryBySenses(entry.glossary, pick.indices)),
                        )
                    }
                    null -> Unit
                }
            }
        }

        val orderedPicked = orderPickedDictionaries(pickedDictionaries, session.companions.preferredCompanions)
        val suppressed = HashSet<String>()
        val categoryFallback = HashMap<String, String>()
        for ((baseDict, preferredSet) in session.companions.preferredCompanions) {
            if (baseDict in pickedDictSet) {
                val activePreferred = preferredSet.firstOrNull { it in pickedDictSet }
                if (activePreferred != null) {
                    suppressed.add(baseDict)
                    categoryFallback[activePreferred] = baseDict
                }
            }
        }

        val projectedTerm = baseResult.term.copy(
            glossaries = projectedGlossaries.toTypedArray(),
            frequencies = mergedFrequencies?.toTypedArray() ?: baseResult.term.frequencies,
            pitches = mergedPitches?.toTypedArray() ?: baseResult.term.pitches,
        )
        return ProjectedMiningResult(
            result = baseResult.copy(term = projectedTerm),
            pickedDictionaries = orderedPicked,
            suppressedCompanionDictionaries = suppressed,
            companionCategoryFallback = categoryFallback,
        )
    }
}
