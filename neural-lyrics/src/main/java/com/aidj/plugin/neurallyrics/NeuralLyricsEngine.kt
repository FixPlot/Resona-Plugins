package com.aidj.plugin.neurallyrics

import android.content.Context
import android.net.Uri
import dev.micr0.cavaalign.AlignParams
import dev.micr0.cavaalign.CavaAlignModel
import dev.micr0.cavaalign.CavaAligner
import dev.micr0.cavaalign.Emissions
import dev.micr0.cavaalign.MeasuredWordTiming
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

object NeuralLyricsEngine {
    private const val FPS = 50.0
    private val VOWELS = setOf(
        'a','e','i','o','u','y',
        'а','е','ё','и','о','у','ы','э','ю','я',
        'á','é','í','ó','ú','ü','ä','ö','à','è','ì','ò','ù'
    )
    private val wordChunkRx = Regex("[\\p{L}\\p{N}']+")

    @Volatile private var cachedCava: CavaAlignModel? = null
    @Volatile private var cachedCam: SpeakerDuetAnalyzer? = null
    private val modelLock = Any()

    private fun ensureAssetFile(ctx: Context, assetRel: String, fileName: String): File {
        val dir = File(ctx.filesDir, "models").apply { mkdirs() }
        val dst = File(dir, fileName)
        if (dst.exists() && dst.length() > 100_000L) return dst
        val tmp = File(dir, "$fileName.tmp")
        ctx.assets.open(assetRel).use { ins ->
            FileOutputStream(tmp).use { fos -> ins.copyTo(fos, 65536) }
        }
        if (!tmp.renameTo(dst)) { tmp.copyTo(dst, overwrite = true); tmp.delete() }
        return dst
    }

    private fun getCavaModel(ctx: Context): CavaAlignModel = synchronized(modelLock) {
        cachedCava ?: run {
            val f = ensureAssetFile(ctx, "models/cavaalign.onnx", "cavaalign.onnx")
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
            CavaAlignModel(f.absolutePath, threads).also { cachedCava = it }
        }
    }

    private fun getCamModel(ctx: Context): SpeakerDuetAnalyzer? = synchronized(modelLock) {
        cachedCam ?: runCatching {
            val f = ensureAssetFile(ctx, "models/campplus.onnx", "campplus.onnx")
            SpeakerDuetAnalyzer(f.absolutePath, 2).also { cachedCam = it }
        }.getOrNull()
    }

