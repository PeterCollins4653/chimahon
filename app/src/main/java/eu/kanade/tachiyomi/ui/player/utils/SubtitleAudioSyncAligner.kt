package eu.kanade.tachiyomi.ui.player.utils

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

data class SpeechProbabilityFrame(
    val timeMs: Double,
    val probability: Double,
)

data class AudioCorrelationMetrics(
    val pearsonR: Double,
    val zScore: Double,
    val margin: Double,
    val isUniqueMatch: Boolean,
    val isImmediateLock: Boolean,
)

data class AudioAlignmentEvaluation(
    val ready: Boolean,
    val speechDurationMs: Long,
    val nonSpeechDurationMs: Long,
    val speechSegmentCount: Int,
    val speechCues: List<TimingCue>,
    val metrics: AudioCorrelationMetrics,
    val result: SubtitleAlignmentResult,
)

data class AlignSpeechProbabilitiesOptions(
    val minSpeechMs: Long = 10_000L,
    val minNonSpeechMs: Long = 3_000L,
    val minSpeechSegments: Int = 5,
    val primaryMaxOffsetMs: Long = 60_000L,
    val wideMaxOffsetMs: Long = 180_000L,
)

/**
 * Pure-Kotlin 1:1 port of asbplayer v1.25.3 `common/subtitle-sync/audio-vad.ts`.
 *
 * Aligns a subtitle track against continuous neural VAD speech probabilities
 * using zero-mean Pearson cross-correlation, peak-uniqueness Z-score & competing-peak
 * margin verification, two-tier (±60 s / ±180 s) search, and 20 ms fine refinement.
 */
object SubtitleAudioSyncAligner {

    private const val FRAME_MS = 50L
    private const val FINE_STEP_MS = 20L
    private const val FINE_RADIUS_MS = 140L
    private const val SPEECH_PROB_THRESHOLD = 0.5
    private const val NON_SPEECH_PROB_THRESHOLD = 0.35
    private const val DISTINCT_PEAK_SEPARATION_MS = 1_500L
    private const val BACKGROUND_EXCLUSION_MS = 1_000L

    // Tier 1 (±60 s) anti-false-lock thresholds
    private const val TIER1_MIN_R = 0.35
    private const val TIER1_MIN_Z = 3.5
    private const val TIER1_MIN_MARGIN = 0.08
    private const val TIER1_IMMEDIATE_R = 0.42
    private const val TIER1_IMMEDIATE_Z = 4.2
    private const val TIER1_IMMEDIATE_MARGIN = 0.10

    // Tier 2 (±180 s) stricter thresholds to prevent random mid-episode jumps
    private const val TIER2_MIN_R = 0.40
    private const val TIER2_MIN_Z = 4.5
    private const val TIER2_MIN_MARGIN = 0.12
    private const val TIER2_IMMEDIATE_R = 0.46
    private const val TIER2_IMMEDIATE_Z = 5.0
    private const val TIER2_IMMEDIATE_MARGIN = 0.14

    private val EMPTY_METRICS = AudioCorrelationMetrics(
        pearsonR = 0.0,
        zScore = 0.0,
        margin = 0.0,
        isUniqueMatch = false,
        isImmediateLock = false,
    )

    private val EMPTY_ALIGNMENT = SubtitleAlignmentResult(
        offsetMs = 0L,
        confidence = 0.0,
        segments = emptyList(),
        usedSplits = false,
    )

    private data class Interval(val start: Long, val end: Long)

    private class AudioGrid(
        val originMs: Long,
        val binOffsets: IntArray,
        val centered: DoubleArray,
        val normA: Double,
        val speechDurationMs: Long,
        val nonSpeechDurationMs: Long,
        val speechSegmentCount: Int,
    )

    private class SubTimeline(
        val originMs: Long,
        val bins: ByteArray,
    )

    private data class PearsonSearchResult(
        val bestLag: Int,
        val bestOffsetMs: Long,
        val pearsonR: Double,
        val zScore: Double,
        val margin: Double,
    )

