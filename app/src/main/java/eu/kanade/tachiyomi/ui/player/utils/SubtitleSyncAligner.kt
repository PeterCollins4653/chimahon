package eu.kanade.tachiyomi.ui.player.utils

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class AlignmentMode {
    Auto,
    Constant,
}

data class TimingCue(
    val startMs: Long,
    val endMs: Long,
)

data class AlignmentSegment(
    /** Inclusive original-time start (ms) for cues assigned to this segment (null for the first segment). */
    val fromOriginalMs: Long?,
    /** Exclusive original-time end (ms) for cues assigned to this segment (null for the last segment). */
    val toOriginalMs: Long?,
    /** Number of primary cues covered by this segment. */
    val cueCount: Int,
    /** Milliseconds to add to cue timings in this segment. */
    val offsetMs: Long,
    /** Overlap confidence for this segment in [0, 1]. */
    val confidence: Double,
)

data class SubtitleAlignmentResult(
    /** Dominant offset (ms) to add to the target track. Matches segments[0].offsetMs for constant offsets. */
    val offsetMs: Long,
    /** Overall alignment confidence (Jaccard overlap) in [0, 1]. */
    val confidence: Double,
    /** Piecewise alignment segments (size 1 for constant offset, >1 when mid-episode splits are detected). */
    val segments: List<AlignmentSegment>,
    /** True when piecewise split alignment was selected over a single constant offset. */
    val usedSplits: Boolean,
)

data class AlignSubtitlesOptions(
    /** [AlignmentMode.Auto] detects mid-episode cuts/shifts if present; [AlignmentMode.Constant] enforces one global offset. */
    val mode: AlignmentMode = AlignmentMode.Auto,
    /** Maximum search offset in either direction (ms). Defaults to +/- 5 minutes. */
    val maxOffsetMs: Long = DEFAULT_MAX_OFFSET_MS,
)

private const val COARSE_FRAME_MS = 100L
private const val FINE_STEP_MS = 20L
private const val FINE_RADIUS_MS = 160L
private const val DEFAULT_MAX_OFFSET_MS = 300_000L
private const val LOCAL_SPLIT_SEARCH_RADIUS_MS = 120_000L
private const val MIN_CUES = 3
private const val MIN_CUES_FOR_SPLITS = 16
private const val WINDOW_TARGET_CUES = 40
private const val WINDOW_MIN_CUES = 15
private const val MAX_CANDIDATE_OFFSETS = 16
private const val CANDIDATE_CLUSTER_MS = 250L
private const val SPLIT_PENALTY = 8.0
private const val MIN_SEGMENT_CUES = 5
private const val MIN_SPLIT_CONFIDENCE_GAIN = 0.03
private const val ONSET_TOLERANCE_MS = 120L
private const val ONSET_TIEBREAKER_WEIGHT = 0.05

private enum class DenominatorMode {
    Full,
    PrimaryWindow,
    RefWindow,
}

private data class Interval(
    val start: Long,
    val end: Long,
)

private class BitTimeline(
    val bits: IntArray,
    val prefixSum: IntArray,
    val frameCount: Int,
    val totalActive: Int,
)

private data class CoarseSearchResult(
    val lag: Int,
    val offsetMs: Long,
    val score: Double,
)

private data class RefinedOffset(
    val offsetMs: Long,
    val confidence: Double,
)

private data class CandidateOffset(
    val offsetMs: Long,
    var weight: Double,
)

private data class CueRun(
    var startIdx: Int,
    var endIdx: Int,
    val offsetMs: Long,
)

private data class RefinedRun(
    val startIdx: Int,
    var endIdx: Int,
    var offsetMs: Long,
    var confidence: Double,
)

private fun sanitizeAndSortCues(cues: List<TimingCue>): List<Interval> {
    val valid = ArrayList<Interval>(cues.size)
    for (cue in cues) {
        if (cue.endMs > cue.startMs) {
            valid.add(Interval(cue.startMs, cue.endMs))
        }
    }
    valid.sortWith(compareBy<Interval>({ it.start }, { it.end }))
    return valid
}

