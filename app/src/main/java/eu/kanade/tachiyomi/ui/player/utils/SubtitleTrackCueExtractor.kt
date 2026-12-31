package eu.kanade.tachiyomi.ui.player.utils

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.ui.player.PlayerViewModel.SubtitleCue
import eu.kanade.tachiyomi.ui.player.PlayerViewModel.VideoTrack
import eu.kanade.tachiyomi.ui.player.mining.FfmpegCommandResult
import eu.kanade.tachiyomi.ui.player.mining.FfmpegRunner
import eu.kanade.tachiyomi.ui.player.mining.isHlsLikeInput
import eu.kanade.tachiyomi.ui.player.mining.selectFfmpegRawInput
import eu.kanade.tachiyomi.util.storage.getFileName
import eu.kanade.tachiyomi.util.storage.toFFmpegReadString
import `is`.xyz.mpv.MPVLib
import kotlinx.serialization.json.Json
import logcat.LogPriority
import okhttp3.Headers
import okhttp3.OkHttpClient
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.URI
import java.util.Locale
import kotlin.math.roundToLong

internal data class ExtractedSubtitleTrack(
    val cues: List<TimingCue>,
    val rawText: String?,
    val format: SubtitleFileFormat,
)

internal class SubtitleTrackCueExtractor(
    private val context: Context,
    private val cacheDir: File,
    private val json: Json,
    private val getVideo: () -> Video?,
    private val getSource: () -> AnimeSource?,
    private val getSelectedSubtitles: () -> Pair<Int, Int>,
    private val resolveContentUriForTrack: (VideoTrack) -> Uri?,
    private val httpClient: OkHttpClient = Injekt.get<NetworkHelper>().client,
) {
    suspend fun extractFromUri(uri: Uri): ExtractedSubtitleTrack? = withIOContext {
        runCatching {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: return@withIOContext null
            val displayName = runCatching { uri.getFileName(context) }.getOrNull() ?: uri.lastPathSegment
            parseRawBytes(bytes, extensionHint = displayName?.substringAfterLast('.', ""))
        }.onFailure {
            logcat(LogPriority.WARN, it) { "Failed to read subtitle URI for sync: $uri" }
        }.getOrNull()
    }

    suspend fun extractFromTrack(track: VideoTrack): ExtractedSubtitleTrack? = withIOContext {
        if (isImageSubtitleCodec(track.codec)) return@withIOContext null

        // 1. User-picked Android content:// URI remembered by PlayerViewModel (MPV sees fd://)
        resolveContentUriForTrack(track)?.let { contentUri ->
            extractFromUri(contentUri)?.takeIf { it.cues.isNotEmpty() }?.let { return@withIOContext it }
        }

        val external = track.externalFilename?.trim()?.takeIf { it.isNotEmpty() }
        if (external != null) {
            // 2. Remote HTTP/HTTPS external subtitle track (e.g. from streaming extension)
            if (external.startsWith("http://", ignoreCase = true) || external.startsWith("https://", ignoreCase = true)) {
                extractFromHttpUrl(external, track.name)?.takeIf { it.cues.isNotEmpty() }?.let {
                    return@withIOContext it
                }
            } else if (!external.startsWith("fd://", ignoreCase = true)) {
                // 3. Local file path or file:// URI (e.g. Jimaku download, _subs folder, or local video sidecar)
                extractFromLocalPath(external)?.takeIf { it.cues.isNotEmpty() }?.let {
                    return@withIOContext it
                }
            }
        }

        // 4. Embedded text track inside MKV/MP4/stream via bundled FFmpegKit
        val ffIndex = track.ffIndex
        if (ffIndex != null && ffIndex >= 0) {
            extractEmbeddedViaFfmpeg(track, ffIndex)?.takeIf { it.cues.isNotEmpty() }?.let {
                return@withIOContext it
            }
        }

        // 5. Fallback: MPV's sub-lines / secondary-sub-lines if the track is currently selected
        extractFromMpvSubLines(track)
    }

    private fun parseRawBytes(bytes: ByteArray, extensionHint: String?): ExtractedSubtitleTrack? {
        if (bytes.isEmpty()) return null
        val text = decodeSubtitleBytes(bytes)
        if (text.isBlank()) return null
        val format = detectSubtitleFileFormat(text, extensionHint)
        val cues = parseSubtitleTimingCues(text, extensionHint)
        if (cues.isEmpty()) return null
        return ExtractedSubtitleTrack(cues = cues, rawText = text, format = format)
    }

    private fun extractFromLocalPath(rawPath: String): ExtractedSubtitleTrack? {
        val file = runCatching {
            if (rawPath.startsWith("file:", ignoreCase = true)) {
                File(URI(rawPath))
            } else {
                File(rawPath)
            }
        }.getOrNull() ?: return null
        if (!file.isFile || !file.canRead() || file.length() <= 0L) return null
        return runCatching {
            parseRawBytes(file.readBytes(), extensionHint = file.extension)
        }.onFailure {
            logcat(LogPriority.WARN, it) { "Failed to read local subtitle file for sync: ${file.name}" }
        }.getOrNull()
    }

    private fun extractFromHttpUrl(url: String, nameHint: String?): ExtractedSubtitleTrack? {
        val video = getVideo()
        val source = getSource() as? AnimeHttpSource
        val headers = video?.headers ?: source?.headers ?: Headers.Builder().build()
        return runCatching {
            httpClient.newCall(GET(url, headers)).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val bytes = response.body.bytes()
                val extHint = url.substringBefore('?').substringAfterLast('.', "")
                    .takeIf { it.length in 2..4 }
                    ?: nameHint?.substringAfterLast('.', "")
                parseRawBytes(bytes, extensionHint = extHint)
            }
        }.onFailure {
            logcat(LogPriority.WARN, it) { "Failed to download remote subtitle track for sync" }
        }.getOrNull()
    }

    private suspend fun extractEmbeddedViaFfmpeg(track: VideoTrack, ffIndex: Int): ExtractedSubtitleTrack? {
        val mpvPath = runCatching { MPVLib.getPropertyString("path") }.getOrNull()
        val video = getVideo()
        val rawInput = selectFfmpegRawInput(mpvPath, video?.videoUrl) ?: return null
        val ffmpegInput = when {
            rawInput.startsWith("content://", ignoreCase = true) -> Uri.parse(rawInput).toFFmpegReadString(context)
            rawInput.startsWith("file:", ignoreCase = true) ->
                runCatching { File(URI(rawInput)).absolutePath }.getOrElse { Uri.parse(rawInput).path ?: rawInput }
            else -> rawInput
        }
        val source = getSource() as? AnimeHttpSource
        val headers = if (ffmpegInput.startsWith("http", ignoreCase = true)) {
            (video?.headers ?: source?.headers)?.toList().orEmpty()
        } else {
            emptyList()
        }
        val forceMpegTs = video?.ffmpegStreamArgs.orEmpty().any { it.first == "force_mpegts" && it.second == "1" }

        val workDir = File(cacheDir, SYNC_TEMP_DIR).apply { mkdirs() }
        val isAss = track.codec?.trim()?.lowercase(Locale.ROOT) in setOf("ass", "ssa")

        if (isAss) {
            runFfmpegSubtitleExtract(
                workDir = workDir,
                input = ffmpegInput,
                headers = headers,
                forceMpegTs = forceMpegTs,
                ffIndex = ffIndex,
                extension = "ass",
                copyCodec = true,
            )?.let { return it }
        }

        return runFfmpegSubtitleExtract(
            workDir = workDir,
            input = ffmpegInput,
            headers = headers,
            forceMpegTs = forceMpegTs,
            ffIndex = ffIndex,
            extension = "srt",
            copyCodec = false,
        )
    }

    private suspend fun runFfmpegSubtitleExtract(
        workDir: File,
        input: String,
        headers: List<Pair<String, String>>,
        forceMpegTs: Boolean,
        ffIndex: Int,
        extension: String,
        copyCodec: Boolean,
    ): ExtractedSubtitleTrack? {
        val tempFile = File(workDir, "extract_${System.nanoTime()}.$extension")
        return try {
            val args = buildList {
                if (input.startsWith("http", ignoreCase = true)) {
                    add("-rw_timeout")
                    add("15000000")
                }
                if (headers.isNotEmpty()) {
                    add("-headers")
                    add(headers.joinToString("") { "${it.first}: ${it.second}\r\n" })
                }
                if (isHlsLikeInput(input) || forceMpegTs) {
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
                add("-i")
                add(input)
                add("-map")
                add("0:$ffIndex")
                add("-vn")
                add("-an")
                add("-dn")
                if (copyCodec) {
                    add("-c:s")
                    add("copy")
                }
                add("-f")
                add(extension)
                add("-y")
                add(tempFile.absolutePath)
            }.toTypedArray()

            val result = FfmpegRunner.ffmpeg(args)
            if (result !is FfmpegCommandResult.Success || !tempFile.isFile || tempFile.length() <= 0L) {
                return null
            }
            parseRawBytes(tempFile.readBytes(), extensionHint = extension)
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "FFmpeg subtitle extraction failed for stream 0:$ffIndex" }
            null
        } finally {
            tempFile.delete()
        }
    }

    private fun extractFromMpvSubLines(track: VideoTrack): ExtractedSubtitleTrack? {
        val (primarySid, secondarySid) = getSelectedSubtitles()
        val property = when (track.id) {
            primarySid -> "sub-lines"
            secondarySid -> "secondary-sub-lines"
            else -> return null
        }
        val rawJson = runCatching { MPVLib.getPropertyString(property) }.getOrNull() ?: return null
        val decoded = decodeSubtitleCues(rawJson, json)
        if (decoded.isEmpty()) return null

        val sorted = decoded
            .filter { it.positionSeconds.isFinite() && it.positionSeconds >= 0.0 }
            .sortedBy { it.positionSeconds }
        if (sorted.isEmpty()) return null

        val timingCues = ArrayList<TimingCue>(sorted.size)
        val srtBuilder = StringBuilder(sorted.size * 48)
        for (i in sorted.indices) {
            val cue = sorted[i]
            val startMs = (cue.positionSeconds * 1000.0).roundToLong().coerceAtLeast(0L)
            val endMs = resolveFallbackEndMs(cue, sorted.getOrNull(i + 1), startMs)
            if (endMs <= startMs) continue
            timingCues.add(TimingCue(startMs = startMs, endMs = endMs))
            srtBuilder
                .append(timingCues.size).append('\n')
                .append(formatSrtTimestamp(startMs)).append(" --> ").append(formatSrtTimestamp(endMs)).append('\n')
                .append(cue.text.trim()).append("\n\n")
        }
        if (timingCues.isEmpty()) return null
        return ExtractedSubtitleTrack(
            cues = timingCues,
            rawText = srtBuilder.toString(),
            format = SubtitleFileFormat.SRT,
        )
    }

    private fun resolveFallbackEndMs(cue: SubtitleCue, next: SubtitleCue?, startMs: Long): Long {
        val explicit = cue.endPositionSeconds?.takeIf { it.isFinite() && it > cue.positionSeconds }
        if (explicit != null) {
            return (explicit * 1000.0).roundToLong()
        }
        val nextStartMs = next?.positionSeconds?.takeIf { it.isFinite() }?.let { (it * 1000.0).roundToLong() }
        val estimated = startMs + DEFAULT_FALLBACK_CUE_DURATION_MS
        return if (nextStartMs != null && nextStartMs > startMs) {
            minOf(estimated, nextStartMs)
        } else {
            estimated
        }
    }

    companion object {
        const val SYNC_TEMP_DIR = "synced_subtitles"
        private const val DEFAULT_FALLBACK_CUE_DURATION_MS = 2_000L
    }
}
