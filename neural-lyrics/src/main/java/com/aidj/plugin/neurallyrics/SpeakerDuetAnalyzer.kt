package com.aidj.plugin.neurallyrics

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

class SpeakerDuetAnalyzer(modelPath: String, threads: Int = 2) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession = env.createSession(
        modelPath,
        OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setCPUArenaAllocator(false)
        }
    )
    private val inputName: String = session.inputNames.first()

    companion object {
        private const val SR = 16000
        private const val FRAME_LEN = 400
        private const val HOP = 160
        private const val N_FFT = 512
        private const val N_MELS = 80
        private val poveyWin = FloatArray(FRAME_LEN) { i ->
            (0.5 - 0.5 * cos(2.0 * PI * i / (FRAME_LEN - 1))).pow(0.85).toFloat()
        }
        private val melBank: Array<FloatArray> by lazy { buildMelBank() }

        private fun hzToMel(hz: Double) = 1127.0 * ln(1.0 + hz / 700.0)
        private fun melToHz(m: Double) = 700.0 * (kotlin.math.exp(m / 1127.0) - 1.0)

        private fun buildMelBank(): Array<FloatArray> {
            val nBins = N_FFT / 2 + 1
            val mLo = hzToMel(20.0); val mHi = hzToMel(7600.0)
            val pts = DoubleArray(N_MELS + 2) { i -> melToHz(mLo + (mHi - mLo) * i / (N_MELS + 1)) }
            val bins = DoubleArray(N_MELS + 2) { i -> pts[i] * N_FFT / SR }
            return Array(N_MELS) { m ->
                val f = FloatArray(nBins)
                val l = bins[m]; val c = bins[m + 1]; val r = bins[m + 2]
                for (k in 0 until nBins) {
                    val v = when {
                        k < l || k > r -> 0.0
                        k <= c -> (k - l) / max(1e-6, c - l)
                        else -> (r - k) / max(1e-6, r - c)
                    }
                    f[k] = v.toFloat()
                }
                f
            }
        }

        private fun fftMagSq(re: FloatArray, im: FloatArray) {
            val n = re.size
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
                j = j xor bit
                if (i < j) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }
            var len = 2
            while (len <= n) {
                val ang = -2.0 * PI / len
                val wRe = cos(ang).toFloat(); val wIm = sin(ang).toFloat()
                var i = 0
                while (i < n) {
                    var uRe = 1f; var uIm = 0f
                    val half = len shr 1
                    for (k in 0 until half) {
                        val a = i + k; val b = a + half
                        val vRe = re[b] * uRe - im[b] * uIm
                        val vIm = re[b] * uIm + im[b] * uRe
                        re[b] = re[a] - vRe; im[b] = im[a] - vIm
                        re[a] += vRe; im[a] += vIm
                        val nRe = uRe * wRe - uIm * wIm
                        uIm = uRe * wIm + uIm * wRe; uRe = nRe
                    }
                    i += len
                }
                len = len shl 1
            }
        }
    }

    private fun computeFbank(audio: FloatArray, start: Int, end: Int): Pair<FloatArray, Int> {
        val len = end - start
        val frames = ((len - FRAME_LEN) / HOP + 1).coerceAtLeast(0)
        if (frames < 12) return FloatArray(0) to 0
        val out = FloatArray(frames * N_MELS)
        val re = FloatArray(N_FFT); val im = FloatArray(N_FFT)
        val nBins = N_FFT / 2 + 1
        val means = DoubleArray(N_MELS)

        for (t in 0 until frames) {
            val base = start + t * HOP
            re.fill(0f); im.fill(0f)
            var prev = audio[base]
            for (i in 0 until FRAME_LEN) {
                val cur = audio[base + i]
                val pe = if (i == 0) cur else (cur - 0.97f * prev)
                prev = cur
                re[i] = pe * poveyWin[i]
            }
            fftMagSq(re, im)
            val powSpec = FloatArray(nBins) { k -> re[k] * re[k] + im[k] * im[k] }
            val rowOff = t * N_MELS
            for (m in 0 until N_MELS) {
                val bank = melBank[m]
                var e = 0.0
                for (k in 0 until nBins) {
                    val w = bank[k]
                    if (w > 0f) e += powSpec[k] * w
                }
                val lv = ln(max(e, 1e-10))
                out[rowOff + m] = lv.toFloat()
                means[m] += lv
            }
        }
        // CMN (per-utterance mean normalization required by 3D-Speaker CAM++)
        for (m in 0 until N_MELS) means[m] /= frames
        for (t in 0 until frames) {
            val rowOff = t * N_MELS
            for (m in 0 until N_MELS) out[rowOff + m] -= means[m].toFloat()
        }
        return out to frames
    }

    private fun extractEmbedding(audio: FloatArray, startMs: Long, endMs: Long): FloatArray? {
        val s = ((startMs * SR) / 1000L).toInt().coerceIn(0, audio.size)
        val e = ((endMs * SR) / 1000L).toInt().coerceIn(s, audio.size)
        if (e - s < SR / 2) return null
        val (fb, frames) = computeFbank(audio, s, e)
        if (frames < 12) return null
        val shape = longArrayOf(1L, frames.toLong(), N_MELS.toLong())
        val raw = OnnxTensor.createTensor(env, FloatBuffer.wrap(fb), shape).use { t ->
            session.run(mapOf(inputName to t)).use { r ->
                when (val v = r[0].value) {
                    is Array<*> -> (v[0] as? FloatArray)?.copyOf()
                    is FloatArray -> v.copyOf()
                    else -> null
                }
            }
        } ?: return null
        var norm = 0.0
        for (x in raw) norm += x * x
        val inv = (1.0 / sqrt(max(norm, 1e-12))).toFloat()
        for (i in raw.indices) raw[i] *= inv
        return raw
    }

    /** Returns map of lineIndex -> true if RIGHT vocalist, or emptyMap if solo / uncertain. */
    fun detectDuetRightLines(audio: FloatArray, lineSpans: List<Pair<Int, Pair<Long, Long>>>): Set<Int> {
        if (lineSpans.size < 6) return emptySet()
        val embs = ArrayList<Pair<Int, FloatArray>>()
        for ((idx, span) in lineSpans) {
            if (span.second - span.first < 650L) continue
            runCatching { extractEmbedding(audio, span.first, span.second) }.getOrNull()?.let { embs.add(idx to it) }
        }
        if (embs.size < 6) return emptySet()

        fun dot(a: FloatArray, b: FloatArray): Float {
            var s = 0f; for (i in a.indices) s += a[i] * b[i]; return s
        }
        fun normVec(v: FloatArray): FloatArray {
            var n = 0.0; for (x in v) n += x * x
            val inv = (1.0 / sqrt(max(n, 1e-12))).toFloat()
            return FloatArray(v.size) { v[it] * inv }
        }

        // Seed 2 centroids with farthest pair
        var seedA = 0; var seedB = 1; var minSim = Float.MAX_VALUE
        for (i in embs.indices) {
            for (j in i + 1 until embs.size) {
                val sim = dot(embs[i].second, embs[j].second)
                if (sim < minSim) { minSim = sim; seedA = i; seedB = j }
            }
        }
        if (minSim > 0.55f) return emptySet()

        val dim = embs[0].second.size
        var c0 = embs[seedA].second.copyOf()
        var c1 = embs[seedB].second.copyOf()
        val assign = IntArray(embs.size)

        repeat(14) {
            val s0 = FloatArray(dim); val s1 = FloatArray(dim)
            var n0 = 0; var n1 = 0
            for (i in embs.indices) {
                val e = embs[i].second
                val cl = if (dot(e, c0) >= dot(e, c1)) 0 else 1
                assign[i] = cl
                if (cl == 0) { n0++; for (d in 0 until dim) s0[d] += e[d] }
                else { n1++; for (d in 0 until dim) s1[d] += e[d] }
            }
            if (n0 == 0 || n1 == 0) return emptySet()
            c0 = normVec(s0); c1 = normVec(s1)
        }

        val count0 = assign.count { it == 0 }
        val count1 = assign.size - count0
        val minCluster = max(2, (embs.size * 0.14).toInt())
        if (count0 < minCluster || count1 < minCluster) return emptySet()

        val centroidSim = dot(c0, c1)
        if (centroidSim > 0.58f) return emptySet()

        var intra = 0.0; var inter = 0.0
        for (i in embs.indices) {
            val e = embs[i].second
            val d0 = dot(e, c0); val d1 = dot(e, c1)
            if (assign[i] == 0) { intra += d0; inter += d1 } else { intra += d1; inter += d0 }
        }
        val sepGap = (intra - inter) / embs.size
        if (sepGap < 0.16) return emptySet()

        // First vocalist chronologically is LEFT; the other is RIGHT
        val leftCluster = assign[0]
        // Smooth isolated 1-line flips with weak margin
        val smoothed = assign.copyOf()
        for (i in 1 until smoothed.lastIndex) {
            if (smoothed[i - 1] == smoothed[i + 1] && smoothed[i] != smoothed[i - 1]) {
                val e = embs[i].second
                val margin = kotlin.math.abs(dot(e, c0) - dot(e, c1))
                if (margin < 0.12f) smoothed[i] = smoothed[i - 1]
            }
        }
        val rightSet = HashSet<Int>()
        for (i in embs.indices) if (smoothed[i] != leftCluster) rightSet.add(embs[i].first)
        return rightSet
    }

    override fun close() = session.close()
}