private fun mergeIntervals(sorted: List<Interval>): List<Interval> {
    if (sorted.isEmpty()) return emptyList()
    val merged = ArrayList<Interval>(sorted.size)
    var currentStart = sorted[0].start
    var currentEnd = sorted[0].end

    for (i in 1 until sorted.size) {
        val next = sorted[i]
        if (next.start <= currentEnd) {
            if (next.end > currentEnd) currentEnd = next.end
        } else {
            merged.add(Interval(currentStart, currentEnd))
            currentStart = next.start
            currentEnd = next.end
        }
    }
    merged.add(Interval(currentStart, currentEnd))
    return merged
}

private fun totalDuration(intervals: List<Interval>): Long {
    var total = 0L
    for (interval in intervals) {
        total += interval.end - interval.start
    }
    return total
}

private fun buildBitTimeline(intervals: List<Interval>, originMs: Long, frameCount: Int): BitTimeline {
    val wordCount = (frameCount + 31) ushr 5
    val bits = IntArray(wordCount)

    for (interval in intervals) {
        val startFrame = max(0, floor((interval.start - originMs).toDouble() / COARSE_FRAME_MS).toInt())
        val endFrame = min(frameCount, ceil((interval.end - originMs).toDouble() / COARSE_FRAME_MS).toInt())
        for (f in startFrame until endFrame) {
            bits[f ushr 5] = bits[f ushr 5] or (1 shl (f and 31))
        }
    }

    val prefixSum = IntArray(frameCount + 1)
    var running = 0
    for (f in 0 until frameCount) {
        if ((bits[f ushr 5] and (1 shl (f and 31))) != 0) {
            running++
        }
        prefixSum[f + 1] = running
    }

    return BitTimeline(bits = bits, prefixSum = prefixSum, frameCount = frameCount, totalActive = running)
}

private fun activeInFrameRange(timeline: BitTimeline, startFrame: Int, endFrame: Int): Int {
    val clampedStart = startFrame.coerceIn(0, timeline.frameCount)
    val clampedEnd = endFrame.coerceIn(clampedStart, timeline.frameCount)
    return timeline.prefixSum[clampedEnd] - timeline.prefixSum[clampedStart]
}

private fun countOverlapAtLag(
    primaryBits: IntArray,
    refBits: IntArray,
    wordCount: Int,
    lag: Int,
    startWord: Int,
    endWord: Int,
): Int {
    val wordShift = Math.floorDiv(lag, 32)
    val bitShift = lag - wordShift * 32 // always in 0..31
    var both = 0

    if (bitShift == 0) {
        val wStart = max(startWord, -wordShift)
        val wEnd = min(endWord, wordCount - wordShift)
        for (w in wStart until wEnd) {
            val overlap = primaryBits[w] and refBits[w + wordShift]
            if (overlap != 0) both += Integer.bitCount(overlap)
        }
    } else {
        val invShift = 32 - bitShift
        val wStart = max(startWord, -wordShift - 1)
        val wEnd = min(endWord, wordCount - wordShift)
        for (w in wStart until wEnd) {
            val pWord = primaryBits[w]
            if (pWord == 0) continue
            val rw = w + wordShift
            val low = if (rw in 0 until wordCount) refBits[rw] ushr bitShift else 0
            val high = if (rw + 1 in 0 until wordCount) refBits[rw + 1] shl invShift else 0
            val overlap = pWord and (low or high)
            if (overlap != 0) both += Integer.bitCount(overlap)
        }
    }

    return both
}

