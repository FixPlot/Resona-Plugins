// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.micr0.cavaalign

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import java.nio.LongBuffer

class CavaAlignModel private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
) : AutoCloseable {

    constructor(modelPath: String, threads: Int = 2) :
        this(OrtEnvironment.getEnvironment(), modelPath, threads)

    constructor(modelBytes: ByteArray, threads: Int = 2) :
        this(OrtEnvironment.getEnvironment(), modelBytes, threads)

    private constructor(env: OrtEnvironment, path: String, threads: Int) :
        this(env, options(threads).use { env.createSession(path, it) })

    private constructor(env: OrtEnvironment, bytes: ByteArray, threads: Int) :
        this(env, options(threads).use { env.createSession(bytes, it) })

    /** Log-probabilities for 16 kHz mono float audio in [-1, 1]; 50 frames per second. */
    fun logProbs(audio: FloatArray, checkCancel: () -> Unit = {}): Emissions {
        val chunks = ArrayList<FloatArray>()
        var totalFrames = 0
        var pos = 0
        while (pos < audio.size) {
            checkCancel()
            val st = maxOf(0, pos - CONTEXT_CHUNKS * CHUNK)
            val end = minOf(audio.size, pos + WINDOW_CHUNKS * CHUNK + 80)
            val x = audio.copyOfRange(st, end)
            OnnxTensor.createTensor(env, FloatBuffer.wrap(x), longArrayOf(1, x.size.toLong())).use { wav ->
                OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(x.size.toLong())), longArrayOf(1)).use { len ->
                    session.run(mapOf("waveform" to wav, "lengths" to len)).use { r ->
                        val lpTensor = r[0] as OnnxTensor
                        val shape = lpTensor.info.shape
                        val tDim = if (shape.size >= 2) shape[1].toInt() else 0
                        val vDim = if (shape.size >= 3) shape[2].toInt() else VOCAB
                        val n = when (val v = r[1].value) {
                            is LongArray -> v[0].toInt()
                            is IntArray -> v[0]
                            else -> tDim
                        }.coerceAtMost(tDim)
                        val skip = (pos - st) / 320
                        val takeEnd = minOf(n, skip + WINDOW_CHUNKS * 32)
                        if (takeEnd > skip && vDim == VOCAB) {
                            val fb = lpTensor.floatBuffer
                            val count = (takeEnd - skip) * VOCAB
                            val buf = FloatArray(count)
                            fb.position(skip * VOCAB)
                            fb.get(buf, 0, count)
                            chunks.add(buf)
                            totalFrames += (takeEnd - skip)
                        }
                    }
                }
            }
            pos += WINDOW_CHUNKS * CHUNK
        }
        if (totalFrames == 0) return Emissions(0, VOCAB)
        val em = Emissions(totalFrames, VOCAB)
        var off = 0
        for (c in chunks) {
            System.arraycopy(c, 0, em.data, off, c.size)
            off += c.size
        }
        return em
    }

    override fun close() = session.close()

    companion object {
        private const val CHUNK = 32 * 320
        private const val WINDOW_CHUNKS = 14
        private const val CONTEXT_CHUNKS = 1
        private const val VOCAB = 29

        private fun options(threads: Int) = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
            setCPUArenaAllocator(true)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setMemoryPatternOptimization(true)
        }
    }
}
