package com.aidj.plugin.stems

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object StemAudioDecoder {
    const val TARGET_SR = 44100

    data class StereoAudio(val left: FloatArray, val right: FloatArray, val sampleRate: Int = TARGET_SR) {
        val frames: Int get() = left.size
    }

    fun decodeStereo44k(
        ctx: Context,
        uri: Uri,
        startMs: Long = -1L,
        endMs: Long = -1L
    ): StereoAudio {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                extractor.setDataSource(uri.path!!)
            } else {
                extractor.setDataSource(ctx, uri, null)
            }
            var trackIdx = -1
            var fmt: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) { trackIdx = i; fmt = f; break }
            }
            if (trackIdx < 0 || fmt == null) error("No audio track")
            extractor.selectTrack(trackIdx)

            val windowed = startMs >= 0L && endMs > startMs + 100L
            if (windowed && startMs > 800L) {
                extractor.seekTo(max(0L, startMs - 600L) * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            var srcSr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            val mime = fmt.getString(MediaFormat.KEY_MIME)!!
            val c = MediaCodec.createDecoderByType(mime)
            codec = c
            c.configure(fmt, null, null, 0)
            c.start()

            val estSecs = if (windowed) ((endMs - startMs) / 1000.0 + 2.0) else 240.0
            val initCap = max(44100, (estSecs * TARGET_SR).toInt().coerceAtMost(TARGET_SR * 600))
            var outL = FloatArray(initCap)
            var outR = FloatArray(initCap)
            var outLen = 0

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var srcPos = 0.0
            var step = srcSr.toDouble() / TARGET_SR
            var prevL = 0f; var prevR = 0f
            var hasPrev = false

            val wantStartUs = if (windowed) startMs * 1000L else 0L
            val wantEndUs = if (windowed) endMs * 1000L else Long.MAX_VALUE

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = c.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val buf = c.getInputBuffer(inIdx)!!
                        val sz = extractor.readSampleData(buf, 0)
                        if (sz < 0) {
                            c.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val pts = extractor.sampleTime
                            c.queueInputBuffer(inIdx, 0, sz, pts, 0)
                            extractor.advance()
                            if (windowed && pts > wantEndUs + 600_000L) {
                                inputDone = true
                                val eosIdx = c.dequeueInputBuffer(10_000L)
                                if (eosIdx >= 0) c.queueInputBuffer(eosIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            }
                        }
                    }
                }
                val outIdx = c.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = c.outputFormat
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcSr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            step = srcSr.toDouble() / TARGET_SR
                        }
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                    }
                    outIdx >= 0 -> {
                        val buf = c.getOutputBuffer(outIdx)
                        if (buf != null && info.size > 0) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val sb = buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            val nFrames = sb.remaining() / channels
                            val frameUs = 1_000_000.0 / srcSr
                            val ptsUs = info.presentationTimeUs
                            val endChunkUs = ptsUs + (nFrames * frameUs).toLong()

                            if (!windowed || (endChunkUs >= wantStartUs && ptsUs <= wantEndUs)) {
                                val fStart = if (windowed && ptsUs < wantStartUs) {
                                    ((wantStartUs - ptsUs) / frameUs).toInt().coerceIn(0, nFrames)
                                } else 0
                                val fEnd = if (windowed && endChunkUs > wantEndUs) {
                                    ((wantEndUs - ptsUs) / frameUs).toInt().coerceIn(fStart, nFrames)
                                } else nFrames
                                val count = fEnd - fStart
                                if (count > 0) {
                                    if (srcSr == TARGET_SR) {
                                        if (outLen + count > outL.size) {
                                            val nc = max(outL.size * 2, outLen + count + 65536)
                                            outL = outL.copyOf(nc); outR = outR.copyOf(nc)
                                        }
                                        for (f in fStart until fEnd) {
                                            val b = f * channels
                                            val l = sb.get(b) / 32768f
                                            val r = if (channels >= 2) sb.get(b + 1) / 32768f else l
                                            outL[outLen] = l; outR[outLen] = r; outLen++
                                        }
                                    } else {
                                        val chunkL = FloatArray(count)
                                        val chunkR = FloatArray(count)
                                        for (i in 0 until count) {
                                            val b = (fStart + i) * channels
                                            val l = sb.get(b) / 32768f
                                            val r = if (channels >= 2) sb.get(b + 1) / 32768f else l
                                            chunkL[i] = l; chunkR[i] = r
                                        }
                                        val maxAdd = (count / step).toInt() + 8
                                        if (outLen + maxAdd > outL.size) {
                                            val nc = max(outL.size * 2, outLen + maxAdd + 65536)
                                            outL = outL.copyOf(nc); outR = outR.copyOf(nc)
                                        }
                                        while (srcPos < count - 1) {
                                            val idx = srcPos.toInt()
                                            val frac = (srcPos - idx).toFloat()
                                            val l0 = if (idx < 0 && hasPrev) prevL else chunkL[max(0, idx)]
                                            val r0 = if (idx < 0 && hasPrev) prevR else chunkR[max(0, idx)]
                                            val l1 = chunkL[min(count - 1, idx + 1)]
                                            val r1 = chunkR[min(count - 1, idx + 1)]
                                            outL[outLen] = l0 + (l1 - l0) * frac
                                            outR[outLen] = r0 + (r1 - r0) * frac
                                            outLen++
                                            srcPos += step
                                        }
                                        srcPos -= count
                                        prevL = chunkL[count - 1]; prevR = chunkR[count - 1]; hasPrev = true
                                    }
                                }
                            }
                            if (windowed && ptsUs > wantEndUs + 250_000L) outputDone = true
                        }
                        c.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    }
                }
            }
            return StereoAudio(
                if (outLen == outL.size) outL else outL.copyOf(outLen),
                if (outLen == outR.size) outR else outR.copyOf(outLen),
                TARGET_SR
            )
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    fun writeWavStereo16(file: File, left: FloatArray, right: FloatArray, sampleRate: Int = TARGET_SR) {
        val n = min(left.size, right.size)
        val dataBytes = n * 4
        val tmp = File(file.parentFile, file.name + ".tmp")
        BufferedOutputStream(FileOutputStream(tmp), 65536).use { out ->
            writeWavHeader(out, sampleRate, channels = 2, dataBytes = dataBytes)
            val buf = ByteArray(16384)
            var bi = 0
            for (i in 0 until n) {
                val sl = (left[i].coerceIn(-1f, 1f) * 32767f).roundToInt()
                val sr = (right[i].coerceIn(-1f, 1f) * 32767f).roundToInt()
                buf[bi++] = (sl and 0xFF).toByte()
                buf[bi++] = ((sl shr 8) and 0xFF).toByte()
                buf[bi++] = (sr and 0xFF).toByte()
                buf[bi++] = ((sr shr 8) and 0xFF).toByte()
                if (bi == buf.size) { out.write(buf); bi = 0 }
            }
            if (bi > 0) out.write(buf, 0, bi)
        }
        if (!tmp.renameTo(file)) { tmp.copyTo(file, overwrite = true); tmp.delete() }
    }

    fun writeWavMono16k(file: File, left: FloatArray, right: FloatArray, srcSr: Int = TARGET_SR) {
        val dstSr = 16000
        val nSrc = min(left.size, right.size)
        val step = srcSr.toDouble() / dstSr
        val nDst = max(1, (nSrc / step).toInt())
        val tmp = File(file.parentFile, file.name + ".tmp")
        BufferedOutputStream(FileOutputStream(tmp), 32768).use { out ->
            writeWavHeader(out, dstSr, channels = 1, dataBytes = nDst * 2)
            val buf = ByteArray(16384)
            var bi = 0
            var pos = 0.0
            for (i in 0 until nDst) {
                val idx = pos.toInt().coerceIn(0, nSrc - 1)
                val next = min(nSrc - 1, idx + 1)
                val frac = (pos - idx).toFloat()
                val m0 = 0.5f * (left[idx] + right[idx])
                val m1 = 0.5f * (left[next] + right[next])
                val s = ((m0 + (m1 - m0) * frac).coerceIn(-1f, 1f) * 32767f).roundToInt()
                buf[bi++] = (s and 0xFF).toByte()
                buf[bi++] = ((s shr 8) and 0xFF).toByte()
                if (bi == buf.size) { out.write(buf); bi = 0 }
                pos += step
            }
            if (bi > 0) out.write(buf, 0, bi)
        }
        if (!tmp.renameTo(file)) { tmp.copyTo(file, overwrite = true); tmp.delete() }
    }

    private fun writeWavHeader(out: BufferedOutputStream, sampleRate: Int, channels: Int, dataBytes: Int) {
        val h = ByteArray(44)
        fun putStr(o: Int, s: String) { for (i in s.indices) h[o + i] = s[i].code.toByte() }
        fun putInt(o: Int, v: Int) {
            h[o] = (v and 0xFF).toByte(); h[o + 1] = ((v shr 8) and 0xFF).toByte()
            h[o + 2] = ((v shr 16) and 0xFF).toByte(); h[o + 3] = ((v shr 24) and 0xFF).toByte()
        }
        fun putShort(o: Int, v: Int) { h[o] = (v and 0xFF).toByte(); h[o + 1] = ((v shr 8) and 0xFF).toByte() }
        putStr(0, "RIFF"); putInt(4, 36 + dataBytes); putStr(8, "WAVE")
        putStr(12, "fmt "); putInt(16, 16); putShort(20, 1); putShort(22, channels)
        putInt(24, sampleRate); putInt(28, sampleRate * channels * 2)
        putShort(32, channels * 2); putShort(34, 16)
        putStr(36, "data"); putInt(40, dataBytes)
        out.write(h)
    }
}