private fun searchCoarseOffset(
    primaryTimeline: BitTimeline,
    refTimeline: BitTimeline,
    minLag: Int,
    maxLag: Int,
    windowStartFrame: Int,
    windowEndFrame: Int,
    denominatorMode: DenominatorMode,
    refWindowStartFrame: Int = 0,
    refWindowEndFrame: Int = refTimeline.frameCount,
): CoarseSearchResult {
    val wordCount = primaryTimeline.bits.size
    val startWord = max(0, windowStartFrame ushr 5)
    val endWord = min(wordCount, (windowEndFrame + 31) ushr 5)
    val primaryWindowActive = activeInFrameRange(primaryTimeline, windowStartFrame, windowEndFrame)

    if (primaryWindowActive == 0 || refTimeline.totalActive == 0) {
        return CoarseSearchResult(lag = 0, offsetMs = 0L, score = 0.0)
    }

    val minOverlap = max(3, floor(0.15 * min(primaryWindowActive, refTimeline.totalActive)).toInt())
    var bestLag = 0
    var bestScore = 0.0

    for (lag in minLag..maxLag) {
        val both = countOverlapAtLag(primaryTimeline.bits, refTimeline.bits, wordCount, lag, startWord, endWord)
        if (both < minOverlap) continue

        val pActive = if (denominatorMode == DenominatorMode.RefWindow) {
            activeInFrameRange(primaryTimeline, refWindowStartFrame - lag, refWindowEndFrame - lag)
        } else {
            primaryWindowActive
        }
        val rActive = if (denominatorMode == DenominatorMode.PrimaryWindow) {
            activeInFrameRange(refTimeline, windowStartFrame + lag, windowEndFrame + lag)
        } else {
            refTimeline.totalActive
        }
        val denom = pActive + rActive - both
        if (denom <= 0) continue

        val score = both.toDouble() / denom.toDouble()
        if (score > bestScore || (score == bestScore && abs(lag) < abs(bestLag))) {
            bestScore = score
            bestLag = lag
        }
    }

    return CoarseSearchResult(
        lag = bestLag,
        offsetMs = bestLag.toLong() * COARSE_FRAME_MS,
        score = bestScore,
    )
}

/** Exact overlap duration (ms) between two sorted disjoint interval lists, with [offsetMs] added to [primaryMerged]. */
private fun exactOverlapDuration(
    primaryMerged: List<Interval>,
    refMerged: List<Interval>,
    offsetMs: Long,
): Long {
    var i = 0
    var j = 0
    var overlap = 0L

    while (i < primaryMerged.size && j < refMerged.size) {
        val pStart = primaryMerged[i].start + offsetMs
        val pEnd = primaryMerged[i].end + offsetMs
        val rStart = refMerged[j].start
        val rEnd = refMerged[j].end

        val lo = if (pStart > rStart) pStart else rStart
        val hi = if (pEnd < rEnd) pEnd else rEnd
        if (hi > lo) {
            overlap += hi - lo
        }

        if (pEnd <= rEnd) {
            i++
        } else {
            j++
        }
    }

    return overlap
}

/** Exact duration of [refMerged] falling inside `[rangeStart, rangeEnd]`. */
private fun durationInRange(refMerged: List<Interval>, rangeStart: Long, rangeEnd: Long): Long {
    var lo = 0
    var hi = refMerged.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (refMerged[mid].end <= rangeStart) {
            lo = mid + 1
        } else {
            hi = mid
        }
    }

    var total = 0L
    for (idx in lo until refMerged.size) {
        val interval = refMerged[idx]
        if (interval.start >= rangeEnd) break
        val s = if (interval.start > rangeStart) interval.start else rangeStart
        val e = if (interval.end < rangeEnd) interval.end else rangeEnd
        if (e > s) total += e - s
    }
    return total
}