    fun speechProbabilitiesToCues(frames: List<SpeechProbabilityFrame>): List<TimingCue> {
        if (frames.isEmpty()) return emptyList()
        val sorted = frames.sortedBy { it.timeMs }
        val cues = ArrayList<TimingCue>()
        var runStart = -1.0
        var lastTime = -1.0

        for (frame in sorted) {
            val isSpeech = frame.probability >= SPEECH_PROB_THRESHOLD
            val gap = if (lastTime >= 0.0) frame.timeMs - lastTime else 0.0

            if (isSpeech) {
                if (runStart < 0.0) {
                    runStart = frame.timeMs
                } else if (gap > 250.0) {
                    cues.add(TimingCue(runStart.roundToLong(), (lastTime + 32.0).roundToLong()))
                    runStart = frame.timeMs
                }
            } else if (runStart >= 0.0) {
                cues.add(TimingCue(runStart.roundToLong(), frame.timeMs.roundToLong()))
                runStart = -1.0
            }
            lastTime = frame.timeMs
        }

        if (runStart >= 0.0 && lastTime >= runStart) {
            cues.add(TimingCue(runStart.roundToLong(), (lastTime + 32.0).roundToLong()))
        }

        // Bridge tiny <=120 ms single-frame dips and drop <120 ms blips
        val cleaned = ArrayList<TimingCue>(cues.size)
        for (cue in cues) {
            val prev = cleaned.lastOrNull()
            if (prev != null && cue.startMs - prev.endMs <= 120L) {
                cleaned[cleaned.lastIndex] = TimingCue(prev.startMs, cue.endMs)
            } else {
                cleaned.add(cue)
            }
        }
        return cleaned.filter { it.endMs - it.startMs >= 120L }
    }

    fun alignSubtitlesToSpeechProbabilities(
        primaryCues: List<TimingCue>,
        frames: List<SpeechProbabilityFrame>,
        options: AlignSpeechProbabilitiesOptions = AlignSpeechProbabilitiesOptions(),
    ): AudioAlignmentEvaluation {
        val grid = buildAudioGrid(frames)
        val mergedSubtitles = sanitizeAndMergeIntervals(primaryCues)
        val subTimeline = buildSubtitleTimeline(mergedSubtitles)

        if (grid == null || subTimeline == null) {
            return AudioAlignmentEvaluation(
                ready = false,
                speechDurationMs = grid?.speechDurationMs ?: 0L,
                nonSpeechDurationMs = grid?.nonSpeechDurationMs ?: 0L,
                speechSegmentCount = grid?.speechSegmentCount ?: 0,
                speechCues = emptyList(),
                metrics = EMPTY_METRICS,
                result = EMPTY_ALIGNMENT,
            )
        }

        val speechCues = speechProbabilitiesToCues(frames)
        if (
            grid.speechDurationMs < options.minSpeechMs ||
            grid.nonSpeechDurationMs < options.minNonSpeechMs ||
            grid.speechSegmentCount < options.minSpeechSegments
        ) {
            return AudioAlignmentEvaluation(
                ready = false,
                speechDurationMs = grid.speechDurationMs,
                nonSpeechDurationMs = grid.nonSpeechDurationMs,
                speechSegmentCount = grid.speechSegmentCount,
                speechCues = speechCues,
                metrics = EMPTY_METRICS,
                result = EMPTY_ALIGNMENT,
            )
        }

        // Tier 1: ±60 s search
        val tier1 = searchZeroMeanPearson(grid, subTimeline, options.primaryMaxOffsetMs)
        val tier1Unique = tier1.pearsonR >= TIER1_MIN_R &&
            tier1.zScore >= TIER1_MIN_Z &&
            tier1.margin >= TIER1_MIN_MARGIN
        val tier1Immediate = tier1.pearsonR >= TIER1_IMMEDIATE_R &&
            tier1.zScore >= TIER1_IMMEDIATE_Z &&
            tier1.margin >= TIER1_IMMEDIATE_MARGIN

        var chosen = tier1
        var isUniqueMatch = tier1Unique
        var isImmediateLock = tier1Immediate

        // Tier 2: ±180 s fallback ONLY if Tier 1 did not find a unique peak
        if (!tier1Unique && options.wideMaxOffsetMs > options.primaryMaxOffsetMs) {
            val tier2 = searchZeroMeanPearson(grid, subTimeline, options.wideMaxOffsetMs)
            val tier2Unique = tier2.pearsonR >= TIER2_MIN_R &&
                tier2.zScore >= TIER2_MIN_Z &&
                tier2.margin >= TIER2_MIN_MARGIN
            val tier2Immediate = tier2.pearsonR >= TIER2_IMMEDIATE_R &&
                tier2.zScore >= TIER2_IMMEDIATE_Z &&
                tier2.margin >= TIER2_IMMEDIATE_MARGIN

            if (tier2Unique) {
                chosen = tier2
                isUniqueMatch = true
                isImmediateLock = tier2Immediate
            }
        }

        val refined = refinePearsonOffset(frames, mergedSubtitles, chosen.bestOffsetMs)
        val finalR = max(chosen.pearsonR, refined.second)
        val confidence = if (isUniqueMatch) finalR.coerceIn(0.0, 1.0) else 0.0

        val metrics = AudioCorrelationMetrics(
            pearsonR = finalR,
            zScore = chosen.zScore,
            margin = chosen.margin,
            isUniqueMatch = isUniqueMatch,
            isImmediateLock = isImmediateLock,
        )

        val result = if (isUniqueMatch) {
            SubtitleAlignmentResult(
                offsetMs = refined.first,
                confidence = confidence,
                segments = listOf(
                    AlignmentSegment(
                        fromOriginalMs = null,
                        toOriginalMs = null,
                        cueCount = primaryCues.size,
                        offsetMs = refined.first,
                        confidence = confidence,
                    ),
                ),
                usedSplits = false,
            )
        } else {
            EMPTY_ALIGNMENT
        }

        return AudioAlignmentEvaluation(
            ready = true,
            speechDurationMs = grid.speechDurationMs,
            nonSpeechDurationMs = grid.nonSpeechDurationMs,
            speechSegmentCount = grid.speechSegmentCount,
            speechCues = speechCues,
            metrics = metrics,
            result = result,
        )
    }

