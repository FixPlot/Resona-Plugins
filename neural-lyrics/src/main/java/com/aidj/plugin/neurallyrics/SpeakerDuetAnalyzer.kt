package com.aidj.plugin.neurallyrics

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

class SpeakerDuetAnalyzer(modelPath: String, threads: Int = 3) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession = OrtSession.SessionOptions().use { opts ->
        opts.setIntraOpNumThreads(threads)
        opts.setInterOpNumThreads(1)
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        opts.setCPUArenaAllocator(true)
        opts.setMemoryPatternOptimization(true)
        env.createSession(modelPath, opts)
    }
    private val inputName: String = session.inputNames.first()

    companion object {
        private const val SR = 16000
        private const val FRAME_LEN = 400
        private const val HOP = 160
        private const val N_FFT = 512
        private const val N_MELS = 80
        private const val MAX_CLIP_SAMPLES = SR * 7 / 2 // 3.5s cap per line
        private val collabRx = Regex("""(?i)(,|&|feat\.?|ft\.?|×|\sx\s|\sи\s|/|\+)""")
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

        private fun fftInPlace(re: FloatArray, im: FloatArray) {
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
        val powSpec = FloatArray(nBins)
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
            fftInPlace(re, im)
            for (k in 0 until nBins) powSpec[k] = re[k] * re[k] + im[k] * im[k]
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
        for (m in 0 until N_MELS) means[m] /= frames
        for (t in 0 until frames) {
            val rowOff = t * N_MELS
            for (m in 0 until N_MELS) out[rowOff + m] -= means[m].toFloat()
        }
        return out to frames
    }

    private fun extractEmbedding(audio: FloatArray, startMs: Long, endMs: Long): FloatArray? {
        val s = ((startMs * SR) / 1000L).toInt().coerceIn(0, audio.size)
        val rawE = ((endMs * SR) / 1000L).toInt().coerceIn(s, audio.size)
        val e = min(rawE, s + MAX_CLIP_SAMPLES)
        if (e - s < SR * 3 / 5) return null
        val (fb, frames) = computeFbank(audio, s, e)
        if (frames < 12) return null
        val shape = longArrayOf(1L, frames.toLong(), N_MELS.toLong())
        val raw = OnnxTensor.createTensor(env, FloatBuffer.wrap(fb), shape).use { t ->
            session.run(mapOf(inputName to t)).use { r ->
                val ot = r[0] as? OnnxTensor ?: return@use null
                val outBuf = ot.floatBuffer
                if (outBuf.remaining() <= 0) null else FloatArray(outBuf.remaining()).also { outBuf.get(it) }
            }
        } ?: return null
        var norm = 0.0
        for (x in raw) norm += x * x
        val inv = (1.0 / sqrt(max(norm, 1e-12))).toFloat()
        for (i in raw.indices) raw[i] *= inv
        return raw
    }

    fun detectDuetRightLines(
        audio: FloatArray,
        lineSpans: List<Pair<Int, Pair<Long, Long>>>,
        artistTag: String = "",
        checkCancel: () -> Unit = {}
    ): Set<Int> {
        val valid = lineSpans.filter { it.second.second - it.second.first >= 750L }
        if (valid.size < 6) return emptySet()

        val looksLikeCollab = collabRx.containsMatchIn(artistTag)
        fun dot(a: FloatArray, b: FloatArray): Float {
            var s = 0f; for (i in a.indices) s += a[i] * b[i]; return s
        }
        fun normVec(v: FloatArray): FloatArray {
            var n = 0.0; for (x in v) n += x * x
            val inv = (1.0 / sqrt(max(n, 1e-12))).toFloat()
            return FloatArray(v.size) { v[it] * inv }
        }

        // Fast probe: exits quickly on solo tracks
        val probeCount = min(valid.size, if (looksLikeCollab) 8 else 6)
        val probeIdx = LinkedHashSet<Int>()
        for (k in 0 until probeCount) {
            val idx = if (probeCount <= 1) 0 else (k * (valid.size - 1)) / (probeCount - 1)
            probeIdx.add(idx)
        }
        val embMap = LinkedHashMap<Int, FloatArray>(valid.size)
        for (vi in probeIdx) {
            checkCancel()
            val (lineIdx, span) = valid[vi]
            runCatching { extractEmbedding(audio, span.first, span.second) }.getOrNull()?.let { embMap[lineIdx] = it }
        }
        val probeList = embMap.values.toList()
        if (probeList.size < 4) return emptySet()

        var probeMinSim = Float.MAX_VALUE
        for (i in probeList.indices) {
            for (j in i + 1 until probeList.size) {
                val sim = dot(probeList[i], probeList[j])
                if (sim < probeMinSim) probeMinSim = sim
            }
        }
        val probeGate = if (looksLikeCollab) 0.56f else 0.36f
        if (probeMinSim > probeGate) return emptySet()

        // Embed up to 26 evenly sampled lines (~2.3x faster than 60)
        val maxEmbeds = 26
        if (valid.size <= maxEmbeds) {
            for ((lineIdx, span) in valid) {
                checkCancel()
                if (lineIdx !in embMap) {
                    runCatching { extractEmbedding(audio, span.first, span.second) }.getOrNull()?.let { embMap[lineIdx] = it }
                }
            }
        } else {
            for (k in 0 until maxEmbeds) {
                checkCancel()
                val (lineIdx, span) = valid[(k * (valid.size - 1)) / (maxEmbeds - 1)]
                if (lineIdx !in embMap) {
                    runCatching { extractEmbedding(audio, span.first, span.second) }.getOrNull()?.let { embMap[lineIdx] = it }
                }
            }
        }
        val embs = valid.mapNotNull { (idx, _) -> embMap[idx]?.let { idx to it } }
        if (embs.size < 6) return emptySet()

        var seedA = 0; var seedB = 1; var minSim = Float.MAX_VALUE
        for (i in embs.indices) {
            for (j in i + 1 until embs.size) {
                val sim = dot(embs[i].second, embs[j].second)
                if (sim < minSim) { minSim = sim; seedA = i; seedB = j }
            }
        }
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
        val minCluster = max(3, (embs.size * 0.18).toInt())
        if (count0 < minCluster || count1 < minCluster) return emptySet()

        val maxCentroidSim = if (looksLikeCollab) 0.58f else 0.44f
        if (dot(c0, c1) > maxCentroidSim) return emptySet()

        var intra = 0.0; var inter = 0.0
        for (i in embs.indices) {
            val e = embs[i].second
            val d0 = dot(e, c0); val d1 = dot(e, c1)
            if (assign[i] == 0) { intra += d0; inter += d1 } else { intra += d1; inter += d0 }
        }
        val sepGap = (intra - inter) / embs.size
        val minSepGap = if (looksLikeCollab) 0.16 else 0.24
        if (sepGap < minSepGap) return emptySet()

        val minClId = if (count0 <= count1) 0 else 1
        var maxRun = 0; var curRun = 0
        for (cl in assign) {
            if (cl == minClId) { curRun++; if (curRun > maxRun) maxRun = curRun } else curRun = 0
        }
        if (maxRun < 2 && sepGap < 0.26) return emptySet()

        val leftCluster = assign[0]
        val smoothed = assign.copyOf()
        repeat(2) {
            for (i in 1 until smoothed.lastIndex) {
                if (smoothed[i - 1] == smoothed[i + 1] && smoothed[i] != smoothed[i - 1]) {
                    val margin = abs(dot(embs[i].second, c0) - dot(embs[i].second, c1))
                    if (margin < 0.22f) smoothed[i] = smoothed[i - 1]
                }
            }
        }
        val clusterByLine = HashMap<Int, Int>(embs.size * 2)
        for (i in embs.indices) clusterByLine[embs[i].first] = smoothed[i]
        val rightSet = HashSet<Int>()
        for (vi in valid.indices) {
            val (lineIdx, span) = valid[vi]
            val cl = clusterByLine[lineIdx] ?: run {
                var pCl = -1; var pDist = Long.MAX_VALUE
                for (k in vi - 1 downTo 0) {
                    val c = clusterByLine[valid[k].first]
                    if (c != null) { pCl = c; pDist = abs(span.first - valid[k].second.first); break }
                }
                var nCl = -1; var nDist = Long.MAX_VALUE
                for (k in vi + 1 until valid.size) {
                    val c = clusterByLine[valid[k].first]
                    if (c != null) { nCl = c; nDist = abs(valid[k].second.first - span.first); break }
                }
                when {
                    pCl >= 0 && pCl == nCl -> pCl
                    pCl >= 0 && nCl >= 0 -> if (pDist <= nDist) pCl else nCl
                    pCl >= 0 -> pCl
                    nCl >= 0 -> nCl
                    else -> leftCluster
                }
            }
            if (cl != leftCluster) rightSet.add(lineIdx)
        }
        return rightSet
    }

    override fun close() = session.close()
}
