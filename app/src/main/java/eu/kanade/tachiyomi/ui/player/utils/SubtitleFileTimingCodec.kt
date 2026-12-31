package eu.kanade.tachiyomi.ui.player.utils

import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale

enum class SubtitleFileFormat(val extension: String) {
    SRT("srt"),
    VTT("vtt"),
    ASS("ass"),
}

private val SRT_OR_VTT_TIMING_REGEX = Regex(
    """^(\s*)((?:\d{1,3}:)?\d{1,2}:\d{2}[.,]\d{1,3})(\s*-->\s*)((?:\d{1,3}:)?\d{1,2}:\d{2}[.,]\d{1,3})(.*)$""",
)

private val ASS_TIMESTAMP_REGEX = Regex("""^(\d{1,2}):(\d{2}):(\d{2})[.:](\d{1,3})$""")

/** Decodes raw subtitle bytes, honoring UTF-8 / UTF-16 BOMs and stripping any leading BOM character. */
fun decodeSubtitleBytes(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    val decoded = when {
        bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte() -> String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        bytes.size >= 2 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xFE.toByte() -> String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
        bytes.size >= 2 &&
            bytes[0] == 0xFE.toByte() &&
            bytes[1] == 0xFF.toByte() -> String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
        else -> String(bytes, Charset.forName("UTF-8"))
    }
    return decoded.removePrefix("\uFEFF")
}

/** Detects subtitle format from content markers and optional file extension hint. */
fun detectSubtitleFileFormat(text: String, extensionHint: String? = null): SubtitleFileFormat {
    val trimmed = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
    if (trimmed.startsWith("WEBVTT", ignoreCase = true)) {
        return SubtitleFileFormat.VTT
    }
    if (
        trimmed.startsWith("[Script Info]", ignoreCase = true) ||
        text.contains("\n[Events]", ignoreCase = true) ||
        text.contains("\r\n[Events]", ignoreCase = true) ||
        trimmed.startsWith("[Events]", ignoreCase = true) ||
        text.lineSequence().any { it.trimStart().startsWith("Dialogue:", ignoreCase = true) }
    ) {
        return SubtitleFileFormat.ASS
    }
    return when (extensionHint?.trim()?.lowercase(Locale.ROOT)) {
        "vtt" -> SubtitleFileFormat.VTT
        "ass", "ssa" -> SubtitleFileFormat.ASS
        else -> SubtitleFileFormat.SRT
    }
}

/** Extracts cue start/end timings (ms) from SRT, WebVTT, or ASS/SSA text. */
fun parseSubtitleTimingCues(text: String, extensionHint: String? = null): List<TimingCue> {
    if (text.isBlank()) return emptyList()
    return when (detectSubtitleFileFormat(text, extensionHint)) {
        SubtitleFileFormat.ASS -> parseAssTimingCues(text)
        SubtitleFileFormat.SRT, SubtitleFileFormat.VTT -> parseSrtOrVttTimingCues(text)
    }
}

/**
 * Rewrites ONLY cue timestamp tokens in [text] according to [segments], preserving all ASS
 * headers/styles/override tags, VTT settings, and text lines verbatim.
 */
fun rewriteSubtitleTimings(
    text: String,
    segments: List<AlignmentSegment>,
    extensionHint: String? = null,
): String {
    if (text.isEmpty() || segments.isEmpty()) return text
    val format = detectSubtitleFileFormat(text, extensionHint)
    return when (format) {
        SubtitleFileFormat.ASS -> rewriteAssTimings(text, segments)
        SubtitleFileFormat.SRT -> rewriteSrtOrVttTimings(text, segments, isVtt = false)
        SubtitleFileFormat.VTT -> rewriteSrtOrVttTimings(text, segments, isVtt = true)
    }
}

private fun parseSrtOrVttTimingCues(text: String): List<TimingCue> {
    val cues = mutableListOf<TimingCue>()
    for (rawLine in text.lineSequence()) {
        val line = rawLine.trimEnd('\r')
        if (!line.contains("-->")) continue
        val match = SRT_OR_VTT_TIMING_REGEX.matchEntire(line) ?: continue
        val startMs = parseSrtOrVttTimestamp(match.groupValues[2]) ?: continue
        val endMs = parseSrtOrVttTimestamp(match.groupValues[4]) ?: continue
        if (endMs > startMs) {
            cues.add(TimingCue(startMs = startMs, endMs = endMs))
        }
    }
    return cues
}