/** Fraction of primary cue starts that land within [ONSET_TOLERANCE_MS] of any reference cue start. */
private fun onsetMatchRate(primaryStarts: LongArray, refStarts: LongArray, offsetMs: Long): Double {
    if (primaryStarts.isEmpty() || refStarts.isEmpty()) return 0.0

    var j = 0
    var matches = 0

    for (i in primaryStarts.indices) {
        val target = primaryStarts[i] + offsetMs
        while (j < refStarts.size && refStarts[j] < target - ONSET_TOLERANCE_MS) {
            j++
        }
        if (j < refStarts.size && abs(refStarts[j] - target) <= ONSET_TOLERANCE_MS) {
            matches++
        }
    }

    return matches.toDouble() / primaryStarts.size.toDouble()
}

private fun refineOffset(
    primaryCues: List<Interval>,
    refMerged: List<Interval>,
    refStarts: LongArray,
    coarseOffsetMs: Long,
    denominatorMode: DenominatorMode,
): RefinedOffset {
    val primaryMerged = mergeIntervals(primaryCues)
    val fullPrimaryDuration = totalDuration(primaryMerged)
    if (fullPrimaryDuration <= 0L || refMerged.isEmpty()) {
        return RefinedOffset(offsetMs = coarseOffsetMs, confidence = 0.0)
    }

    val primaryStarts = LongArray(primaryCues.size) { primaryCues[it].start }
    val fullRefDuration = totalDuration(refMerged)
    val primaryWindowStart = primaryMerged.first().start
    val primaryWindowEnd = primaryMerged.last().end
    val refWindowStart = refMerged.first().start
    val refWindowEnd = refMerged.last().end

    var bestOffset = coarseOffsetMs
    var bestObjective = -1.0
    var bestJaccard = 0.0

    var delta = -FINE_RADIUS_MS
    while (delta <= FINE_RADIUS_MS) {
        val candidateOffset = coarseOffsetMs + delta
        val overlap = exactOverlapDuration(primaryMerged, refMerged, candidateOffset)
        if (overlap > 0L) {
            val pDuration = if (denominatorMode == DenominatorMode.RefWindow) {
                durationInRange(primaryMerged, refWindowStart - candidateOffset, refWindowEnd - candidateOffset)
            } else {
                fullPrimaryDuration
            }
            val rDuration = if (denominatorMode == DenominatorMode.PrimaryWindow) {
                durationInRange(refMerged, primaryWindowStart + candidateOffset, primaryWindowEnd + candidateOffset)
            } else {
                fullRefDuration
            }
            val denom = pDuration + rDuration - overlap
            if (denom > 0L) {
                val jaccard = overlap.toDouble() / denom.toDouble()
                val onset = onsetMatchRate(primaryStarts, refStarts, candidateOffset)
                val objective = jaccard + ONSET_TIEBREAKER_WEIGHT * onset

                if (
                    objective > bestObjective ||
                    (objective == bestObjective && abs(candidateOffset) < abs(bestOffset))
                ) {
                    bestObjective = objective
                    bestOffset = candidateOffset
                    bestJaccard = jaccard
                }
            }
        }
        delta += FINE_STEP_MS
    }

    return RefinedOffset(offsetMs = bestOffset, confidence = bestJaccard)
}

/** Overlap fraction in `[0, 1]` of a single cue shifted by [offsetMs] against sorted disjoint [refMerged]. */
private fun singleCueOverlapFraction(cue: Interval, offsetMs: Long, refMerged: List<Interval>): Double {
    val start = cue.start + offsetMs
    val end = cue.end + offsetMs
    val duration = end - start
    if (duration <= 0L || refMerged.isEmpty()) return 0.0

    var lo = 0
    var hi = refMerged.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (refMerged[mid].end <= start) {
            lo = mid + 1
        } else {
            hi = mid
        }
    }

    var overlap = 0L
    for (idx in lo until refMerged.size) {
        val ref = refMerged[idx]
        if (ref.start >= end) break
        val s = if (ref.start > start) ref.start else start
        val e = if (ref.end < end) ref.end else end
        if (e > s) overlap += e - s
    }

    return overlap.toDouble() / duration.toDouble()
}

