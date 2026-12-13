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
    const val TARGET_SR = 16000
    private const val MAX_SAMPLES = TARGET_SR * 720 // 12 min safety cap

    fun decodeTo16kVocalMono(ctx: Context, uri: Uri): FloatArray {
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
            var out = FloatArray(estSamples)
            var outLen = 0

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }

            // 2nd-order Butterworth HPF ~110 Hz (removes kick/sub-bass before vocal alignment)
            var hpfB0 = 1.0; var hpfB1 = 0.0; var hpfB2 = 0.0; var hpfA1 = 0.0; var hpfA2 = 0.0
            var z1 = 0.0; var z2 = 0.0; var lpf = 0.0; var lpfAlpha = 0.4
            fun updateHpf(sr: Int) {
                val w0 = 2.0 * PI * 160.0 / sr.coerceAtLeast(8000)
                val c = cos(w0); val alpha = sin(w0) / sqrt(2.0)
                val a0 = 1.0 + alpha
                hpfB0 = ((1.0 + c) * 0.5) / a0
                hpfB1 = -(1.0 + c) / a0
                hpfB2 = ((1.0 + c) * 0.5) / a0
                hpfA1 = (-2.0 * c) / a0
                hpfA2 = (1.0 - alpha) / a0
                z1 = 0.0; z2 = 0.0; lpf = 0.0
                val rc = 2.0 * PI * 4600.0
                lpfAlpha = rc / (rc + sr.coerceAtLeast(16000))
            }
            updateHpf(srcSr)

            var step = srcSr.toDouble() / TARGET_SR
            var phase = 0.0
            var prevSample = 0f
            var hasPrev = false

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone && outLen < MAX_SAMPLES) {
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
                        isFloatPcm = of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        if (newSr != srcSr) {
                            srcSr = newSr
                            step = srcSr.toDouble() / TARGET_SR
                            updateHpf(srcSr)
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
                                var mono = 0f
                                if (isFloatPcm) {
                                    for (c in 0 until ch) mono += bb.float
                                } else {
                                    for (c in 0 until ch) mono += (bb.short / 32768f)
                                }
                                mono /= ch.coerceAtLeast(1)
                                // Apply HPF (center vocal emphasis, less sub-bass)
                                val x = mono.toDouble()
                                val y = hpfB0 * x + z1
                                z1 = hpfB1 * x - hpfA1 * y + z2
                                z2 = hpfB2 * x - hpfA2 * y
                                lpf += lpfAlpha * (y - lpf)
                                val cur = lpf.toFloat()

                                if (!hasPrev) {
                                    prevSample = cur; hasPrev = true; continue
                                }
                                while (phase < 1.0 && outLen < MAX_SAMPLES) {
                                    val v = prevSample + (cur - prevSample) * phase.toFloat()
                                    if (outLen == out.size) out = out.copyOf((out.size * 3 / 2).coerceAtMost(MAX_SAMPLES))
                                    out[outLen++] = v
                                    phase += step
                                }
                                phase -= 1.0
                                prevSample = cur
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    }
                }
            }
            val trimmed = if (outLen == out.size) out else out.copyOf(outLen)
            var peak = 0f
            for (v in trimmed) { val a = abs(v); if (a > peak) peak = a }
            if (peak > 0.005f) {
                val gain = (0.92f / peak).coerceAtMost(6f)
                for (i in trimmed.indices) trimmed[i] = (trimmed[i] * gain).coerceIn(-1f, 1f)
            }
            return trimmed
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}