    private fun sanitizeAndMergeIntervals(cues: List<TimingCue>): List<Interval> {
        val valid = ArrayList<Interval>(cues.size)
        for (cue in cues) {
            if (cue.endMs > cue.startMs) {
                valid.add(Interval(cue.startMs, cue.endMs))
            }
        }
        if (valid.isEmpty()) return emptyList()
        valid.sortWith(compareBy<Interval> { it.start }.thenBy { it.end })

        val merged = ArrayList<Interval>(valid.size)
        var curStart = valid[0].start
        var curEnd = valid[0].end
        for (i in 1 until valid.size) {
            val next = valid[i]
            if (next.start <= curEnd) {
                if (next.end > curEnd) curEnd = next.end
            } else {
                merged.add(Interval(curStart, curEnd))
                curStart = next.start
                curEnd = next.end
            }
        }
        merged.add(Interval(curStart, curEnd))
        return merged
    }

    private fun buildAudioGrid(frames: List<SpeechProbabilityFrame>): AudioGrid? {
        if (frames.isEmpty()) return null

        var minTime = Double.POSITIVE_INFINITY
        var maxTime = Double.NEGATIVE_INFINITY
        for (frame in frames) {
            if (!frame.timeMs.isFinite() || !frame.probability.isFinite()) continue
            if (frame.timeMs < minTime) minTime = frame.timeMs
            if (frame.timeMs > maxTime) maxTime = frame.timeMs
        }
        if (!minTime.isFinite() || maxTime <= minTime) return null

        val originMs = floor(minTime / FRAME_MS).toLong() * FRAME_MS
        val totalBins = ceil((maxTime - originMs) / FRAME_MS).toInt() + 1
        if (totalBins <= 0) return null

        val sums = DoubleArray(totalBins)
        val counts = IntArray(totalBins)

        for (frame in frames) {
            if (!frame.timeMs.isFinite() || !frame.probability.isFinite()) continue
            val bin = floor((frame.timeMs - originMs) / FRAME_MS).toInt()
            if (bin !in 0 until totalBins) continue
            sums[bin] += frame.probability.coerceIn(0.0, 1.0)
            counts[bin]++
        }

        var validCount = 0
        for (i in 0 until totalBins) {
            if (counts[i] > 0) validCount++
        }
        if (validCount < 40) return null

        val binOffsets = IntArray(validCount)
        val values = DoubleArray(validCount)
        var cursor = 0
        var mean = 0.0
        var speechBins = 0
        var nonSpeechBins = 0
        var speechSegments = 0
        var inSpeech = false
        var quietGapBins = 0

        for (i in 0 until totalBins) {
            if (counts[i] == 0) {
                inSpeech = false
                quietGapBins = 0
                continue
            }
            val p = sums[i] / counts[i]
            binOffsets[cursor] = i
            values[cursor] = p
            mean += p
            cursor++

            if (p >= SPEECH_PROB_THRESHOLD) {
                speechBins++
                if (!inSpeech) {
                    speechSegments++
                    inSpeech = true
                }
                quietGapBins = 0
            } else {
                if (p < NON_SPEECH_PROB_THRESHOLD) nonSpeechBins++
                if (inSpeech) {
                    quietGapBins++
                    if (quietGapBins >= 3) {
                        inSpeech = false
                    }
                }
            }
        }

        mean /= validCount
        val centered = DoubleArray(validCount)
        var sumSq = 0.0
        for (i in 0 until validCount) {
            val d = values[i] - mean
            centered[i] = d
            sumSq += d * d
        }

        val normA = sqrt(sumSq)
        if (normA < 1e-6) return null

        return AudioGrid(
            originMs = originMs,
            binOffsets = binOffsets,
            centered = centered,
            normA = normA,
            speechDurationMs = speechBins * FRAME_MS,
            nonSpeechDurationMs = nonSpeechBins * FRAME_MS,
            speechSegmentCount = speechSegments,
        )
    }