private fun clusterCandidateOffsets(candidates: List<CandidateOffset>): LongArray {
    val sorted = candidates.sortedByDescending { it.weight }
    val clusters = ArrayList<CandidateOffset>()

    for (candidate in sorted) {
        val existing = clusters.firstOrNull { abs(it.offsetMs - candidate.offsetMs) <= CANDIDATE_CLUSTER_MS }
        if (existing != null) {
            existing.weight += candidate.weight
        } else {
            clusters.add(CandidateOffset(candidate.offsetMs, candidate.weight))
        }
    }

    clusters.sortByDescending { it.weight }
    val limit = min(MAX_CANDIDATE_OFFSETS, clusters.size)
    return LongArray(limit) { clusters[it].offsetMs }
}

private fun runSplitDynamicProgramming(
    primaryCues: List<Interval>,
    refMerged: List<Interval>,
    candidateOffsets: LongArray,
): MutableList<CueRun> {
    val n = primaryCues.size
    val k = candidateOffsets.size
    if (n == 0 || k == 0) return mutableListOf()

    var prevScore = DoubleArray(k)
    var currScore = DoubleArray(k)
    val backptr = ShortArray(n * k)

    for (c in 0 until k) {
        prevScore[c] = singleCueOverlapFraction(primaryCues[0], candidateOffsets[c], refMerged)
        backptr[c] = c.toShort()
    }

    for (i in 1 until n) {
        var bestPrevIdx = 0
        var bestPrevVal = prevScore[0]
        for (c in 1 until k) {
            if (prevScore[c] > bestPrevVal) {
                bestPrevVal = prevScore[c]
                bestPrevIdx = c
            }
        }

        val cue = primaryCues[i]
        val rowOffset = i * k
        for (c in 0 until k) {
            val stayScore = prevScore[c]
            val switchScore = bestPrevVal - SPLIT_PENALTY
            val emit = singleCueOverlapFraction(cue, candidateOffsets[c], refMerged)

            if (switchScore > stayScore) {
                currScore[c] = switchScore + emit
                backptr[rowOffset + c] = bestPrevIdx.toShort()
            } else {
                currScore[c] = stayScore + emit
                backptr[rowOffset + c] = c.toShort()
            }
        }

        val tmp = prevScore
        prevScore = currScore
        currScore = tmp
    }

    var bestFinal = 0
    for (c in 1 until k) {
        if (prevScore[c] > prevScore[bestFinal]) {
            bestFinal = c
        }
    }

    val chosen = IntArray(n)
    chosen[n - 1] = bestFinal
    for (i in n - 1 downTo 1) {
        chosen[i - 1] = backptr[i * k + chosen[i]].toInt()
    }

    val runs = mutableListOf<CueRun>()
    var runStart = 0
    for (i in 1..n) {
        if (i == n || chosen[i] != chosen[runStart]) {
            runs.add(
                CueRun(
                    startIdx = runStart,
                    endIdx = i,
                    offsetMs = candidateOffsets[chosen[runStart]],
                ),
            )
            runStart = i
        }
    }

    return runs
}

private fun evaluatePiecewiseConfidence(
    primaryCues: List<Interval>,
    refMerged: List<Interval>,
    runs: List<RefinedRun>,
): Double {
    val shifted = ArrayList<Interval>(primaryCues.size)
    for (run in runs) {
        for (i in run.startIdx until run.endIdx) {
            shifted.add(
                Interval(
                    start = primaryCues[i].start + run.offsetMs,
                    end = primaryCues[i].end + run.offsetMs,
                ),
            )
        }
    }
    shifted.sortWith(compareBy<Interval>({ it.start }, { it.end }))
    val shiftedMerged = mergeIntervals(shifted)
    val overlap = exactOverlapDuration(shiftedMerged, refMerged, 0L)
    val denom = totalDuration(shiftedMerged) + totalDuration(refMerged) - overlap
    return if (denom > 0L) overlap.toDouble() / denom.toDouble() else 0.0
}

