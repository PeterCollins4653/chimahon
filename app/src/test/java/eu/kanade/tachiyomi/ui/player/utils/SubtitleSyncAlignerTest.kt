package eu.kanade.tachiyomi.ui.player.utils

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToLong

class SubtitleSyncAlignerTest {

    private data class SplitSpec(
        val index: Int,
        val extraOffsetMs: Long,
    )

    private fun makeEpisodeCues(
        count: Int,
        startOffsetMs: Long = 0L,
        seed: Long = 42L,
        jitterMs: Long = 0L,
        splitAt: List<SplitSpec> = emptyList(),
    ): List<TimingCue> {
        var state = seed and 0xFFFF_FFFFL
        fun nextRand(): Double {
            state = (state * 1664525L + 1013904223L) and 0xFFFF_FFFFL
            return state.toDouble() / 0xFFFF_FFFFL.toDouble()
        }

        val cues = ArrayList<TimingCue>(count)
        var t = 5_000L
        for (i in 0 until count) {
            val gap = 800L + floor(nextRand() * 4_500.0).toLong()
            val duration = 1_200L + floor(nextRand() * 2_400.0).toLong()
            t += gap

            var shift = startOffsetMs
            for (split in splitAt) {
                if (i >= split.index) shift += split.extraOffsetMs
            }
            val jitter = if (jitterMs > 0L) ((nextRand() * 2.0 - 1.0) * jitterMs).roundToLong() else 0L

            cues.add(
                TimingCue(
                    startMs = t + shift + jitter,
                    endMs = t + duration + shift + jitter,
                ),
            )
            t += duration
        }
        return cues
    }

    @Test
    fun recoversPositiveConstantOffsetWith20msPrecision() {
        val primary = makeEpisodeCues(80, startOffsetMs = 0L)
        val reference = makeEpisodeCues(80, startOffsetMs = 6_440L)

        val result = alignSubtitles(primary, reference)

        assertFalse(result.usedSplits)
        assertEquals(1, result.segments.size)
        assertTrue(abs(result.offsetMs - 6_440L) <= 20L, "Expected ~6440ms, got ${result.offsetMs}")
        assertTrue(result.confidence > 0.95, "Expected confidence > 0.95, got ${result.confidence}")
    }

    @Test
    fun recoversNegativeConstantOffset() {
        val primary = makeEpisodeCues(80, startOffsetMs = 12_360L)
        val reference = makeEpisodeCues(80, startOffsetMs = 0L)

        val result = alignSubtitles(primary, reference)

        assertFalse(result.usedSplits)
        assertEquals(1, result.segments.size)
        assertTrue(abs(result.offsetMs - (-12_360L)) <= 20L, "Expected ~-12360ms, got ${result.offsetMs}")
        assertTrue(result.confidence > 0.95)
    }

    @Test
    fun recoversLargeRecapOffsets() {
        val primary = makeEpisodeCues(120, startOffsetMs = 0L)
        val reference = makeEpisodeCues(120, startOffsetMs = 215_000L)

        val result = alignSubtitles(primary, reference)

        assertFalse(result.usedSplits)
        assertTrue(abs(result.offsetMs - 215_000L) <= 40L, "Expected ~215000ms, got ${result.offsetMs}")
        assertTrue(result.confidence > 0.9)
    }

    @Test
    fun keepsZeroOffsetForAlignedNoisyCrossLanguageTracks() {
        val primary = makeEpisodeCues(100, startOffsetMs = 0L, jitterMs = 80L)
        val reference = makeEpisodeCues(100, startOffsetMs = 0L, jitterMs = 80L)

        val result = alignSubtitles(primary, reference)

        assertFalse(result.usedSplits)
        assertEquals(1, result.segments.size)
        assertTrue(abs(result.offsetMs) <= 60L, "Expected ~0ms, got ${result.offsetMs}")
        assertTrue(result.confidence > 0.8)
    }

    @Test
    fun detectsMidEpisodeSplitAndAlignsBothHalves() {
        val primary = makeEpisodeCues(160, startOffsetMs = 0L)
        val reference = makeEpisodeCues(
            160,
            startOffsetMs = 3_200L,
            splitAt = listOf(SplitSpec(index = 80, extraOffsetMs = 5_540L)),
        )

        val result = alignSubtitles(primary, reference)

        assertTrue(result.usedSplits)
        assertEquals(2, result.segments.size)
        assertTrue(abs(result.segments[0].offsetMs - 3_200L) <= 40L, "Seg 0: ${result.segments[0].offsetMs}")
        assertTrue(abs(result.segments[1].offsetMs - 8_740L) <= 40L, "Seg 1: ${result.segments[1].offsetMs}")
        assertTrue(result.confidence > 0.9)

        assertTrue(abs(offsetForOriginalTime(result.segments, primary[10].startMs) - 3_200L) <= 40L)
        assertTrue(abs(offsetForOriginalTime(result.segments, primary[140].startMs) - 8_740L) <= 40L)
    }

    @Test
    fun respectsConstantModeWhenSplitExists() {
        val primary = makeEpisodeCues(160, startOffsetMs = 0L)
        val reference = makeEpisodeCues(
            160,
            startOffsetMs = 3_200L,
            splitAt = listOf(SplitSpec(index = 80, extraOffsetMs = 5_540L)),
        )

        val result = alignSubtitles(primary, reference, AlignSubtitlesOptions(mode = AlignmentMode.Constant))

        assertFalse(result.usedSplits)
        assertEquals(1, result.segments.size)
    }