    fun align(
        ctx: Context,
        audioUri: Uri,
        lyricsJsonRaw: String,
        durationMs: Long,
        onProgress: (Float) -> Unit
    ): String {
        val root = JSONObject(lyricsJsonRaw)
        val linesArr = root.optJSONArray("lines") ?: error("No lyrics lines")
        val rawLines = List(linesArr.length()) { linesArr.getJSONObject(it) }
        if (rawLines.isEmpty()) error("Empty lyrics")

        onProgress(0.05f)
        val audio = AudioDecoder.decodeTo16kVocalMono(ctx, audioUri)
        if (audio.size < AudioDecoder.TARGET_SR) error("Audio too short")
        val audioDurMs = (audio.size * 1000L) / AudioDecoder.TARGET_SR
        val trackDurMs = max(durationMs, audioDurMs)

        onProgress(0.22f)
        val cava = getCavaModel(ctx)
        val fullEm = cava.logProbs(audio)
        if (fullEm.frames < 10) error("No CTC emissions")
        onProgress(0.62f)

        val realIndices = rawLines.indices.filter { !rawLines[it].optBoolean("il", false) && rawLines[it].optString("t").isNotBlank() }
        val syncedStarts = realIndices.map { rawLines[it].optLong("s", -1L) }.filter { it >= 0L }
        val hasLineTimings = syncedStarts.size >= 2 && syncedStarts.toSet().size >= 2 && (syncedStarts.maxOrNull() ?: 0L) >= 1500L

        val outLines = ArrayList<JSONObject>(rawLines.size)
        val alignedSpans = ArrayList<Pair<Int, Pair<Long, Long>>>()

        if (hasLineTimings) {
            val params = AlignParams(freeTextPrefix = false, band = 512)
            for (pos in rawLines.indices) {
                val lo = rawLines[pos]
                if (lo.optBoolean("il", false) || lo.optString("t").isBlank()) {
                    outLines.add(JSONObject(lo.toString()))
                    continue
                }
                val lineText = lo.optString("t").trim()
                val baseStart = lo.optLong("s", 0L).coerceIn(0L, trackDurMs)
                val nextRealStart = ((pos + 1) until rawLines.size)
                    .firstOrNull { !rawLines[it].optBoolean("il", false) && rawLines[it].optLong("s", -1L) > baseStart }
                    ?.let { rawLines[it].optLong("s", -1L) }
                val rawEnd = lo.optLong("e", -1L)
                val baseEnd = when {
                    rawEnd > baseStart + 250L -> rawEnd
                    nextRealStart != null -> nextRealStart
                    else -> min(trackDurMs, baseStart + 6500L)
                }.coerceIn(baseStart + 300L, trackDurMs)

                val winStartSec = max(0.0, (baseStart - 550L) / 1000.0)
                val winEndSec = min(fullEm.frames / FPS, (baseEnd + 750L) / 1000.0)
                val sFrame = (winStartSec * FPS).toInt().coerceIn(0, fullEm.frames)
                val eFrame = (winEndSec * FPS).toInt().coerceIn(sFrame, fullEm.frames)

                val words = if (eFrame - sFrame >= 6) {
                    val subEm = sliceEmissions(fullEm, sFrame, eFrame)
                    val res = CavaAligner.fromText(lineText, params = params).align(subEm, offsetSec = sFrame / FPS)
                    res.words
                } else emptyList()

                val syls = buildLineSyllables(lineText, words, baseStart, baseEnd)
                val refinedS = syls.firstOrNull()?.optLong("s", baseStart) ?: baseStart
                val refinedE = max(refinedS + 180L, syls.lastOrNull()?.optLong("e", baseEnd) ?: baseEnd)
                val nextObj = JSONObject(lo.toString()).apply {
                    put("s", refinedS)
                    put("e", refinedE)
                    put("sy", JSONArray().apply { syls.forEach { put(it) } })
                }
                outLines.add(nextObj)
                alignedSpans.add(pos to (refinedS to refinedE))
                if (pos % 4 == 0) onProgress(0.62f + 0.22f * (pos.toFloat() / rawLines.size))
            }
        } else {
            // Unsynced lyrics -> full-track neural alignment!
            val lineTokens = realIndices.map { rawLines[it].optString("t").trim().split(Regex("\\s+")).filter { w -> w.isNotEmpty() } }
            val fullText = lineTokens.joinToString(" ") { it.joinToString(" ") }
            val params = AlignParams(freeTextPrefix = false, band = 1024)
            val res = CavaAligner.fromText(fullText, params = params).align(fullEm, offsetSec = 0.0)
            val allWords = res.words
            var cursor = 0
            val realSet = realIndices.toHashSet()
            var rIdx = 0
            for (pos in rawLines.indices) {
                val lo = rawLines[pos]
                if (pos !in realSet) {
                    outLines.add(JSONObject(lo.toString()))
                    continue
                }
                val lineText = lo.optString("t").trim()
                val dispWords = lineTokens[rIdx++]
                val subCount = dispWords.sumOf { wordChunkRx.findAll(it).count().coerceAtLeast(1) }
                val slice = if (cursor < allWords.size) allWords.subList(cursor, min(allWords.size, cursor + subCount)) else emptyList()
                cursor = min(allWords.size, cursor + subCount)
                val fallbackS = ((rIdx - 1).toDouble() / max(1, realIndices.size) * trackDurMs).toLong()
                val fallbackE = min(trackDurMs, fallbackS + 3000L)
                val syls = buildLineSyllables(lineText, slice, fallbackS, fallbackE)
                val sMs = syls.firstOrNull()?.optLong("s", fallbackS) ?: fallbackS
                val eMs = max(sMs + 200L, syls.lastOrNull()?.optLong("e", fallbackE) ?: fallbackE)
                outLines.add(JSONObject(lo.toString()).apply {
                    put("s", sMs); put("e", eMs)
                    put("sy", JSONArray().apply { syls.forEach { put(it) } })
                })
                alignedSpans.add(pos to (sMs to eMs))
            }
        }

        onProgress(0.86f)
        // Duet Left/Right vocal separation via CAM++ (only if lyrics don't already have R lines)
        val alreadyHasDuet = outLines.any { it.optString("al") == "R" }
        var duetApplied = false
        if (!alreadyHasDuet && alignedSpans.size >= 6) {
            val rightLines = getCamModel(ctx)?.detectDuetRightLines(audio, alignedSpans).orEmpty()
            if (rightLines.isNotEmpty()) {
                duetApplied = true
                for (idx in rightLines) outLines[idx].put("al", "R")
            }
        }

        onProgress(0.98f)
        val baseSrc = root.optString("src", "").replace(Regex("\\s*·\\s*Neural.*$"), "").trim()
        val tag = if (duetApplied) "Neural CTC + Duet" else "Neural CTC"
        return JSONObject().apply {
            put("sync", "SYLLABLE")
            put("src", if (baseSrc.isBlank()) tag else "$baseSrc · $tag")
            put("cred", root.optString("cred", ""))
            put("lines", JSONArray().apply { outLines.forEach { put(it) } })
        }.toString()
    }

    private fun sliceEmissions(em: Emissions, startFrame: Int, endFrame: Int): Emissions {
        val s = startFrame.coerceIn(0, em.frames)
        val e = endFrame.coerceIn(s, em.frames)
        val count = e - s
        val out = Emissions(count, em.vocab)
        if (count > 0) System.arraycopy(em.data, s * em.vocab, out.data, 0, count * em.vocab)
        return out
    }