    private fun buildSubtitleTimeline(merged: List<Interval>): SubTimeline? {
        if (merged.isEmpty()) return null
        val originMs = floor(merged.first().start.toDouble() / FRAME_MS).toLong() * FRAME_MS
        val maxEndMs = merged.last().end
        val len = ceil((maxEndMs - originMs).toDouble() / FRAME_MS).toInt() + 2
        if (len <= 0) return null
        val bins = ByteArray(len)

        for (interval in merged) {
            val s = max(0, floor((interval.start - originMs).toDouble() / FRAME_MS).toInt())
            val e = min(len, ceil((interval.end - originMs).toDouble() / FRAME_MS).toInt())
            for (i in s until e) {
                bins[i] = 1
            }
        }

        return SubTimeline(originMs, bins)
    }

    private fun searchZeroMeanPearson(
        grid: AudioGrid,
        subTimeline: SubTimeline,
        maxOffsetMs: Long,
    ): PearsonSearchResult {
        val maxLag = ceil(maxOffsetMs.toDouble() / FRAME_MS).toInt()
        val n = grid.binOffsets.size
        val subBins = subTimeline.bins
        val subLen = subBins.size
        val originDiffBins = ((grid.originMs - subTimeline.originMs).toDouble() / FRAME_MS).roundToInt()
        val minActive = max(3, floor(n * 0.04).toInt())
        val maxActive = floor(n * 0.96).toInt()

        val lagCount = maxLag * 2 + 1
        val scores = DoubleArray(lagCount)
        val evaluated = ByteArray(lagCount)

        var bestLag = 0
        var bestR = Double.NEGATIVE_INFINITY
        var evaluatedCount = 0

        for (lag in -maxLag..maxLag) {
            var dot = 0.0
            var activeCount = 0
            val baseShift = originDiffBins - lag

            for (i in 0 until n) {
                val subIdx = grid.binOffsets[i] + baseShift
                if (subIdx in 0 until subLen && subBins[subIdx].toInt() == 1) {
                    dot += grid.centered[i]
                    activeCount++
                }
            }

            val idx = lag + maxLag
            if (activeCount < minActive || activeCount > maxActive) {
                scores[idx] = 0.0
                continue
            }

            val normS = sqrt((activeCount.toDouble() * (n - activeCount)) / n)
            val r = if (normS > 1e-9) dot / (grid.normA * normS) else 0.0
            scores[idx] = r
            evaluated[idx] = 1
            evaluatedCount++

            if (r > bestR || (r == bestR && abs(lag) < abs(bestLag))) {
                bestR = r
                bestLag = lag
            }
        }

        if (evaluatedCount == 0 || !bestR.isFinite()) {
            return PearsonSearchResult(0, 0L, 0.0, 0.0, 0.0)
        }

        val exclLag = ceil(BACKGROUND_EXCLUSION_MS.toDouble() / FRAME_MS).toInt()
        val sepLag = ceil(DISTINCT_PEAK_SEPARATION_MS.toDouble() / FRAME_MS).toInt()

        var bgSum = 0.0
        var bgCount = 0
        var secondBestR = Double.NEGATIVE_INFINITY

        for (lag in -maxLag..maxLag) {
            val idx = lag + maxLag
            if (evaluated[idx].toInt() == 0) continue
            val dist = abs(lag - bestLag)
            val r = scores[idx]
            if (dist >= exclLag) {
                bgSum += r
                bgCount++
            }
            if (dist >= sepLag && r > secondBestR) {
                secondBestR = r
            }
        }

        var zScore = 0.0
        if (bgCount > 5) {
            val bgMean = bgSum / bgCount
            var bgVarSum = 0.0
            for (lag in -maxLag..maxLag) {
                val idx = lag + maxLag
                if (evaluated[idx].toInt() == 0 || abs(lag - bestLag) < exclLag) continue
                val d = scores[idx] - bgMean
                bgVarSum += d * d
            }
            val bgStd = sqrt(bgVarSum / bgCount)
            zScore = if (bgStd > 1e-6) (bestR - bgMean) / bgStd else 0.0
        }

        val margin = if (secondBestR.isFinite()) bestR - secondBestR else bestR
        return PearsonSearchResult(
            bestLag = bestLag,
            bestOffsetMs = bestLag * FRAME_MS,
            pearsonR = bestR,
            zScore = zScore,
            margin = margin,
        )
    }