    @Test
    fun handlesPartialReferenceTracks() {
        val primary = makeEpisodeCues(150, startOffsetMs = 0L)
        val fullRef = makeEpisodeCues(150, startOffsetMs = 4_500L)
        val partialRef = fullRef.subList(40, 65)

        val result = alignSubtitles(primary, partialRef)

        assertTrue(abs(result.offsetMs - 4_500L) <= 40L, "Expected ~4500ms, got ${result.offsetMs}")
        assertTrue(result.confidence > 0.5)
    }

    @Test
    fun returnsZeroConfidenceForSparseOrEmptyTracks() {
        val valid = makeEpisodeCues(30)
        assertEquals(0.0, alignSubtitles(emptyList(), valid).confidence)
        assertEquals(0.0, alignSubtitles(valid, emptyList()).confidence)
        assertEquals(0.0, alignSubtitles(valid.take(2), valid).confidence)
    }

    @Test
    fun clampsShiftedCuesToNonNegativeTimestamps() {
        val segments = listOf(
            AlignmentSegment(
                fromOriginalMs = null,
                toOriginalMs = null,
                cueCount = 1,
                offsetMs = -5_000L,
                confidence = 0.9,
            ),
        )
        val shifted = shiftCueTiming(1_000L, 2_500L, segments)
        assertEquals(0L, shifted.startMs)
        assertEquals(1_500L, shifted.endMs)
    }

    @Test
    fun parsesAndRewritesSrtWithPiecewiseSegmentsPreservingText() {
        val srt = buildString {
            appendLine("1")
            appendLine("00:00:05,000 --> 00:00:07,500")
            appendLine("안녕하세요")
            appendLine()
            appendLine("2")
            appendLine("00:25:10,200 --> 00:25:12,700")
            appendLine("두 번째 파트입니다")
        }

        val parsed = parseSubtitleTimingCues(srt, "srt")
        assertEquals(2, parsed.size)
        assertEquals(TimingCue(5_000L, 7_500L), parsed[0])
        assertEquals(TimingCue(1_510_200L, 1_512_700L), parsed[1])

        val segments = listOf(
            AlignmentSegment(null, 600_000L, 1, 1_500L, 0.95),
            AlignmentSegment(600_000L, null, 1, -2_000L, 0.95),
        )
        val rewritten = rewriteSubtitleTimings(srt, segments, "srt")
        assertTrue(rewritten.contains("00:00:06,500 --> 00:00:09,000"))
        assertTrue(rewritten.contains("00:25:08,200 --> 00:25:10,700"))
        assertTrue(rewritten.contains("안녕하세요"))
        assertTrue(rewritten.contains("두 번째 파트입니다"))
    }

    @Test
    fun parsesAndRewritesWebVttPreservingCueSettings() {
        val vtt = buildString {
            appendLine("WEBVTT")
            appendLine()
            appendLine("00:10.500 --> 00:13.000 align:start position:10%")
            appendLine("Hello world")
        }

        val parsed = parseSubtitleTimingCues(vtt, "vtt")
        assertEquals(listOf(TimingCue(10_500L, 13_000L)), parsed)

        val segments = listOf(AlignmentSegment(null, null, 1, 2_000L, 0.95))
        val rewritten = rewriteSubtitleTimings(vtt, segments, "vtt")
        assertTrue(rewritten.startsWith("WEBVTT"))
        assertTrue(rewritten.contains("00:00:12.500 --> 00:00:15.000 align:start position:10%"))
        assertTrue(rewritten.contains("Hello world"))
    }

    @Test
    fun parsesAndRewritesAssLosslesslyPreservingStylesAndCommas() {
        val ass = buildString {
            appendLine("[Script Info]")
            appendLine("Title: Korean Drama")
            appendLine()
            appendLine("[Events]")
            appendLine("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text")
            appendLine("Comment: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Note, keep untouched")
            appendLine("Dialogue: 0,0:01:02.50,0:01:05.00,Default,,0,0,0,,{\\an8}안녕, 잘 지냈어?")
        }

        val parsed = parseSubtitleTimingCues(ass, "ass")
        assertEquals(listOf(TimingCue(62_500L, 65_000L)), parsed)

        val segments = listOf(AlignmentSegment(null, null, 1, 1_250L, 0.95))
        val rewritten = rewriteSubtitleTimings(ass, segments, "ass")
        assertTrue(rewritten.contains("Comment: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Note, keep untouched"))
        assertTrue(rewritten.contains("Dialogue: 0,0:01:03.75,0:01:06.25,Default,,0,0,0,,{\\an8}안녕, 잘 지냈어?"))
    }

    @Test
    fun decodesUtf8BomCleanly() {
        val raw = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "WEBVTT\n".toByteArray(Charsets.UTF_8)
        assertEquals("WEBVTT\n", decodeSubtitleBytes(raw))
        assertEquals(SubtitleFileFormat.VTT, detectSubtitleFileFormat(decodeSubtitleBytes(raw)))
    }
}
