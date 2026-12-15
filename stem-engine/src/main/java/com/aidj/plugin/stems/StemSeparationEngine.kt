package com.aidj.plugin.stems

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

object StemSeparationEngine {
    private const val MAX_CACHE_BYTES = 600L * 1024L * 1024L
    private const val IDLE_UNLOAD_MS = 60_000L

    data class ModelSpec(
        val id: String,
        val label: String,
        val assetFile: String,
        val nFft: Int,
        val hop: Int,
        val dimF: Int,
        val dimT: Int,
        val compensate: Float,
        val primaryIsVocals: Boolean,
        val sizeMb: Float
    )

    data class SeparateResult(
        val vocalsFile: File?,
        val instFile: File?,
        val modelId: String,
        val sampleRate: Int,
        val channels: Int,
        val cached: Boolean,
        val elapsedMs: Long
    )

    private val modelLock = Any()
    private val idleScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "StemIdleUnload").apply { isDaemon = true }
    }
    @Volatile private var unloadFuture: ScheduledFuture<*>? = null
    @Volatile private var activeModelId: String? = null
    @Volatile private var activeSpec: ModelSpec? = null
    @Volatile private var activeSession: OrtSession? = null
    @Volatile private var activeInputName: String = "input"
    @Volatile private var cachedSpecs: Map<String, ModelSpec>? = null
    private var activeRuns = 0
    private var pendingRelease = false

    private fun releaseSessionLocked() {
        unloadFuture?.cancel(false)
        unloadFuture = null
        runCatching { activeSession?.close() }
        activeSession = null
        activeModelId = null
        activeSpec = null
    }

    fun releaseSession() = synchronized(modelLock) {
        if (activeRuns > 0) {
            pendingRelease = true
            return
        }
        releaseSessionLocked()
    }

    private fun beginRun() = synchronized(modelLock) {
        activeRuns++
        unloadFuture?.cancel(false)
        unloadFuture = null
    }

    private fun endRun() = synchronized(modelLock) {
        activeRuns = (activeRuns - 1).coerceAtLeast(0)
        if (activeRuns == 0) {
            if (pendingRelease) {
                pendingRelease = false
                releaseSessionLocked()
            } else {
                unloadFuture?.cancel(false)
                unloadFuture = idleScheduler.schedule({ releaseSession() }, IDLE_UNLOAD_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    fun loadManifest(ctx: Context): Map<String, ModelSpec> {
        cachedSpecs?.let { return it }
        val map = LinkedHashMap<String, ModelSpec>()
        runCatching {
            val raw = ctx.assets.open("models/manifest.json").bufferedReader().use { it.readText() }
            val arr = JSONObject(raw).optJSONArray("models") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.getString("id")
                map[id] = ModelSpec(
                    id = id,
                    label = o.optString("label", id),
                    assetFile = o.getString("file"),
                    nFft = o.getInt("n_fft"),
                    hop = o.optInt("hop", 1024),
                    dimF = o.getInt("dim_f"),
                    dimT = o.getInt("dim_t"),
                    compensate = o.optDouble("compensate", 1.035).toFloat(),
                    primaryIsVocals = o.optString("primary_stem", "Vocals").equals("Vocals", ignoreCase = true),
                    sizeMb = o.optDouble("size_mb", 0.0).toFloat()
                )
            }
        }
        if (map.isNotEmpty()) cachedSpecs = map
        return map
    }

    fun modelsJson(ctx: Context): String {
        val arr = JSONArray()
        for (m in loadManifest(ctx).values) {
            arr.put(JSONObject().apply {
                put("id", m.id); put("label", m.label); put("sizeMb", m.sizeMb)
                put("nFft", m.nFft); put("primaryVocals", m.primaryIsVocals)
            })
        }
        return arr.toString()
    }

    fun statusSummary(ctx: Context): String {
        val specs = loadManifest(ctx)
        if (specs.isEmpty()) return "Модели не найдены в APK"
        return specs.values.joinToString("\n") {
            "• ${it.id.uppercase()}: ${it.label} (${"%.1f".format(it.sizeMb)} MB, FFT ${it.nFft})"
        }
    }

    private fun cacheDir(ctx: Context): File = File(ctx.cacheDir, "stems_wav").apply { mkdirs() }

    fun cacheStats(ctx: Context): Pair<Int, Long> {
        val files = cacheDir(ctx).listFiles { f -> f.isFile && f.name.endsWith(".wav") } ?: return 0 to 0L
        return files.size to files.sumOf { it.length() }
    }

    fun clearCache(ctx: Context): Int {
        var n = 0
        cacheDir(ctx).listFiles()?.forEach { if (it.isFile && it.delete()) n++ }
        return n
    }

    private fun trimCacheLru(ctx: Context) {
        val dir = cacheDir(ctx)
        val now = System.currentTimeMillis()
        dir.listFiles { f -> f.isFile && f.name.endsWith(".tmp") && now - f.lastModified() > 600_000L }?.forEach { it.delete() }
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".wav") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_CACHE_BYTES) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= MAX_CACHE_BYTES * 8 / 10) break
            val sz = f.length()
            if (f.delete()) total -= sz
        }
    }

    private fun ensureSession(ctx: Context, requestedModel: String): Pair<ModelSpec, OrtSession> = synchronized(modelLock) {
        unloadFuture?.cancel(false)
        val specs = loadManifest(ctx)
        val spec = specs[requestedModel] ?: specs["fast"] ?: specs.values.firstOrNull()
            ?: error("No MDX-Net models found in assets")
        val cur = activeSession
        if (cur != null && activeModelId == spec.id && activeSpec != null) {
            return@synchronized activeSpec!! to cur
        }
        runCatching { cur?.close() }
        activeSession = null
        activeModelId = null

        val dir = File(ctx.filesDir, "models").apply { mkdirs() }
        val dst = File(dir, spec.assetFile)
        val assetSize = runCatching { ctx.assets.openFd("models/${spec.assetFile}").use { it.length } }.getOrDefault(-1L)
        if (!dst.exists() || (assetSize > 0L && dst.length() != assetSize) || dst.length() < 1_000_000L) {
            val tmp = File(dir, "${spec.assetFile}.tmp")
            try {
                ctx.assets.open("models/${spec.assetFile}").use { inp ->
                    tmp.outputStream().use { out -> inp.copyTo(out, 65536) }
                }
                if (!tmp.renameTo(dst)) { tmp.copyTo(dst, overwrite = true); tmp.delete() }
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            }
        }

        // 2 threads match big.LITTLE performance cores on mid-range mobile CPUs without big-core contention
        val threads = Runtime.getRuntime().availableProcessors().coerceAtMost(2).coerceAtLeast(1)
        val env = OrtEnvironment.getEnvironment()
        val sess = OrtSession.SessionOptions().use { opts ->
            opts.setIntraOpNumThreads(threads)
            opts.setInterOpNumThreads(1)
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setCPUArenaAllocator(true)
            opts.setMemoryPatternOptimization(true)
            env.createSession(dst.absolutePath, opts)
        }
        activeInputName = sess.inputNames.first()
        activeSession = sess
        activeModelId = spec.id
        activeSpec = spec
        spec to sess
    }

    private fun sha1Short(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    fun separate(
        ctx: Context,
        audioUri: Uri,
        modelId: String = "fast",
        startMs: Long = -1L,
        endMs: Long = -1L,
        wantVocals: Boolean = true,
        wantInst: Boolean = true,
        vocalsOnly16k: Boolean = false,
        cacheKey: String = "",
        checkCancel: () -> Unit = {},
        onProgress: (Float) -> Unit
    ): SeparateResult {
        val t0 = System.currentTimeMillis()
        val specs = loadManifest(ctx)
        val spec = specs[modelId] ?: specs["fast"] ?: specs.values.firstOrNull() ?: error("No models")
        val keySeed = "${cacheKey.ifBlank { audioUri.toString() }}|${spec.id}|$startMs|$endMs|${if (vocalsOnly16k) "16k" else "44k"}"
        val tag = sha1Short(keySeed)
        val cDir = cacheDir(ctx)
        val vocFile = if (wantVocals || vocalsOnly16k) File(cDir, "s_${tag}_voc.wav") else null
        val instFile = if (wantInst && !vocalsOnly16k) File(cDir, "s_${tag}_inst.wav") else null

        val vocReady = vocFile == null || (vocFile.exists() && vocFile.length() > 1024L)
        val instReady = instFile == null || (instFile.exists() && instFile.length() > 1024L)
        if (vocReady && instReady) {
            vocFile?.setLastModified(System.currentTimeMillis())
            instFile?.setLastModified(System.currentTimeMillis())
            onProgress(1f)
            return SeparateResult(
                vocalsFile = vocFile, instFile = instFile, modelId = spec.id,
                sampleRate = if (vocalsOnly16k) 16000 else StemAudioDecoder.TARGET_SR,
                channels = if (vocalsOnly16k) 1 else 2,
                cached = true, elapsedMs = System.currentTimeMillis() - t0
            )
        }

        beginRun()
        try {
            checkCancel()
            onProgress(0.04f)
            val audio = StemAudioDecoder.decodeStereo44k(ctx, audioUri, startMs, endMs, checkCancel)
            val totalN = audio.frames
            if (totalN < 4410) error("Audio too short ($totalN samples)")

            checkCancel()
            onProgress(0.12f)
            val (loadedSpec, session) = ensureSession(ctx, spec.id)
            val (primL, primR) = runMdxChunks(loadedSpec, session, audio.left, audio.right, checkCancel) { p ->
                onProgress(0.14f + p * 0.78f)
            }

            val comp = loadedSpec.compensate
            if (loadedSpec.primaryIsVocals) {
                for (i in 0 until totalN) {
                    val vl = (primL[i] * comp).coerceIn(-1f, 1f)
                    val vr = (primR[i] * comp).coerceIn(-1f, 1f)
                    primL[i] = vl; primR[i] = vr
                    if (instFile != null) {
                        audio.left[i] = (audio.left[i] - vl).coerceIn(-1f, 1f)
                        audio.right[i] = (audio.right[i] - vr).coerceIn(-1f, 1f)
                    }
                }
                onProgress(0.94f)
                if (vocFile != null) {
                    if (vocalsOnly16k) StemAudioDecoder.writeWavMono16k(vocFile, primL, primR)
                    else StemAudioDecoder.writeWavStereo16(vocFile, primL, primR)
                }
                if (instFile != null) {
                    StemAudioDecoder.writeWavStereo16(instFile, audio.left, audio.right)
                }
            } else {
                for (i in 0 until totalN) {
                    val il = (primL[i] * comp).coerceIn(-1f, 1f)
                    val ir = (primR[i] * comp).coerceIn(-1f, 1f)
                    primL[i] = il; primR[i] = ir
                    if (vocFile != null) {
                        audio.left[i] = (audio.left[i] - il).coerceIn(-1f, 1f)
                        audio.right[i] = (audio.right[i] - ir).coerceIn(-1f, 1f)
                    }
                }
                onProgress(0.94f)
                if (vocFile != null) {
                    if (vocalsOnly16k) StemAudioDecoder.writeWavMono16k(vocFile, audio.left, audio.right)
                    else StemAudioDecoder.writeWavStereo16(vocFile, audio.left, audio.right)
                }
                if (instFile != null) {
                    StemAudioDecoder.writeWavStereo16(instFile, primL, primR)
                }
            }

            trimCacheLru(ctx)
            onProgress(1f)
            return SeparateResult(
                vocalsFile = vocFile, instFile = instFile, modelId = loadedSpec.id,
                sampleRate = if (vocalsOnly16k) 16000 else StemAudioDecoder.TARGET_SR,
                channels = if (vocalsOnly16k) 1 else 2,
                cached = false, elapsedMs = System.currentTimeMillis() - t0
            )
        } finally {
            endRun()
        }
    }

    private fun runMdxChunks(
        spec: ModelSpec,
        session: OrtSession,
        left: FloatArray,
        right: FloatArray,
        checkCancel: () -> Unit,
        onProgress: (Float) -> Unit
    ): Pair<FloatArray, FloatArray> {
        val nFft = spec.nFft
        val hop = spec.hop
        val dimF = spec.dimF
        val dimT = spec.dimT
        val halfFft = nFft / 2
        val chunkLen = hop * (dimT - 1)
        val overlap = min(chunkLen / 8, hop * 8)
        val step = chunkLen - overlap
        val totalN = left.size

        val fft = MixedRadixFft(nFft)
        val hann = FloatArray(nFft) { i -> (0.5 * (1.0 - cos(2.0 * PI * i / nFft))).toFloat() }
        val hannSq = FloatArray(nFft) { i -> hann[i] * hann[i] }

        val outL = FloatArray(totalN)
        val outR = FloatArray(totalN)

        val padLen = chunkLen + nFft
        val padL = FloatArray(padLen); val padR = FloatArray(padLen)
        val re = FloatArray(nFft); val im = FloatArray(nFft)
        val specBuf = FloatArray(4 * dimF * dimT)
        val recL = FloatArray(padLen); val recR = FloatArray(padLen)
        val winNorm = FloatArray(padLen)
        val shape = longArrayOf(1L, 4L, dimF.toLong(), dimT.toLong())
        val env = OrtEnvironment.getEnvironment()
        val inputName = activeInputName
        val planeSize = dimF * dimT

        val starts = ArrayList<Int>()
        var pos = 0
        while (pos < totalN) {
            starts.add(pos)
            if (pos + chunkLen >= totalN) break
            pos += step
        }

        val fade = FloatArray(overlap) { i -> (0.5 * (1.0 - cos(PI * (i + 1) / (overlap + 1)))).toFloat() }

        for ((ci, start) in starts.withIndex()) {
            checkCancel()
            val avail = min(chunkLen, totalN - start)
            padL.fill(0f); padR.fill(0f)
            System.arraycopy(left, start, padL, halfFft, avail)
            System.arraycopy(right, start, padR, halfFft, avail)
            val leftRef = min(halfFft, max(1, avail - 1))
            for (i in 0 until leftRef) {
                padL[halfFft - 1 - i] = padL[halfFft + 1 + i]
                padR[halfFft - 1 - i] = padR[halfFft + 1 + i]
            }
            if (avail > 1) {
                val endPos = halfFft + avail
                val rightRef = min(padLen - endPos, avail - 1)
                for (i in 0 until rightRef) {
                    padL[endPos + i] = padL[endPos - 2 - i]
                    padR[endPos + i] = padR[endPos - 2 - i]
                }
            }

            for (t in 0 until dimT) {
                val off = t * hop
                for (i in 0 until nFft) { re[i] = padL[off + i] * hann[i]; im[i] = 0f }
                fft.forward(re, im)
                for (f in 0 until dimF) {
                    val idx = f * dimT + t
                    specBuf[idx] = re[f]
                    specBuf[planeSize + idx] = im[f]
                }
                for (i in 0 until nFft) { re[i] = padR[off + i] * hann[i]; im[i] = 0f }
                fft.forward(re, im)
                for (f in 0 until dimF) {
                    val idx = f * dimT + t
                    specBuf[2 * planeSize + idx] = re[f]
                    specBuf[3 * planeSize + idx] = im[f]
                }
            }

            OnnxTensor.createTensor(env, FloatBuffer.wrap(specBuf), shape).use { tensor ->
                session.run(mapOf(inputName to tensor)).use { res ->
                    val ot = res[0] as OnnxTensor
                    val fb = ot.floatBuffer
                    fb.get(specBuf, 0, min(specBuf.size, fb.remaining()))
                }
            }

            recL.fill(0f); recR.fill(0f); winNorm.fill(0f)
            val nyq = nFft / 2
            for (t in 0 until dimT) {
                val off = t * hop
                re.fill(0f); im.fill(0f)
                for (f in 0 until dimF) {
                    val idx = f * dimT + t
                    val rv = specBuf[idx]; val iv = specBuf[planeSize + idx]
                    re[f] = rv; im[f] = iv
                    if (f in 1 until nyq) { re[nFft - f] = rv; im[nFft - f] = -iv }
                }
                fft.inverse(re, im)
                for (i in 0 until nFft) {
                    recL[off + i] += re[i] * hann[i]
                    winNorm[off + i] += hannSq[i]
                }
                re.fill(0f); im.fill(0f)
                for (f in 0 until dimF) {
                    val idx = f * dimT + t
                    val rv = specBuf[2 * planeSize + idx]; val iv = specBuf[3 * planeSize + idx]
                    re[f] = rv; im[f] = iv
                    if (f in 1 until nyq) { re[nFft - f] = rv; im[nFft - f] = -iv }
                }
                fft.inverse(re, im)
                for (i in 0 until nFft) {
                    recR[off + i] += re[i] * hann[i]
                }
            }

            val hasLeftFade = ci > 0
            val hasRightFade = ci < starts.lastIndex
            for (i in 0 until avail) {
                val wn = winNorm[halfFft + i]
                val invW = if (wn > 1e-7f) 1f / wn else 0f
                var w = 1f
                if (hasLeftFade && i < overlap) w *= fade[i]
                if (hasRightFade && i >= avail - overlap) w *= fade[avail - 1 - i]
                val dst = start + i
                outL[dst] += recL[halfFft + i] * invW * w
                outR[dst] += recR[halfFft + i] * invW * w
            }
            onProgress((ci + 1).toFloat() / starts.size)
        }
        return outL to outR
    }
}
