package eu.kanade.tachiyomi.ui.player.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

class AudioSubtitleAlignmentTest {
    private fun dialogue(seed: Int, count: Int = 220): List<CueTime> {
        val random = Random(seed)
        var time = 8_000L
        return List(count) {
            time += random.nextLong(1500, 6500)
            CueTime(time, time + random.nextLong(800, 2800))
        }
    }

    private fun vadFromCues(
        cues: List<CueTime>,
        windowStartMs: Long,
        durationSec: Int = 90,
        offsetMs: Long = 0L,
        seed: Int = 11,
    ): FloatArray {
        val random = Random(seed)
        val frames = durationSec * 1000 / SileroVad.FRAME_MS
        val probs = FloatArray(frames) { random.nextFloat() * 0.12f }
        for (cue in cues) {
            val start = cue.start + offsetMs - windowStartMs
            val end = cue.end + offsetMs - windowStartMs
            val from = (start / SileroVad.FRAME_MS).toInt().coerceAtLeast(0)
            val to = (end / SileroVad.FRAME_MS).toInt().coerceAtMost(frames)
            for (i in from until to) {
                probs[i] = (0.72f + random.nextFloat() * 0.25f).coerceAtMost(0.99f)
            }
        }
        return probs
    }

    @Test
    fun alignsPositiveAndNegativeOffsetsFromVadEnvelope() {
        val cues = dialogue(42)
        val windowStart = 300_000L
        for (offset in listOf(-124_000L, -18_500L, 0L, 12_300L, 142_000L)) {
            val vad = vadFromCues(cues, windowStart, offsetMs = offset)
            val alignment = requireNotNull(AudioSubtitleAligner.align(cues, vad, windowStart)) { "offset=$offset" }
            val mapped = alignment.apply(CueTime(310_000L, 312_000L))
            assertTrue(abs((mapped.start - 310_000L) - offset) <= 64L, "offset=$offset got=${mapped.start - 310_000L}")
        }
    }

    @Test
    fun rejectsSilenceConstantMusicAndUnrelatedSpeech() {
        val cues = dialogue(7)
        val windowStart = 120_000L
        val frames = 90 * 1000 / SileroVad.FRAME_MS
        assertNull(AudioSubtitleAligner.align(cues, FloatArray(frames) { 0.02f }, windowStart))
        assertNull(AudioSubtitleAligner.align(cues, FloatArray(frames) { 0.95f }, windowStart))
        assertNull(AudioSubtitleAligner.align(cues.take(4), vadFromCues(cues, windowStart), windowStart))
        val unrelated = vadFromCues(dialogue(999), windowStart)
        assertNull(AudioSubtitleAligner.align(cues, unrelated, windowStart))
    }

    @Test
    fun honorsCancellationDuringCorrelation() {
        val cues = dialogue(19)
        val vad = vadFromCues(cues, 200_000L)
        var calls = 0
        assertThrows(InterruptedException::class.java) {
            AudioSubtitleAligner.align(cues, vad, 200_000L) {
                if (++calls > 5) throw InterruptedException()
            }
        }
    }

    @Test
    fun sileroVadAssetLoadsAndDetectsFormantSpeechOverSilence() {
        val candidates = listOf(
            File("src/main/assets/vad/silero_vad_16k.bin"),
            File("app/src/main/assets/vad/silero_vad_16k.bin"),
        )
        val asset = requireNotNull(candidates.firstOrNull { it.isFile }) { "silero_vad_16k.bin asset missing" }
        val vad = asset.inputStream().use(SileroVad::load)

        val pcm = ShortArray(32 * SileroVad.CHUNK_SAMPLES)
        for (f in 8 until 24) {
            for (i in 0 until SileroVad.CHUNK_SAMPLES) {
                val t = (f * SileroVad.CHUNK_SAMPLES + i) / SileroVad.SAMPLE_RATE.toDouble()
                val env = sin(PI * (f - 8 + i / SileroVad.CHUNK_SAMPLES.toDouble()) / 16.0)
                val sig = 0.25 * sin(2 * PI * 180 * t) + 0.18 * sin(2 * PI * 520 * t) +
                    0.12 * sin(2 * PI * 1240 * t) + 0.06 * sin(2 * PI * 2400 * t)
                pcm[f * SileroVad.CHUNK_SAMPLES + i] = (sig * env * 32767.0).roundToInt().toShort()
            }
        }
        val probs = vad.score(pcm)
        assertEquals(32, probs.size)
        // Verified against official snakers4/silero-vad v6.3 silero_vad.onnx.
        assertTrue(probs[0] < 0.05f && probs[7] < 0.05f, "expected silence at start")
        assertEquals(0.71152f, probs[8], 0.0005f)
        assertEquals(0.88970f, probs[9], 0.0005f)
        assertTrue(probs[30] < 0.05f, "expected silence at end")
    }

    @Test
    fun selectsActiveAudioStreamAndBuildsFastSeekFfmpegArgs() {
        val tracks = listOf(
            AudioTrack(id = 1, ffIndex = 1),
            AudioTrack(id = 2, ffIndex = 2),
            AudioTrack(id = 3, filename = "/tmp/dub.mka"),
        )
        assertEquals(AudioSource("/movie.mkv", "0:2"), selectedAudioSource(tracks, 2, "/movie.mkv"))
        assertEquals(AudioSource("/tmp/dub.mka", "0:a:0"), selectedAudioSource(tracks, 3, "/movie.mkv"))
        assertEquals(AudioSource("/movie.mkv", "0:1"), selectedAudioSource(tracks, null, "/movie.mkv"))

        val args = audioExtractionArgs(
            input = "https://cdn.example/ep1.m3u8",
            map = "0:2",
            startSeconds = 125.5,
            durationSeconds = 90,
            output = "slice.pcm",
            headers = listOf("Referer" to "https://cdn.example/"),
            forceMpegTs = false,
            caFile = "cacert.pem",
        ).toList()
        assertTrue(args.indexOf("-ss") in 0 until args.indexOf("-i"))
        assertEquals("125.500", args[args.indexOf("-ss") + 1])
        assertEquals("90", args[args.indexOf("-t") + 1])
        assertEquals("0:2", args[args.indexOf("-map") + 1])
        assertEquals("s16le", args[args.indexOf("-f") + 1])
        assertEquals("16000", args[args.indexOf("-ar") + 1])

        val starts = audioProbeStartsSeconds(positionSec = 10.0, durationSec = 1400.0)
        assertEquals(listOf(0.0, 120.0), starts)
        assertFalse(audioProbeStartsSeconds(positionSec = 50.0, durationSec = 60.0).size > 1)
    }
}
