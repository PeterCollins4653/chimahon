package chimahon.novel.data.epub

import org.jsoup.Jsoup
import org.jsoup.parser.Parser

class TocParser {

    fun parse(tocContent: String, manifest: EpubManifest, tocDir: String = ""): List<TocEntry> {
        val doc = Jsoup.parse(tocContent, "", Parser.xmlParser())
        val elements = doc.select("*")

        return if (elements.any { it.tagName().endsWith("navMap", ignoreCase = true) }) {
            parseNcx(elements, tocDir)
        } else {
            parseXhtmlNav(elements, tocDir)
        }
    }

    private fun percentDecodePath(raw: String): String {
        if (!raw.contains('%')) return raw
        val out = java.io.ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '%' && i + 2 < raw.length) {
                val hi = Character.digit(raw[i + 1], 16)
                val lo = Character.digit(raw[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val bytes = c.toString().toByteArray(Charsets.UTF_8)
            out.write(bytes)
            i++
        }
        return out.toString("UTF-8")
    }

    private fun resolveHref(rawHref: String, tocDir: String): String {
        val trimmed = rawHref.trim()
        if (trimmed.isEmpty()) return ""
        val hashIdx = trimmed.indexOf('#')
        val rawPath = if (hashIdx >= 0) trimmed.substring(0, hashIdx) else trimmed
        val rawFragment = if (hashIdx >= 0) trimmed.substring(hashIdx + 1) else ""
        val decodedPath = percentDecodePath(rawPath).replace('\\', '/')
        val decodedFragment = percentDecodePath(rawFragment)

        val normalizedPath = if (decodedPath.isEmpty()) {
            ""
        } else {
            val combined = if (tocDir.isNotEmpty() && !decodedPath.startsWith("/")) {
                "$tocDir$decodedPath"
            } else {
                decodedPath
            }
            val stack = ArrayDeque<String>()
            for (seg in combined.split('/')) {
                when {
                    seg.isEmpty() || seg == "." -> {}
                    seg == ".." -> if (stack.isNotEmpty()) stack.removeLast()
                    else -> stack.addLast(seg)
                }
            }
            stack.joinToString("/")
        }

        return if (decodedFragment.isNotEmpty()) {
            "$normalizedPath#$decodedFragment"
        } else {
            normalizedPath
        }
    }

    private fun parseNcx(elements: org.jsoup.select.Elements, tocDir: String): List<TocEntry> {
        val navMap = elements.firstOrNull { it.tagName().endsWith("navMap", ignoreCase = true) } ?: return emptyList()
        return parseNavPoints(navMap, tocDir)
    }

    private fun parseNavPoints(parent: org.jsoup.nodes.Element, tocDir: String): List<TocEntry> {
        val entries = mutableListOf<TocEntry>()

        parent.children().filter { it.tagName().endsWith("navPoint", ignoreCase = true) }.forEach { point ->
            val id = point.attr("id").ifBlank { java.util.UUID.randomUUID().toString() }
            val labelNode = point.children().firstOrNull { it.tagName().endsWith("navLabel", ignoreCase = true) }
            val textNode = labelNode?.children()?.firstOrNull { it.tagName().endsWith("text", ignoreCase = true) }
            val label = textNode?.text() ?: labelNode?.text() ?: "Unknown"

            val contentNode = point.children().firstOrNull { it.tagName().endsWith("content", ignoreCase = true) }
            val href = contentNode?.attr("src") ?: ""
            val resolvedHref = resolveHref(href, tocDir)
            val children = parseNavPoints(point, tocDir)

            entries.add(
                TocEntry(
                    id = id,
                    label = label,
                    href = resolvedHref,
                    children = children
                )
            )
        }

        return entries
    }

    private fun parseXhtmlNav(elements: org.jsoup.select.Elements, tocDir: String): List<TocEntry> {
        val nav = findTocNav(elements) ?: return emptyList()
        val ol = nav.children().firstOrNull { it.tagName().endsWith("ol", ignoreCase = true) } ?: return emptyList()
        return parseOl(ol, tocDir)
    }

    private fun findTocNav(elements: org.jsoup.select.Elements): org.jsoup.nodes.Element? {
        return elements.firstOrNull { nav ->
            nav.tagName().endsWith("nav", ignoreCase = true) &&
            (nav.attr("epub:type").contains("toc") || nav.attr("type").contains("toc"))
        }
    }

    private fun parseOl(ol: org.jsoup.nodes.Element, tocDir: String): List<TocEntry> {
        val entries = mutableListOf<TocEntry>()

        ol.children().filter { it.tagName().endsWith("li", ignoreCase = true) }.forEach { li ->
            val a = li.children().firstOrNull { it.tagName().endsWith("a", ignoreCase = true) }
            if (a != null) {
                val label = a.text().ifBlank { "Unknown" }
                val href = a.attr("href")
                val resolvedHref = resolveHref(href, tocDir)
                val nestedOl = li.children().firstOrNull { it.tagName().endsWith("ol", ignoreCase = true) }
                val children = if (nestedOl != null) parseOl(nestedOl, tocDir) else emptyList()

                entries.add(
                    TocEntry(
                        id = java.util.UUID.randomUUID().toString(),
                        label = label,
                        href = resolvedHref,
                        children = children
                    )
                )
            }
        }

        return entries
    }

    fun parseToc(tocId: String?, manifest: EpubManifest, extractor: EpubExtractorBase, contentDir: String): List<TocEntry> {
        val resolvedTocId = tocId ?: manifest.items.entries.find { it.value.properties?.contains("nav") == true }?.key
            ?: return emptyList()

        val tocItem = manifest.items[resolvedTocId] ?: return emptyList()
        val tocPath = if (contentDir.isNotEmpty()) "$contentDir${tocItem.href}" else tocItem.href
        val tocDir = if (tocPath.contains('/')) tocPath.substringBeforeLast('/') + "/" else ""

        val tocContent = extractor.getFileContent(tocPath) ?: return emptyList()

        return parse(tocContent, manifest, tocDir)
    }
}