package com.aidj.plugin.neurallyrics

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

object AudioDecoder {
    data class DecodedAudio(val vocal: FloatArray, val rawMid: FloatArray?)
    const val TARGET_SR = 16000
    private const val MAX_SAMPLES = TARGET_SR * 720 // 12 min safety cap
    private const val STFT_N = 512
    private const val STFT_HOP = 256
    private val sqrtHann = FloatArray(STFT_N) { i ->
        sqrt(0.5 - 0.5 * cos(2.0 * PI * i / STFT_N)).toFloat()
    }

    fun decodeTo16kVocalMono(ctx: Context, uri: Uri): FloatArray = decodeTo16kVocalPair(ctx, uri).vocal

    fun decodeTo16kVocalPair(ctx: Context, uri: Uri, isIsolatedVocal: Boolean = false, checkCancel: () -> Unit = {}): DecodedAudio {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(ctx, uri, null)
            var trackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    trackIdx = i; format = f; break
                }
            }
            if (trackIdx < 0 || format == null) error("No audio track")
            extractor.selectTrack(trackIdx)

            val mime = format.getString(MediaFormat.KEY_MIME) ?: error("Missing MIME")
            var srcSr = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var ch = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            var isFloatPcm = format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT

            val durUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            val estSamples = ((durUs / 1_000_000.0) * TARGET_SR).toInt().coerceIn(TARGET_SR * 10, MAX_SAMPLES)
            var mid = FloatArray(estSamples)
            var side: FloatArray? = if (!isIsolatedVocal && ch >= 2) FloatArray(estSamples) else null
            var outLen = 0

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }

            // 160 Hz Butterworth HPF + ~4.6 kHz LPF on both Mid and Side
            var hpfB0 = 1.0; var hpfB1 = 0.0; var hpfB2 = 0.0; var hpfA1 = 0.0; var hpfA2 = 0.0
            var z1m = 0.0; var z2m = 0.0; var lpfM = 0.0
            var z1s = 0.0; var z2s = 0.0; var lpfS = 0.0
            var lpfAlpha = 0.4
            fun updateFilters(sr: Int) {
                val safeSr = sr.coerceAtLeast(8000)
                val w0 = 2.0 * PI * (if (isIsolatedVocal) 80.0 else 160.0) / safeSr
                val c = cos(w0); val alpha = sin(w0) / sqrt(2.0)
                val a0 = 1.0 + alpha
                hpfB0 = ((1.0 + c) * 0.5) / a0
                hpfB1 = -(1.0 + c) / a0
                hpfB2 = ((1.0 + c) * 0.5) / a0
                hpfA1 = (-2.0 * c) / a0
                hpfA2 = (1.0 - alpha) / a0
                z1m = 0.0; z2m = 0.0; lpfM = 0.0
                z1s = 0.0; z2s = 0.0; lpfS = 0.0
                val rc = 2.0 * PI * 4600.0
                lpfAlpha = if (isIsolatedVocal) 1.0 else rc / (rc + sr.coerceAtLeast(16000))
            }
            updateFilters(srcSr)

            var step = srcSr.toDouble() / TARGET_SR
            var phase = 0.0
            var prevM = 0f; var prevS = 0f
            var hasPrev = false

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            var iter = 0
            while (!outputDone && outLen < MAX_SAMPLES) {
                if ((++iter and 15) == 0) checkCancel()
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, n, extractor.sampleTime.coerceAtLeast(0L), 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        val newSr = if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) of.getInteger(MediaFormat.KEY_SAMPLE_RATE) else srcSr
                        ch = if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) of.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else ch
                        if (!isIsolatedVocal && ch >= 2 && side == null) side = FloatArray(mid.size)
                        isFloatPcm = of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        if (newSr != srcSr) {
                            srcSr = newSr
                            step = srcSr.toDouble() / TARGET_SR
                            updateFilters(srcSr)
                        }
                    }
                    outIdx >= 0 -> {
                        if (info.size > 0) {
                            val bb = codec.getOutputBuffer(outIdx)!!.duplicate().apply {
                                position(info.offset); limit(info.offset + info.size)
                                order(ByteOrder.LITTLE_ENDIAN)
                            }
                            val bytesPerSample = if (isFloatPcm) 4 else 2
                            val frameStride = bytesPerSample * ch.coerceAtLeast(1)
                            val frames = info.size / frameStride
                            for (f in 0 until frames) {
                                val mVal: Float
                                val sVal: Float
                                if (isFloatPcm) {
                                    if (ch >= 2) {
                                        val l = bb.float; val r = bb.float
                                        for (c in 2 until ch) bb.float
                                        mVal = 0.5f * (l + r); sVal = 0.5f * (l - r)
                                    } else {
                                        mVal = bb.float; sVal = 0f
                                    }
                                } else {
                                    if (ch >= 2) {
                                        val l = bb.short / 32768f; val r = bb.short / 32768f
                                        for (c in 2 until ch) bb.short
                                        mVal = 0.5f * (l + r); sVal = 0.5f * (l - r)
                                    } else {
                                        mVal = bb.short / 32768f; sVal = 0f
                                    }
                                }

                                val xm = mVal.toDouble()
                                val ym = hpfB0 * xm + z1m
                                z1m = hpfB1 * xm - hpfA1 * ym + z2m
                                z2m = hpfB2 * xm - hpfA2 * ym
                                lpfM += lpfAlpha * (ym - lpfM)
                                val curM = lpfM.toFloat()

                                var curS = 0f
                                if (side != null) {
                                    val xs = sVal.toDouble()
                                    val ys = hpfB0 * xs + z1s
                                    z1s = hpfB1 * xs - hpfA1 * ys + z2s
                                    z2s = hpfB2 * xs - hpfA2 * ys
                                    lpfS += lpfAlpha * (ys - lpfS)
                                    curS = lpfS.toFloat()
                                }

                                if (!hasPrev) {
                                    prevM = curM; prevS = curS; hasPrev = true; continue
                                }
                                while (phase < 1.0 && outLen < MAX_SAMPLES) {
                                    val ph = phase.toFloat()
                                    if (outLen == mid.size) {
                                        val nextSz = (mid.size * 3 / 2).coerceAtMost(MAX_SAMPLES)
                                        mid = mid.copyOf(nextSz)
                                        side = side?.copyOf(nextSz)
                                    }
                                    mid[outLen] = prevM + (curM - prevM) * ph
                                    side?.set(outLen, prevS + (curS - prevS) * ph)
                                    outLen++
                                    phase += step
                                }
                                phase -= 1.0
                                prevM = curM; prevS = curS
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    }
                }
            }
            val trimmedMid = if (outLen == mid.size) mid else mid.copyOf(outLen)
            val trimmedSide = side?.let { if (outLen == it.size) it else it.copyOf(outLen) }
            val vocal = if (trimmedSide != null) applySpectralCenterMask(trimmedMid, trimmedSide) else trimmedMid
            val rawMid = if (vocal !== trimmedMid) trimmedMid else null
            normalizePeak(vocal)
            if (rawMid != null) normalizePeak(rawMid)
            return DecodedAudio(vocal, rawMid)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun normalizePeak(arr: FloatArray) {
        var peak = 0f
        for (v in arr) { val a = abs(v); if (a > peak) peak = a }
        if (peak > 0.005f) {
            val gain = (0.92f / peak).coerceAtMost(6f)
            for (i in arr.indices) arr[i] = (arr[i] * gain).coerceIn(-1f, 1f)
        }
    }

    private fun applySpectralCenterMask(mid: FloatArray, side: FloatArray): FloatArray {
        if (mid.size < STFT_N * 2) return mid
        var mSq = 0.0; var sSq = 0.0
        for (i in mid.indices step 4) {
            val m = mid[i].toDouble(); val s = side[i].toDouble()
            mSq += m * m; sSq += s * s
        }
        if (mSq < 1e-8 || sSq < mSq * 0.012) return mid

        val out = FloatArray(mid.size)
        val mRe = FloatArray(STFT_N); val mIm = FloatArray(STFT_N)
        val sRe = FloatArray(STFT_N); val sIm = FloatArray(STFT_N)
        val half = STFT_N / 2
        var pos = 0
        while (pos + STFT_N <= mid.size) {
            for (i in 0 until STFT_N) {
                val w = sqrtHann[i]
                mRe[i] = mid[pos + i] * w; mIm[i] = 0f
                sRe[i] = side[pos + i] * w; sIm[i] = 0f
            }
            fftInPlace(mRe, mIm, false)
            fftInPlace(sRe, sIm, false)
            for (k in 0..half) {
                val mp = mRe[k] * mRe[k] + mIm[k] * mIm[k]
                val sp = sRe[k] * sRe[k] + sIm[k] * sIm[k]
                val g = ((mp - 0.85f * sp) / (mp + 0.15f * sp + 1e-9f)).coerceIn(0.22f, 1.0f)
                mRe[k] *= g; mIm[k] *= g
                if (k in 1 until half) {
                    mRe[STFT_N - k] = mRe[k]; mIm[STFT_N - k] = -mIm[k]
                }
            }
            fftInPlace(mRe, mIm, true)
            for (i in 0 until STFT_N) out[pos + i] += mRe[i] * sqrtHann[i]
            pos += STFT_HOP
        }
        for (i in 0 until STFT_HOP) out[i] = mid[i]
        val tailStart = (pos - STFT_HOP + STFT_HOP).coerceAtLeast(STFT_HOP)
        for (i in tailStart until mid.size) out[i] = mid[i]
        return out
    }

    private fun fftInPlace(re: FloatArray, im: FloatArray, inverse: Boolean) {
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
            val ang = (if (inverse) 2.0 else -2.0) * PI / len
            val wRe = cos(ang).toFloat(); val wIm = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var uRe = 1f; var uIm = 0f
                val h = len shr 1
                for (k in 0 until h) {
                    val a = i + k; val b = a + h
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
        if (inverse) {
            val inv = 1f / n
            for (i in 0 until n) re[i] *= inv
        }
    }
}