/**
 * Aligns a target subtitle track to a reference subtitle track using cue timings only
 * (language-agnostic). Supports both constant-offset alignment and automatic piecewise
 * split-point alignment for mid-episode cuts, commercial breaks, or drift.
 */
fun alignSubtitles(
    primary: List<TimingCue>,
    reference: List<TimingCue>,
    options: AlignSubtitlesOptions = AlignSubtitlesOptions(),
): SubtitleAlignmentResult {
    val mode = options.mode
    val maxOffsetMs = options.maxOffsetMs

    val primaryCues = sanitizeAndSortCues(primary)
    val refCues = sanitizeAndSortCues(reference)

    if (primaryCues.size < MIN_CUES || refCues.size < MIN_CUES) {
        return SubtitleAlignmentResult(offsetMs = 0L, confidence = 0.0, segments = emptyList(), usedSplits = false)
    }

    val primaryMerged = mergeIntervals(primaryCues)
    val refMerged = mergeIntervals(refCues)
    val refStarts = LongArray(refCues.size) { refCues[it].start }

    val originMs = min(primaryMerged.first().start, refMerged.first().start)
    val maxEndMs = max(primaryMerged.last().end, refMerged.last().end)
    val spanMs = maxEndMs - originMs

    if (spanMs <= 0L) {
        return SubtitleAlignmentResult(offsetMs = 0L, confidence = 0.0, segments = emptyList(), usedSplits = false)
    }

    val frameCount = ceil(spanMs.toDouble() / COARSE_FRAME_MS).toInt() + 1
    val primaryTimeline = buildBitTimeline(primaryMerged, originMs, frameCount)
    val refTimeline = buildBitTimeline(refMerged, originMs, frameCount)

    val maxLag = min(ceil(maxOffsetMs.toDouble() / COARSE_FRAME_MS).toInt(), frameCount - 1)
    val isReferencePartial =
        refTimeline.totalActive > 0 && primaryTimeline.totalActive > refTimeline.totalActive * 2.5
    val refStartFrame = max(0, floor((refMerged.first().start - originMs).toDouble() / COARSE_FRAME_MS).toInt())
    val refEndFrame = min(frameCount, ceil((refMerged.last().end - originMs).toDouble() / COARSE_FRAME_MS).toInt())
    val globalDenominatorMode = if (isReferencePartial) DenominatorMode.RefWindow else DenominatorMode.Full
    val globalCoarse = searchCoarseOffset(
        primaryTimeline = primaryTimeline,
        refTimeline = refTimeline,
        minLag = -maxLag,
        maxLag = maxLag,
        windowStartFrame = 0,
        windowEndFrame = frameCount,
        denominatorMode = globalDenominatorMode,
        refWindowStartFrame = refStartFrame,
        refWindowEndFrame = refEndFrame,
    )

    if (globalCoarse.score <= 0.0) {
        return SubtitleAlignmentResult(offsetMs = 0L, confidence = 0.0, segments = emptyList(), usedSplits = false)
    }

    val globalRefined = refineOffset(primaryCues, refMerged, refStarts, globalCoarse.offsetMs, globalDenominatorMode)
    val constantSegment = AlignmentSegment(
        fromOriginalMs = null,
        toOriginalMs = null,
        cueCount = primaryCues.size,
        offsetMs = globalRefined.offsetMs,
        confidence = globalRefined.confidence,
    )

    if (mode == AlignmentMode.Constant || primaryCues.size < MIN_CUES_FOR_SPLITS || isReferencePartial) {
        return SubtitleAlignmentResult(
            offsetMs = globalRefined.offsetMs,
            confidence = globalRefined.confidence,
            segments = listOf(constantSegment),
            usedSplits = false,
        )
    }

    // Stage 2: Windowed candidate offset discovery + split-penalty dynamic programming
    val windowCount = max(2, (primaryCues.size.toDouble() / WINDOW_TARGET_CUES).roundToInt())
    val cuesPerWindow = max(WINDOW_MIN_CUES, ceil(primaryCues.size.toDouble() / windowCount).toInt())
    val rawCandidates = mutableListOf(
        CandidateOffset(offsetMs = globalRefined.offsetMs, weight = globalRefined.confidence * 2.0 + 1.0),
    )

    val localRadiusLag = ceil(LOCAL_SPLIT_SEARCH_RADIUS_MS.toDouble() / COARSE_FRAME_MS).toInt()
    val searchFullRange = globalRefined.confidence < 0.55

    var startIdx = 0
    while (startIdx < primaryCues.size) {
        val endIdx = min(primaryCues.size, startIdx + cuesPerWindow)
        if (endIdx - startIdx < WINDOW_MIN_CUES && startIdx > 0) break

        val wStartFrame = max(0, floor((primaryCues[startIdx].start - originMs).toDouble() / COARSE_FRAME_MS).toInt())
        val wEndFrame = min(frameCount, ceil((primaryCues[endIdx - 1].end - originMs).toDouble() / COARSE_FRAME_MS).toInt())

        val minLocalLag = if (searchFullRange) -maxLag else max(-maxLag, globalCoarse.lag - localRadiusLag)
        val maxLocalLag = if (searchFullRange) maxLag else min(maxLag, globalCoarse.lag + localRadiusLag)

        val localBest = searchCoarseOffset(
            primaryTimeline = primaryTimeline,
            refTimeline = refTimeline,
            minLag = minLocalLag,
            maxLag = maxLocalLag,
            windowStartFrame = wStartFrame,
            windowEndFrame = wEndFrame,
            denominatorMode = DenominatorMode.PrimaryWindow,
        )

        if (localBest.score >= 0.2) {
            val windowSlice = primaryCues.subList(startIdx, endIdx)
            val localRefined = refineOffset(
                primaryCues = windowSlice,
                refMerged = refMerged,
                refStarts = refStarts,
                coarseOffsetMs = localBest.offsetMs,
                denominatorMode = DenominatorMode.PrimaryWindow,
            )
            if (localRefined.confidence >= 0.2) {
                rawCandidates.add(CandidateOffset(offsetMs = localRefined.offsetMs, weight = localRefined.confidence))
            }
        }
        startIdx += cuesPerWindow
    }

    val candidateOffsets = clusterCandidateOffsets(rawCandidates)
    if (candidateOffsets.size <= 1) {
        return SubtitleAlignmentResult(
            offsetMs = globalRefined.offsetMs,
            confidence = globalRefined.confidence,
            segments = listOf(constantSegment),
            usedSplits = false,
        )
    }

    var runs = runSplitDynamicProgramming(primaryCues, refMerged, candidateOffsets)

    // Absorb tiny runs into an adjacent run to prevent noisy micro-splits
    if (runs.size > 1) {
        val filtered = mutableListOf<CueRun>()
        for (i in runs.indices) {
            val run = runs[i]
            if (run.endIdx - run.startIdx < MIN_SEGMENT_CUES) {
                if (filtered.isNotEmpty()) {
                    filtered.last().endIdx = run.endIdx
                } else if (i + 1 < runs.size) {
                    runs[i + 1].startIdx = run.startIdx
                } else {
                    filtered.add(run.copy())
                }
            } else {
                filtered.add(run.copy())
            }
        }
        runs = filtered
    }

    // Refine each run at 20 ms precision and merge adjacent runs with nearly identical offsets
    val refinedRuns = mutableListOf<RefinedRun>()
    for (run in runs) {
        val slice = primaryCues.subList(run.startIdx, run.endIdx)
        val refined = refineOffset(slice, refMerged, refStarts, run.offsetMs, DenominatorMode.PrimaryWindow)
        val prev = refinedRuns.lastOrNull()
        if (prev != null && abs(prev.offsetMs - refined.offsetMs) <= CANDIDATE_CLUSTER_MS) {
            prev.endIdx = run.endIdx
            val mergedSlice = primaryCues.subList(prev.startIdx, prev.endIdx)
            val reRefined = refineOffset(mergedSlice, refMerged, refStarts, prev.offsetMs, DenominatorMode.PrimaryWindow)
            prev.offsetMs = reRefined.offsetMs
            prev.confidence = reRefined.confidence
        } else {
            refinedRuns.add(
                RefinedRun(
                    startIdx = run.startIdx,
                    endIdx = run.endIdx,
                    offsetMs = refined.offsetMs,
                    confidence = refined.confidence,
                ),
            )
        }
    }

    if (refinedRuns.size <= 1) {
        return SubtitleAlignmentResult(
            offsetMs = globalRefined.offsetMs,
            confidence = globalRefined.confidence,
            segments = listOf(constantSegment),
            usedSplits = false,
        )
    }

    val piecewiseConfidence = evaluatePiecewiseConfidence(primaryCues, refMerged, refinedRuns)
    if (piecewiseConfidence < globalRefined.confidence + MIN_SPLIT_CONFIDENCE_GAIN) {
        return SubtitleAlignmentResult(
            offsetMs = globalRefined.offsetMs,
            confidence = globalRefined.confidence,
            segments = listOf(constantSegment),
            usedSplits = false,
        )
    }

    val segments = refinedRuns.mapIndexed { idx, run ->
        val fromOriginalMs = if (idx == 0) {
            null
        } else {
            ((primaryCues[run.startIdx - 1].start + primaryCues[run.startIdx].start) / 2.0).roundToLong()
        }
        val toOriginalMs = if (idx == refinedRuns.lastIndex) {
            null
        } else {
            ((primaryCues[run.endIdx - 1].start + primaryCues[run.endIdx].start) / 2.0).roundToLong()
        }
        AlignmentSegment(
            fromOriginalMs = fromOriginalMs,
            toOriginalMs = toOriginalMs,
            cueCount = run.endIdx - run.startIdx,
            offsetMs = run.offsetMs,
            confidence = run.confidence,
        )
    }

    val dominantSegment = segments.maxByOrNull { it.cueCount } ?: segments.first()

    return SubtitleAlignmentResult(
        offsetMs = dominantSegment.offsetMs,
        confidence = piecewiseConfidence,
        segments = segments,
        usedSplits = true,
    )
}

