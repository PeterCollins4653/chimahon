package eu.kanade.tachiyomi.ui.player.utils

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * Lightweight ONNX Runtime runner for Silero VAD v5 (`assets/vad/silero_vad.onnx`).
 *
 * Streams raw 16 kHz mono signed 16-bit little-endian PCM in 512-sample (32 ms) frames
 * with the mandatory 64-sample rolling context tail and `[2, 1, 128]` LSTM state.
 * Uses constant memory and frees every native tensor immediately.
 */
internal object SileroVadScorer {

    private const val MODEL_ASSET_PATH = "vad/silero_vad.onnx"
    const val SAMPLE_RATE = 16_000
    const val FRAME_SAMPLES = 512
    const val FRAME_DURATION_MS = 32.0
    private const val CONTEXT_SAMPLES = 64
    private const val WINDOW_SAMPLES = FRAME_SAMPLES + CONTEXT_SAMPLES
    private const val STATE_SIZE = 2 * 1 * 128

    private val sessionLock = Any()

    @Volatile
    private var cachedSession: OrtSession? = null

    private fun getOrCreateSession(context: Context): OrtSession {
        cachedSession?.let { return it }
        synchronized(sessionLock) {
            cachedSession?.let { return it }
            val env = OrtEnvironment.getEnvironment()
            val modelBytes = context.assets.open(MODEL_ASSET_PATH).use { it.readBytes() }
            val options = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            return env.createSession(modelBytes, options).also { cachedSession = it }
        }
    }

    /**
     * Streams a raw 16 kHz mono s16le PCM file through Silero VAD v5 and returns
     * timestamped speech probabilities starting at [windowStartMs].
     */
    fun scorePcmFile(
        context: Context,
        pcmFile: File,
        windowStartMs: Double,
        isCancelled: () -> Boolean = { false },
    ): List<SpeechProbabilityFrame> {
        val env = OrtEnvironment.getEnvironment()
        val session = getOrCreateSession(context)

        val stateBuffer = FloatArray(STATE_SIZE)
        val contextBuffer = FloatArray(CONTEXT_SAMPLES)
        val windowBuffer = FloatArray(WINDOW_SAMPLES)
        val byteChunk = ByteArray(FRAME_SAMPLES * 2)
        val frames = ArrayList<SpeechProbabilityFrame>(3_000)

        val srTensor = OnnxTensor.createTensor(
            env,
            LongBuffer.wrap(longArrayOf(SAMPLE_RATE.toLong())),
            longArrayOf(1L),
        )

        srTensor.use { sr ->
            BufferedInputStream(FileInputStream(pcmFile), 32 * 1024).use { input ->
                var frameIndex = 0
                while (!isCancelled()) {
                    var readTotal = 0
                    while (readTotal < byteChunk.size) {
                        val n = input.read(byteChunk, readTotal, byteChunk.size - readTotal)
                        if (n <= 0) break
                        readTotal += n
                    }
                    if (readTotal < byteChunk.size) break

                    System.arraycopy(contextBuffer, 0, windowBuffer, 0, CONTEXT_SAMPLES)
                    for (i in 0 until FRAME_SAMPLES) {
                        val lo = byteChunk[i * 2].toInt() and 0xFF
                        val hi = byteChunk[i * 2 + 1].toInt()
                        val sample = ((hi shl 8) or lo).toShort()
                        windowBuffer[CONTEXT_SAMPLES + i] = sample / 32768.0f
                    }

                    val prob = OnnxTensor.createTensor(
                        env,
                        FloatBuffer.wrap(windowBuffer),
                        longArrayOf(1L, WINDOW_SAMPLES.toLong()),
                    ).use { inputTensor ->
                        OnnxTensor.createTensor(
                            env,
                            FloatBuffer.wrap(stateBuffer),
                            longArrayOf(2L, 1L, 128L),
                        ).use { stateTensor ->
                            val inputs = mapOf(
                                "input" to inputTensor,
                                "state" to stateTensor,
                                "sr" to sr,
                            )
                            session.run(inputs).use { outputs ->
                                val outTensor = (outputs.get("output").orElse(null) ?: outputs[0]) as OnnxTensor
                                val raw = outTensor.floatBuffer.get(0).toDouble()
                                val nextState = (
                                    outputs.get("stateN").orElse(null)
                                        ?: outputs.get("state").orElse(null)
                                        ?: outputs[1]
                                    ) as OnnxTensor
                                val nextBuf = nextState.floatBuffer
                                nextBuf.rewind()
                                nextBuf.get(stateBuffer)
                                if (raw.isFinite()) raw.coerceIn(0.0, 1.0) else 0.0
                            }
                        }
                    }

                    System.arraycopy(
                        windowBuffer,
                        WINDOW_SAMPLES - CONTEXT_SAMPLES,
                        contextBuffer,
                        0,
                        CONTEXT_SAMPLES,
                    )

                    frames.add(
                        SpeechProbabilityFrame(
                            timeMs = windowStartMs + frameIndex * FRAME_DURATION_MS,
                            probability = prob,
                        ),
                    )
                    frameIndex++
                }
            }
        }

        return frames
    }
}
