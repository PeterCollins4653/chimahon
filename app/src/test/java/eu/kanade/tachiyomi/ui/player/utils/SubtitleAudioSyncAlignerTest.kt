package eu.kanade.tachiyomi.ui.player.utils

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

class SubtitleAudioSyncAlignerTest {

    private fun generateDialogueCues(): List<TimingCue> {
        // Asymmetric, realistic dialogue rhythm across ~5 minutes so lag peaks are unique
        val durations = listOf(
            2400L, 1600L, 3800L, 1200L, 2900L, 4500L, 1500L, 2100L,
            3300L, 1800L, 2700L, 4100L, 1300L, 3600L, 2200L, 1900L,
            4800L, 1400L, 2600L, 3100L, 1700L, 3900L, 2500L, 1100L,
        )
        val gaps = listOf(
            900L, 2800L, 600L, 4200L, 1400L, 800L, 3500L, 1100L,
            5000L, 700L, 2100L, 1300L, 3900L, 900L, 2400L, 600L,
            4600L, 1200L, 1900L, 700L, 3200L, 1500L, 800L, 2700L,
        )
        val cues = ArrayList<TimingCue>()
        var t = 15_000L
        for (rep in 0 until 3) {
            for (i in durations.indices) {
                val dur = durations[(i + rep * 5) % durations.size]
                val gap = gaps[(i + rep * 7) % gaps.size]
                cues.add(TimingCue(t, t + dur))
                t += dur + gap
            }
        }
        return cues
    }

    private fun synthesizeSpeechFrames(
        cues: List<TimingCue>,
        trueOffsetMs: Long,
        windowStartMs: Long,
        windowEndMs: Long,
    ): List<SpeechProbabilityFrame> {
        val frames = ArrayList<SpeechProbabilityFrame>()
        var t = windowStartMs.toDouble()
        while (t < windowEndMs) {
            val mid = t + 16.0
            val inSpeech = cues.any { cue ->
                val shiftedStart = cue.startMs + trueOffsetMs
                val shiftedEnd = cue.endMs + trueOffsetMs
                mid >= shiftedStart && mid < shiftedEnd
            }
            val prob = if (inSpeech) 0.92 else 0.04
            frames.add(SpeechProbabilityFrame(t, prob))
            t += 32.0
        }
        return frames
    }

    @Test
    fun `detects constant positive and negative offsets within Tier 1 search`() {
        val cues = generateDialogueCues()
        for (trueOffset in listOf(3_240L, -4_560L)) {
            val frames = synthesizeSpeechFrames(cues, trueOffset, 60_000L, 150_000L)
            val eval = SubtitleAudioSyncAligner.alignSubtitlesToSpeechProbabilities(cues, frames)
            assertTrue(eval.ready, "Expected ready evaluation for offset $trueOffset")
            assertTrue(eval.metrics.isUniqueMatch, "Expected unique match for offset $trueOffset")
            assertTrue(
                abs(eval.result.offsetMs - trueOffset) <= 40L,
                "Expected offset ~$trueOffset, got ${eval.result.offsetMs}",
            )
            assertTrue(eval.result.confidence > 0.6)
            assertFalse(eval.result.usedSplits)
        }
    }

    @Test
    fun `falls back to Tier 2 wide search for offsets beyond 60 seconds`() {
        val cues = generateDialogueCues()
        val trueOffset = 95_000L
        val frames = synthesizeSpeechFrames(cues, trueOffset, 120_000L, 210_000L)
        val eval = SubtitleAudioSyncAligner.alignSubtitlesToSpeechProbabilities(cues, frames)
        assertTrue(eval.ready)
        assertTrue(eval.metrics.isUniqueMatch, "Tier 2 should lock onto +95s offset")
        assertTrue(
            abs(eval.result.offsetMs - trueOffset) <= 40L,
            "Expected ~$trueOffset, got ${eval.result.offsetMs}",
        )
    }

    @Test
    fun `returns not ready when speech duration is below minimum`() {
        val cues = generateDialogueCues()
        val frames = (0 until 200).map { i ->
            SpeechProbabilityFrame(i * 32.0, if (i in 10..40) 0.9 else 0.02)
        }
        val eval = SubtitleAudioSyncAligner.alignSubtitlesToSpeechProbabilities(cues, frames)
        assertFalse(eval.ready)
        assertFalse(eval.metrics.isUniqueMatch)
        assertEquals(0.0, eval.result.confidence)
    }

    @Test
    fun `rejects flat music or constant high probability without dialogue pauses`() {
        val cues = generateDialogueCues()
        val frames = (0 until 2_000).map { i ->
            SpeechProbabilityFrame(30_000.0 + i * 32.0, 0.85)
        }
        val eval = SubtitleAudioSyncAligner.alignSubtitlesToSpeechProbabilities(cues, frames)
        assertFalse(eval.metrics.isUniqueMatch)
        assertEquals(0.0, eval.result.confidence)
    }

    @Test
    fun `speechProbabilitiesToCues bridges short dips and drops tiny blips`() {
        val frames = ArrayList<SpeechProbabilityFrame>()
        // 100 ms blip (should be dropped)
        for (i in 0 until 3) frames.add(SpeechProbabilityFrame(i * 32.0, 0.9))
        for (i in 3 until 20) frames.add(SpeechProbabilityFrame(i * 32.0, 0.05))
        // 400 ms speech + 64 ms dip + 400 ms speech (should merge into one cue)
        for (i in 20 until 33) frames.add(SpeechProbabilityFrame(i * 32.0, 0.9))
        for (i in 33 until 35) frames.add(SpeechProbabilityFrame(i * 32.0, 0.1))
        for (i in 35 until 48) frames.add(SpeechProbabilityFrame(i * 32.0, 0.9))
        frames.add(SpeechProbabilityFrame(48 * 32.0, 0.05))

        val cues = SubtitleAudioSyncAligner.speechProbabilitiesToCues(frames)
        assertEquals(1, cues.size)
        assertEquals(20 * 32L, cues[0].startMs)
        assertEquals(48 * 32L, cues[0].endMs)
    }
}