private fun rewriteSrtOrVttTimings(
    text: String,
    segments: List<AlignmentSegment>,
    isVtt: Boolean,
): String {
    val lineSeparator = if (text.contains("\r\n")) "\r\n" else "\n"
    val lines = text.split("\n")
    val out = StringBuilder(text.length + 64)

    for (index in lines.indices) {
        val rawLine = lines[index].trimEnd('\r')
        val rewritten = if (rawLine.contains("-->")) {
            val match = SRT_OR_VTT_TIMING_REGEX.matchEntire(rawLine)
            if (match != null) {
                val startMs = parseSrtOrVttTimestamp(match.groupValues[2])
                val endMs = parseSrtOrVttTimestamp(match.groupValues[4])
                if (startMs != null && endMs != null) {
                    val shifted = shiftCueTiming(startMs, endMs, segments)
                    val formattedStart = if (isVtt) {
                        formatVttTimestamp(shifted.startMs)
                    } else {
                        formatSrtTimestamp(shifted.startMs)
                    }
                    val formattedEnd = if (isVtt) {
                        formatVttTimestamp(shifted.endMs)
                    } else {
                        formatSrtTimestamp(shifted.endMs)
                    }
                    "${match.groupValues[1]}$formattedStart${match.groupValues[3]}$formattedEnd${match.groupValues[5]}"
                } else {
                    rawLine
                }
            } else {
                rawLine
            }
        } else {
            rawLine
        }
        out.append(rewritten)
        if (index < lines.lastIndex) {
            out.append(lineSeparator)
        }
    }
    return out.toString()
}

private fun parseAssTimingCues(text: String): List<TimingCue> {
    val cues = mutableListOf<TimingCue>()
    var inEvents = false
    var startCol = 1
    var endCol = 2

    for (rawLine in text.lineSequence()) {
        val line = rawLine.trimEnd('\r')
        val trimmed = line.trim()
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            inEvents = trimmed.equals("[Events]", ignoreCase = true)
            continue
        }
        if (inEvents && trimmed.startsWith("Format:", ignoreCase = true)) {
            val cols = trimmed.substringAfter(':').split(',').map { it.trim().lowercase(Locale.ROOT) }
            val sIdx = cols.indexOf("start")
            val eIdx = cols.indexOf("end")
            if (sIdx >= 0 && eIdx >= 0) {
                startCol = sIdx
                endCol = eIdx
            }
            continue
        }
        if (!trimmed.startsWith("Dialogue:", ignoreCase = true)) continue
        val payload = trimmed.substringAfter(':')
        val neededFields = maxOf(startCol, endCol) + 2
        val fields = payload.split(',', limit = neededFields)
        if (fields.size <= maxOf(startCol, endCol)) continue
        val startMs = parseAssTimestamp(fields[startCol].trim()) ?: continue
        val endMs = parseAssTimestamp(fields[endCol].trim()) ?: continue
        if (endMs > startMs) {
            cues.add(TimingCue(startMs = startMs, endMs = endMs))
        }
    }
    return cues
}

private fun rewriteAssTimings(text: String, segments: List<AlignmentSegment>): String {
    val lineSeparator = if (text.contains("\r\n")) "\r\n" else "\n"
    val lines = text.split("\n")
    val out = StringBuilder(text.length + 64)

    var inEvents = false
    var startCol = 1
    var endCol = 2

    for (index in lines.indices) {
        val rawLine = lines[index].trimEnd('\r')
        val trimmed = rawLine.trim()
        var rewritten = rawLine

        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            inEvents = trimmed.equals("[Events]", ignoreCase = true)
        } else if (inEvents && trimmed.startsWith("Format:", ignoreCase = true)) {
            val cols = trimmed.substringAfter(':').split(',').map { it.trim().lowercase(Locale.ROOT) }
            val sIdx = cols.indexOf("start")
            val eIdx = cols.indexOf("end")
            if (sIdx >= 0 && eIdx >= 0) {
                startCol = sIdx
                endCol = eIdx
            }
        } else if (trimmed.startsWith("Dialogue:", ignoreCase = true)) {
            val colonIdx = rawLine.indexOf(':')
            if (colonIdx >= 0) {
                val prefix = rawLine.substring(0, colonIdx + 1)
                val payload = rawLine.substring(colonIdx + 1)
                val neededFields = maxOf(startCol, endCol) + 2
                val fields = payload.split(',', limit = neededFields).toMutableList()
                if (fields.size > maxOf(startCol, endCol)) {
                    val startMs = parseAssTimestamp(fields[startCol].trim())
                    val endMs = parseAssTimestamp(fields[endCol].trim())
                    if (startMs != null && endMs != null) {
                        val shifted = shiftCueTiming(startMs, endMs, segments)
                        fields[startCol] = formatAssTimestamp(shifted.startMs)
                        fields[endCol] = formatAssTimestamp(shifted.endMs)
                        rewritten = prefix + fields.joinToString(",")
                    }
                }
            }
        }

        out.append(rewritten)
        if (index < lines.lastIndex) {
            out.append(lineSeparator)
        }
    }
    return out.toString()
}