/** Finds the offset (ms) to apply to a cue with the given original start time. */
fun offsetForOriginalTime(segments: List<AlignmentSegment>, originalStartMs: Long): Long {
    if (segments.isEmpty()) return 0L
    if (segments.size == 1) return segments[0].offsetMs

    for (seg in segments) {
        val lowerBound = seg.fromOriginalMs ?: Long.MIN_VALUE
        val upperBound = seg.toOriginalMs ?: Long.MAX_VALUE
        if (originalStartMs in lowerBound until upperBound) {
            return seg.offsetMs
        }
    }

    val firstStart = segments.first().fromOriginalMs ?: Long.MIN_VALUE
    return if (originalStartMs < firstStart) segments.first().offsetMs else segments.last().offsetMs
}

/** Applies alignment segments to a single cue, clamping start >= 0 and preserving duration. */
fun shiftCueTiming(
    originalStartMs: Long,
    originalEndMs: Long,
    segments: List<AlignmentSegment>,
): TimingCue {
    val offset = offsetForOriginalTime(segments, originalStartMs)
    val duration = max(0L, originalEndMs - originalStartMs)
    val rawStart = originalStartMs + offset
    val shiftedStart = max(0L, rawStart)
    val shiftedEnd = max(shiftedStart, originalEndMs + offset)
    return TimingCue(
        startMs = shiftedStart,
        endMs = if (shiftedStart == 0L && rawStart < 0L) max(shiftedStart, duration) else shiftedEnd,
    )
}