    private fun isTimeInIntervals(merged: List<Interval>, t: Double): Boolean {
        var lo = 0
        var hi = merged.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val interval = merged[mid]
            when {
                t < interval.start -> hi = mid - 1
                t >= interval.end -> lo = mid + 1
                else -> return true
            }
        }
        return false
    }

    private fun refinePearsonOffset(
        frames: List<SpeechProbabilityFrame>,
        mergedSubtitles: List<Interval>,
        coarseOffsetMs: Long,
    ): Pair<Long, Double> {
        val validFrames = frames.filter { it.timeMs.isFinite() && it.probability.isFinite() }
        val n = validFrames.size
        if (n == 0 || mergedSubtitles.isEmpty()) return coarseOffsetMs to 0.0

        var meanA = 0.0
        for (i in 0 until n) meanA += validFrames[i].probability
        meanA /= n

        val centered = DoubleArray(n)
        var sumSq = 0.0
        for (i in 0 until n) {
            val d = validFrames[i].probability - meanA
            centered[i] = d
            sumSq += d * d
        }
        val normA = sqrt(sumSq)
        if (normA < 1e-6) return coarseOffsetMs to 0.0

        var bestOffset = coarseOffsetMs
        var bestR = Double.NEGATIVE_INFINITY

        var delta = -FINE_RADIUS_MS
        while (delta <= FINE_RADIUS_MS) {
            val candidateOffset = coarseOffsetMs + delta
            var dot = 0.0
            var activeCount = 0

            for (i in 0 until n) {
                val subTime = validFrames[i].timeMs + 16.0 - candidateOffset
                if (isTimeInIntervals(mergedSubtitles, subTime)) {
                    dot += centered[i]
                    activeCount++
                }
            }

            if (activeCount in 1 until n) {
                val normS = sqrt((activeCount.toDouble() * (n - activeCount)) / n)
                val r = if (normS > 1e-9) dot / (normA * normS) else 0.0
                if (r > bestR || (r == bestR && abs(candidateOffset) < abs(bestOffset))) {
                    bestR = r
                    bestOffset = candidateOffset
                }
            }
            delta += FINE_STEP_MS
        }

        return bestOffset to if (bestR.isFinite()) bestR else 0.0
    }
}
