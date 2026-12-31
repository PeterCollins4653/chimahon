package eu.kanade.tachiyomi.ui.player.utils

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.ui.player.mining.FfmpegCommandResult
import eu.kanade.tachiyomi.ui.player.mining.FfmpegRunner
import eu.kanade.tachiyomi.ui.player.mining.isHlsLikeInput
import eu.kanade.tachiyomi.util.storage.toFFmpegReadString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.net.URI
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min

/**
 * Extracts a short 16 kHz mono PCM slice around the current video playback position
 * via bundled FFmpegKit, scores it with Silero VAD v5, and immediately deletes the
 * temporary PCM file so zero audio bloat ever accumulates on disk.
 */
internal class SubtitleAudioExtractor(
    private val context: Context,
    private val cacheDir: File,
    private val getMpvPath: () -> String?,
    private val getVideo: () -> Video?,
    private val getSource: () -> AnimeSource?,
) {
    suspend fun extractSpeechFrames(
        windowStartSec: Double,
        windowDurationSec: Double = DEFAULT_WINDOW_SEC,
        audioFfIndex: Int? = null,
    ): List<SpeechProbabilityFrame> = withContext(Dispatchers.IO) {
        val rawInput = selectFfmpegRawInput(getMpvPath(), getVideo()?.videoUrl) ?: return@withContext emptyList()
        val ffmpegInput = when {
            rawInput.startsWith("content://", ignoreCase = true) -> Uri.parse(rawInput).toFFmpegReadString(context)
            rawInput.startsWith("file:", ignoreCase = true) ->
                runCatching { File(URI(rawInput)).absolutePath }.getOrElse { Uri.parse(rawInput).path ?: rawInput }
            else -> rawInput
        }
        val video = getVideo()
        val source = getSource() as? AnimeHttpSource
        val headers = if (ffmpegInput.startsWith("http", ignoreCase = true)) {
            (video?.headers ?: source?.headers)?.toList().orEmpty()
        } else {
            emptyList()
        }
        val forceMpegTs = video?.ffmpegStreamArgs.orEmpty().any { it.first == "force_mpegts" && it.second == "1" }

        val workDir = File(cacheDir, AUDIO_TEMP_DIR).apply { mkdirs() }
        // Clean up any stale PCM files from an interrupted prior run before creating a new one
        cleanupStaleTempFiles(workDir)

        val clampedStartSec = max(0.0, windowStartSec)
        val tempPcm = File(workDir, "${AUDIO_FILE_PREFIX}${System.nanoTime()}.pcm")
        try {
            val args = buildList {
                if (ffmpegInput.startsWith("http", ignoreCase = true)) {
                    add("-rw_timeout")
                    add("15000000")
                }
                if (headers.isNotEmpty()) {
                    add("-headers")
                    add(headers.joinToString("") { "${it.first}: ${it.second}\r\n" })
                }
                if (isHlsLikeInput(ffmpegInput) || forceMpegTs) {
                    add("-allowed_extensions")
                    add("ALL")
                    add("-allowed_segment_extensions")
                    add("ALL")
                    add("-extension_picky")
                    add("0")
                }
                if (forceMpegTs) {
                    add("-force_mpegts")
                    add("1")
                }
                add("-ss")
                add(formatSeconds(clampedStartSec))
                add("-i")
                add(ffmpegInput)
                add("-t")
                add(formatSeconds(windowDurationSec))
                if (audioFfIndex != null && audioFfIndex >= 0) {
                    add("-map")
                    add("0:$audioFfIndex")
                } else {
                    add("-map")
                    add("0:a:0")
                }
                add("-vn")
                add("-sn")
                add("-dn")
                add("-ac")
                add("1")
                add("-ar")
                add(SileroVadScorer.SAMPLE_RATE.toString())
                add("-f")
                add("s16le")
                add("-y")
                add(tempPcm.absolutePath)
            }.toTypedArray()

            val result = FfmpegRunner.ffmpeg(args)
            if (result !is FfmpegCommandResult.Success || !tempPcm.isFile || tempPcm.length() <= 0L) {
                return@withContext emptyList()
            }

            SileroVadScorer.scorePcmFile(
                context = context,
                pcmFile = tempPcm,
                windowStartMs = clampedStartSec * 1000.0,
                isCancelled = { coroutineContext[Job]?.isActive == false },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Audio VAD extraction failed at ${clampedStartSec}s" }
            emptyList()
        } finally {
            // Always delete temporary PCM immediately so zero audio files remain cached on disk
            runCatching { tempPcm.delete() }
        }
    }

    private fun selectFfmpegRawInput(mpvPath: String?, videoUrl: String?): String? {
        val candidates = listOf(mpvPath, videoUrl).mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
        return candidates.firstOrNull { !it.startsWith("fd://", ignoreCase = true) }
    }

    private fun formatSeconds(seconds: Double): String {
        val clamped = min(max(0.0, seconds), 86_400.0)
        return String.format(java.util.Locale.US, "%.3f", clamped)
    }

    companion object {
        const val DEFAULT_WINDOW_SEC = 90.0
        private const val AUDIO_TEMP_DIR = "synced_subtitles"
        private const val AUDIO_FILE_PREFIX = "vad_audio_"

        fun cleanupStaleTempFiles(dir: File) {
            dir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.startsWith(AUDIO_FILE_PREFIX)) {
                    runCatching { file.delete() }
                }
            }
        }
    }
}