internal fun parseSrtOrVttTimestamp(raw: String): Long? {
    val trimmed = raw.trim()
    val sepIdx = maxOf(trimmed.lastIndexOf(','), trimmed.lastIndexOf('.'))
    if (sepIdx <= 0 || sepIdx >= trimmed.lastIndex) return null
    val timePart = trimmed.substring(0, sepIdx)
    val fracRaw = trimmed.substring(sepIdx + 1)
    if (fracRaw.isEmpty() || fracRaw.length > 3 || !fracRaw.all { it.isDigit() }) return null
    val millis = when (fracRaw.length) {
        1 -> fracRaw.toLong() * 100L
        2 -> fracRaw.toLong() * 10L
        else -> fracRaw.toLong()
    }

    val parts = timePart.split(':')
    val hours: Long
    val minutes: Long
    val seconds: Long
    when (parts.size) {
        2 -> {
            hours = 0L
            minutes = parts[0].toLongOrNull() ?: return null
            seconds = parts[1].toLongOrNull() ?: return null
        }
        3 -> {
            hours = parts[0].toLongOrNull() ?: return null
            minutes = parts[1].toLongOrNull() ?: return null
            seconds = parts[2].toLongOrNull() ?: return null
        }
        else -> return null
    }
    if (hours < 0L || minutes < 0L || seconds < 0L) return null
    return ((hours * 3600L) + (minutes * 60L) + seconds) * 1000L + millis
}

internal fun parseAssTimestamp(raw: String): Long? {
    val match = ASS_TIMESTAMP_REGEX.matchEntire(raw.trim()) ?: return null
    val hours = match.groupValues[1].toLongOrNull() ?: return null
    val minutes = match.groupValues[2].toLongOrNull() ?: return null
    val seconds = match.groupValues[3].toLongOrNull() ?: return null
    val fracRaw = match.groupValues[4]
    val millis = when (fracRaw.length) {
        1 -> fracRaw.toLong() * 100L
        2 -> fracRaw.toLong() * 10L
        else -> fracRaw.toLong()
    }
    return ((hours * 3600L) + (minutes * 60L) + seconds) * 1000L + millis
}

internal fun formatSrtTimestamp(ms: Long): String {
    val clamped = ms.coerceAtLeast(0L)
    val hours = clamped / 3_600_000L
    val minutes = (clamped % 3_600_000L) / 60_000L
    val seconds = (clamped % 60_000L) / 1_000L
    val millis = clamped % 1_000L
    return String.format(Locale.ROOT, "%02d:%02d:%02d,%03d", hours, minutes, seconds, millis)
}

internal fun formatVttTimestamp(ms: Long): String {
    val clamped = ms.coerceAtLeast(0L)
    val hours = clamped / 3_600_000L
    val minutes = (clamped % 3_600_000L) / 60_000L
    val seconds = (clamped % 60_000L) / 1_000L
    val millis = clamped % 1_000L
    return String.format(Locale.ROOT, "%02d:%02d:%02d.%03d", hours, minutes, seconds, millis)
}

internal fun formatAssTimestamp(ms: Long): String {
    val clamped = ms.coerceAtLeast(0L)
    val totalCentis = (clamped + 5L) / 10L
    val hours = totalCentis / 360_000L
    val minutes = (totalCentis % 360_000L) / 6_000L
    val seconds = (totalCentis % 6_000L) / 100L
    val centis = totalCentis % 100L
    return String.format(Locale.ROOT, "%d:%02d:%02d.%02d", hours, minutes, seconds, centis)
}

/** Formats a signed millisecond offset (e.g. `+1,240 ms`, `-320 ms`, `0 ms`). */
fun formatSignedOffsetMs(offsetMs: Long): String {
    val sign = when {
        offsetMs > 0L -> "+"
        offsetMs < 0L -> "-"
        else -> ""
    }
    val formatted = String.format(Locale.ROOT, "%,d", kotlin.math.abs(offsetMs))
    return "$sign$formatted ms"
}

/** Formats a millisecond timestamp as `MM:SS` or `H:MM:SS` for segment display. */
fun formatSyncTimelineMs(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L)) / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
    }
}