    private fun buildLineSyllables(
        lineText: String,
        measured: List<MeasuredWordTiming>,
        fallbackStartMs: Long,
        fallbackEndMs: Long
    ): List<JSONObject> {
        val displayWords = lineText.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (displayWords.isEmpty()) return emptyList()

        val rawRanges = Array<Pair<Long, Long>?>(displayWords.size) { null }
        if (measured.size == displayWords.size) {
            for (i in displayWords.indices) {
                val m = measured[i]
                if (m.endSec > m.startSec + 0.015) {
                    rawRanges[i] = (m.startSec * 1000.0).roundToLong() to (m.endSec * 1000.0).roundToLong()
                }
            }
        } else if (measured.isNotEmpty()) {
            var mi = 0
            for (i in displayWords.indices) {
                val cnt = wordChunkRx.findAll(displayWords[i]).count().coerceAtLeast(1)
                var sMs = Long.MAX_VALUE; var eMs = Long.MIN_VALUE
                repeat(cnt) {
                    if (mi < measured.size) {
                        val m = measured[mi++]
                        if (m.endSec > m.startSec + 0.01) {
                            sMs = min(sMs, (m.startSec * 1000.0).roundToLong())
                            eMs = max(eMs, (m.endSec * 1000.0).roundToLong())
                        }
                    }
                }
                if (sMs < eMs) rawRanges[i] = sMs to eMs
            }
        }

        // Fill unmeasured gaps monotonically
        val filled = Array(displayWords.size) { 0L to 0L }
        var i = 0
        while (i < displayWords.size) {
            val r = rawRanges[i]
            if (r != null) { filled[i] = r; i++; continue }
            var j = i
            while (j < displayWords.size && rawRanges[j] == null) j++
            val gapStart = if (i > 0) filled[i - 1].second else fallbackStartMs
            val gapEnd = max(gapStart + 120L * (j - i), if (j < displayWords.size) rawRanges[j]!!.first else fallbackEndMs)
            val weights = (i until j).map { displayWords[it].length.coerceAtLeast(1) }
            val totalW = weights.sum().coerceAtLeast(1)
            var cur = gapStart
            for (k in i until j) {
                val dur = ((gapEnd - gapStart) * weights[k - i].toDouble() / totalW).roundToLong().coerceAtLeast(50L)
                filled[k] = cur to min(gapEnd, cur + dur)
                cur = filled[k].second
            }
            i = j
        }

        // Split each word into syllables proportionally
        val out = ArrayList<JSONObject>(displayWords.size * 2)
        var prevEnd = 0L
        for (wi in displayWords.indices) {
            val word = displayWords[wi]
            val isLastWord = wi == displayWords.lastIndex
            val wS = max(prevEnd, filled[wi].first.coerceAtLeast(0L))
            val wE = max(wS + 55L, filled[wi].second)
            prevEnd = wE
            val parts = splitWordIntoSyllables(word)
            if (parts.size <= 1) {
                out.add(JSONObject().put("t", word).put("s", wS).put("e", wE).put("sp", !isLastWord))
            } else {
                val totalW = parts.sumOf { it.length + 0.35 }
                var cur = wS
                for (si in parts.indices) {
                    val isLastSyl = si == parts.lastIndex
                    val frac = (parts[si].length + 0.35) / totalW
                    val end = if (isLastSyl) wE else min(wE - 30L * (parts.lastIndex - si), cur + max(35L, ((wE - wS) * frac).roundToLong()))
                    out.add(JSONObject().put("t", parts[si]).put("s", cur).put("e", max(cur + 25L, end)).put("sp", isLastSyl && !isLastWord))
                    cur = max(cur + 25L, end)
                }
            }
        }
        return out
    }

    private fun splitWordIntoSyllables(word: String): List<String> {
        if (word.length <= 3) return listOf(word)
        val vowelIdx = ArrayList<Int>()
        for (i in word.indices) {
            if (word[i].lowercaseChar() in VOWELS) {
                if (vowelIdx.isEmpty() || vowelIdx.last() != i - 1) vowelIdx.add(i)
            }
        }
        if (vowelIdx.size <= 1) return listOf(word)
        val res = ArrayList<String>(vowelIdx.size)
        var start = 0
        for (k in 0 until vowelIdx.lastIndex) {
            val v1 = vowelIdx[k]; val v2 = vowelIdx[k + 1]
            val cut = if (v2 - v1 <= 2) v1 + 1 else (v1 + v2) / 2 + 1
            if (cut > start && cut < word.length) {
                res.add(word.substring(start, cut))
                start = cut
            }
        }
        if (start < word.length) res.add(word.substring(start))
        return res.ifEmpty { listOf(word) }
    }
}
