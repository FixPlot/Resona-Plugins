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
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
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
    private val collabRx = Regex("""(?i)(,|&|feat\.?|ft\.?|×|\sx\s|\sи\s|/|\+)""")
    private fun Long.clamp(lo: Long, hi: Long): Long = if (hi <= lo) lo else coerceIn(lo, hi)
    private val wordChunkRx = Regex("[\\p{L}\\p{N}']+")

    private data class VocalRegion(val startSec: Double, val endSec: Double, val em: Emissions)

    private const val IDLE_UNLOAD_MS = 60_000L
    private val idleScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "LyricsIdleUnload").apply { isDaemon = true }
    }
    @Volatile private var unloadFuture: ScheduledFuture<*>? = null
    @Volatile private var cachedCava: CavaAlignModel? = null
    @Volatile private var cachedCam: SpeakerDuetAnalyzer? = null
    private var activeRuns = 0
    private var pendingRelease = false
    private val modelLock = Any()

    private fun releaseModelsLocked() {
        unloadFuture?.cancel(false)
        unloadFuture = null
        runCatching { cachedCava?.close() }
        runCatching { cachedCam?.close() }
        cachedCava = null
        cachedCam = null
    }

    fun releaseModels() = synchronized(modelLock) {
        if (activeRuns > 0) {
            pendingRelease = true
            return
        }
        releaseModelsLocked()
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
                releaseModelsLocked()
            } else {
                unloadFuture?.cancel(false)
                unloadFuture = idleScheduler.schedule({ releaseModels() }, IDLE_UNLOAD_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun ensureAssetFile(ctx: Context, assetRel: String, fileName: String): File {
        val dir = File(ctx.filesDir, "models").apply { mkdirs() }
        val dst = File(dir, fileName)
        val assetSize = runCatching { ctx.assets.openFd(assetRel).use { it.length } }.getOrDefault(-1L)
        if (dst.exists() && dst.length() > 100_000L && (assetSize <= 0L || dst.length() == assetSize)) return dst
        val tmp = File(dir, "$fileName.tmp")
        try {
            ctx.assets.open(assetRel).use { ins ->
                FileOutputStream(tmp).use { fos -> ins.copyTo(fos, 65536) }
            }
            if (!tmp.renameTo(dst)) { tmp.copyTo(dst, overwrite = true); tmp.delete() }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
        return dst
    }

    private fun getCavaModel(ctx: Context): CavaAlignModel = synchronized(modelLock) {
        cachedCava ?: run {
            val f = ensureAssetFile(ctx, "models/cavaalign.onnx", "cavaalign.onnx")
            CavaAlignModel(f.absolutePath, 2).also { cachedCava = it }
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
        artistTag: String = "",
        isIsolatedVocal: Boolean = false,
        checkCancel: () -> Unit = {},
        onProgress: (Float) -> Unit
    ): String {
        beginRun()
        try {
        val root = JSONObject(lyricsJsonRaw)
        val linesArr = root.optJSONArray("lines") ?: error("No lyrics lines")
        val rawLines = List(linesArr.length()) { linesArr.getJSONObject(it) }
        if (rawLines.isEmpty()) error("Empty lyrics")

        onProgress(0.05f)
        val decoded = AudioDecoder.decodeTo16kVocalPair(ctx, audioUri, isIsolatedVocal, checkCancel)
        val audio = decoded.vocal
        val rawMid = decoded.rawMid
        if (audio.size < AudioDecoder.TARGET_SR) error("Audio too short")
        val audioDurMs = (audio.size * 1000L) / AudioDecoder.TARGET_SR
        val trackDurMs = max(durationMs, audioDurMs)

        onProgress(0.18f)
        val cava = getCavaModel(ctx)
        val realIndices = rawLines.indices.filter { !rawLines[it].optBoolean("il", false) && rawLines[it].optString("t").isNotBlank() }
        val syncedStarts = realIndices.map { rawLines[it].optLong("s", -1L) }.filter { it >= 0L }
        val hasLineTimings = syncedStarts.size >= 2 && syncedStarts.toSet().size >= 2 && (syncedStarts.maxOrNull() ?: 0L) >= 1500L

        val outLines = ArrayList<JSONObject>(rawLines.size)
        val alignedSpans = ArrayList<Pair<Int, Pair<Long, Long>>>()
        var unsyncedEm: Emissions? = null

        if (hasLineTimings) {
            val bounds = HashMap<Int, Triple<Long, Long, Long>>(realIndices.size)
            val tailMaxMap = HashMap<Int, Long>(realIndices.size)
            val rawIntervals = ArrayList<Pair<Long, Long>>(realIndices.size)
            for (rPos in realIndices.indices) {
                val pos = realIndices[rPos]
                val lo = rawLines[pos]
                val baseStart = lo.optLong("s", 0L).coerceIn(0L, trackDurMs)
                val nextStart = if (rPos + 1 < realIndices.size) rawLines[realIndices[rPos + 1]].optLong("s", -1L) else -1L
                val nextAnyIdx = ((pos + 1) until rawLines.size)
                    .firstOrNull { rawLines[it].optLong("s", -1L) > baseStart + 150L }
                val nextAnyStart = nextAnyIdx?.let { rawLines[it].optLong("s", -1L) } ?: -1L
                val nextIsInterlude = nextAnyIdx != null && rawLines[nextAnyIdx].optBoolean("il", false)
                val nextCap = when {
                    nextAnyStart > baseStart + 150L -> nextAnyStart
                    nextStart > baseStart + 200L -> nextStart
                    else -> -1L
                }
                val rawEnd = lo.optLong("e", -1L)
                val baseEnd = when {
                    rawEnd > baseStart + 250L && (nextCap <= baseStart || rawEnd <= nextCap) -> rawEnd
                    nextCap > baseStart + 200L -> nextCap - 30L
                    else -> min(trackDurMs, baseStart + 6000L)
                }.clamp(min(trackDurMs, baseStart + 250L), trackDurMs)
                val hardMax = when {
                    rawEnd > baseStart + 250L && nextCap > rawEnd + 350L -> min(trackDurMs, min(nextCap - 25L, rawEnd + 320L))
                    nextCap > baseStart + 200L -> min(trackDurMs, nextCap - 25L)
                    else -> min(trackDurMs, baseEnd + 240L)
                }
                val safeHardMax = max(baseStart + 220L, hardMax)
                val tailMax = safeHardMax
                bounds[pos] = Triple(baseStart, baseEnd, safeHardMax)
                tailMaxMap[pos] = tailMax
                rawIntervals.add(max(0L, baseStart - 320L) to min(audioDurMs, tailMax + 260L))
            }

            val merged = ArrayList<Pair<Long, Long>>()
            for (iv in rawIntervals.sortedBy { it.first }) {
                if (merged.isEmpty() || iv.first > merged.last().second + 2500L) merged.add(iv)
                else merged[merged.lastIndex] = merged.last().first to max(merged.last().second, iv.second)
            }
            val totalSpanMs = merged.sumOf { max(1L, it.second - it.first) }.toDouble()
            var doneMs = 0.0
            val regions = ArrayList<VocalRegion>(merged.size)
            for ((rS, rE) in merged) {
                val sSamp = ((rS * AudioDecoder.TARGET_SR) / 1000L).toInt().coerceIn(0, audio.size)
                val eSamp = ((rE * AudioDecoder.TARGET_SR) / 1000L).toInt().coerceIn(sSamp, audio.size)
                if (eSamp - sSamp >= 1600) {
                    val slice = if (sSamp == 0 && eSamp == audio.size) audio else audio.copyOfRange(sSamp, eSamp)
                    regions.add(VocalRegion(sSamp.toDouble() / AudioDecoder.TARGET_SR, eSamp.toDouble() / AudioDecoder.TARGET_SR, cava.logProbs(slice, checkCancel)))
                }
                doneMs += max(1L, rE - rS)
                onProgress((0.18f + 0.52f * (doneMs / totalSpanMs).toFloat()).coerceIn(0.18f, 0.70f))
            }

            val params = AlignParams(freeTextPrefix = false, band = 256)
            var prevLineStartMs = -1L
            var prevLineEndMs = 0L
            var rawMidRetries = 0
            for (pos in rawLines.indices) {
                val lo = rawLines[pos]
                val b = bounds[pos]
                if (b == null) { outLines.add(JSONObject(lo.toString())); continue }
                val (baseStart, baseEnd, hardMax) = b
                val tailMax = tailMaxMap[pos] ?: hardMax
                val lineText = lo.optString("t").trim()
                val dspGuide = extractJsonSylList(lo.optJSONArray("sy"))
                val hasBg = (lo.optJSONArray("bg")?.length() ?: 0) > 0
                val standaloneBg = if (!hasBg && dspGuide == null) extractStandaloneBg(lineText) else null
                val (leadTxt, trailBg) = if (!hasBg && dspGuide == null && standaloneBg == null) splitTrailingBg(lineText) else ((standaloneBg ?: lineText) to null)
                val alignText = if (trailBg != null) "$leadTxt $trailBg" else (standaloneBg ?: lineText)

                val prevFloor = if (prevLineStartMs >= 0L) min(prevLineEndMs, max(prevLineStartMs + 120L, baseStart - 30L)) else 0L
                val hardMin = max(prevFloor, max(0L, baseStart - 185L)).coerceAtMost(max(0L, hardMax - 80L))
                val winStartSec = max(0.0, max(prevFloor, baseStart - 260L) / 1000.0)
                val winEndSec = min(audioDurMs / 1000.0, (hardMax + 140L) / 1000.0)
                val reg = regions.firstOrNull { winStartSec >= it.startSec - 0.15 && winStartSec < it.endSec }

                var lineAudio = audio
                var words = if (reg != null && winEndSec > winStartSec + 0.12) {
                    val sF = ((winStartSec - reg.startSec) * FPS).toInt().coerceIn(0, reg.em.frames)
                    val eF = ((winEndSec - reg.startSec) * FPS).toInt().coerceIn(sF, reg.em.frames)
                    if (eF - sF >= 6) {
                        CavaAligner.fromText(alignText, params = params)
                            .align(sliceEmissions(reg.em, sF, eF), offsetSec = reg.startSec + sF / FPS).words
                    } else emptyList()
                } else emptyList()

                if (rawMid != null && rawMidRetries < 8 && winEndSec > winStartSec + 0.15) {
                    val expChunks = alignText.split(Regex("\\s+")).filter { it.isNotEmpty() }
                        .sumOf { wordChunkRx.findAll(it).count().coerceAtLeast(1) }
                    val goodMid = words.count { it.measured && it.endSec > it.startSec + 0.02 }
                    val dspStartRef = dspGuide?.firstOrNull()?.optLong("s", baseStart) ?: baseStart
                    val firstM = words.firstOrNull { it.measured && it.endSec > it.startSec + 0.02 }
                    val leadStereoDelayed = dspGuide == null && alignText.startsWith("(") &&
                        (firstM == null || (firstM.startSec * 1000.0).roundToLong() > dspStartRef + 180L)
                    if ((expChunks >= 2 && goodMid.toFloat() / expChunks < 0.45f) || leadStereoDelayed) {
                        val rsSec = max(0.0, winStartSec - 0.25)
                        val reSec = min(audioDurMs / 1000.0, winEndSec + 0.25)
                        val rsSamp = (rsSec * AudioDecoder.TARGET_SR).toInt().coerceIn(0, rawMid.size)
                        val reSamp = (reSec * AudioDecoder.TARGET_SR).toInt().coerceIn(rsSamp, rawMid.size)
                        if (reSamp - rsSamp >= 1600) {
                            rawMidRetries++
                            val rawEm = cava.logProbs(rawMid.copyOfRange(rsSamp, reSamp), checkCancel)
                            val realStartSec = rsSamp.toDouble() / AudioDecoder.TARGET_SR
                            val rsF = ((winStartSec - realStartSec) * FPS).toInt().coerceIn(0, rawEm.frames)
                            val reF = ((winEndSec - realStartSec) * FPS).toInt().coerceIn(rsF, rawEm.frames)
                            if (reF - rsF >= 6) {
                                val rawWords = CavaAligner.fromText(alignText, params = params)
                                    .align(sliceEmissions(rawEm, rsF, reF), offsetSec = realStartSec + rsF / FPS).words
                                val goodRaw = rawWords.count { it.measured && it.endSec > it.startSec + 0.02 }
                                val rawFirstM = rawWords.firstOrNull { it.measured && it.endSec > it.startSec + 0.02 }
                                val betterLead = leadStereoDelayed && rawFirstM != null && goodRaw >= goodMid &&
                                    (firstM == null || rawFirstM.startSec < firstM.startSec - 0.12)
                                if (goodRaw > goodMid || betterLead) {
                                    words = rawWords
                                    lineAudio = rawMid
                                }
                            }
                        }
                    }
                }

                val effTailCap = if (standaloneBg != null || trailBg != null || hasBg) hardMax else tailMax
                val syls = buildLineSyllables(alignText, words, baseStart, min(baseEnd, hardMax), hardMin, hardMax, audio = lineAudio, allowEnergyFallback = true, tailMaxMs = effTailCap, dspGuide = dspGuide)
                val rawFirst = syls.firstOrNull()?.optLong("s", baseStart) ?: baseStart
                val refinedS = rawFirst.clamp(hardMin, min(max(hardMin, hardMax - 80L), baseStart + 240L))
                val rawLast = syls.lastOrNull()?.optLong("e", baseEnd) ?: baseEnd
                val effMax = max(hardMax, effTailCap)
                val refinedE = rawLast.clamp(min(effMax, refinedS + 80L), effMax)

                val canAttachStandalone = standaloneBg != null && outLines.isNotEmpty() &&
                    !outLines.last().optBoolean("il", false) &&
                    (outLines.last().optJSONArray("bg")?.length() ?: 0) < 2 &&
                    (baseStart - outLines.last().optLong("e", 0L)) <= 2600L

                val trailSplit = if (trailBg != null) splitSyllablesByLeadText(syls, leadTxt) else null

                if (canAttachStandalone) {
                    val bgObj = JSONObject().put("s", refinedS).put("e", refinedE)
                        .put("t", standaloneBg!!)
                        .put("sy", JSONArray().apply { syls.forEach { put(it) } })
                    appendBgLine(outLines.last(), bgObj)
                } else if (trailBg != null && trailSplit != null) {
                    val (lSyls, bSyls) = trailSplit
                    val lStart = (lSyls.firstOrNull()?.optLong("s", baseStart) ?: baseStart).clamp(hardMin, min(max(hardMin, hardMax - 80L), baseStart + 240L))
                    val lEnd = (lSyls.lastOrNull()?.optLong("e", baseEnd) ?: baseEnd).clamp(min(hardMax, lStart + 80L), hardMax)
                    val bStart = bSyls.first().optLong("s", lEnd)
                    val bEnd = max(bStart + 60L, bSyls.last().optLong("e", bStart + 120L))
                    val bgObj = JSONObject().put("s", bStart).put("e", bEnd)
                        .put("t", trailBg)
                        .put("sy", JSONArray().apply { bSyls.forEach { put(it) } })
                    val lineObj = JSONObject(lo.toString()).apply {
                        put("t", leadTxt); put("s", lStart); put("e", lEnd)
                        put("sy", JSONArray().apply { lSyls.forEach { put(it) } })
                    }
                    appendBgLine(lineObj, bgObj)
                    outLines.add(lineObj)
                    alignedSpans.add(outLines.lastIndex to (lStart to lEnd))
                    prevLineStartMs = lStart
                    prevLineEndMs = lEnd
                } else {
                    prevLineStartMs = refinedS
                    prevLineEndMs = refinedE
                    outLines.add(JSONObject(lo.toString()).apply {
                        put("s", refinedS); put("e", refinedE)
                        put("sy", JSONArray().apply { syls.forEach { put(it) } })
                    })
                    alignedSpans.add(outLines.lastIndex to computeCamSpan(lineText, syls, refinedS, refinedE))
                }
                if (pos % 5 == 0) onProgress(0.70f + 0.14f * (pos.toFloat() / rawLines.size))
            }
        } else {
            val fullEm = cava.logProbs(audio, checkCancel)
            if (fullEm.frames < 10) error("No CTC emissions")
            unsyncedEm = fullEm
            onProgress(0.68f)
            val parsedMeta = realIndices.map { idx ->
                val rawT = rawLines[idx].optString("t").trim()
                val hasBg = (rawLines[idx].optJSONArray("bg")?.length() ?: 0) > 0
                val sBg = if (!hasBg) extractStandaloneBg(rawT) else null
                val (lTxt, tBg) = if (!hasBg && sBg == null) splitTrailingBg(rawT) else ((sBg ?: rawT) to null)
                val aTxt = if (tBg != null) "$lTxt $tBg" else (sBg ?: rawT)
                Triple(sBg, lTxt to tBg, aTxt)
            }
            val lineTokens = parsedMeta.map { it.third.split(Regex("\\s+")).filter { w -> w.isNotEmpty() } }
            val fullText = lineTokens.joinToString(" ") { it.joinToString(" ") }
            val unsyncedParams = AlignParams(
                logAudioSkip = -2.6f,
                logTextSkip = -4.2f,
                freeTextPrefix = false,
                band = (fullText.length / 2).coerceIn(260, 560)
            )
            val allWords = CavaAligner.fromText(fullText, params = unsyncedParams)
                .align(fullEm, offsetSec = 0.0).words
            val subCounts = lineTokens.map { dw -> dw.sumOf { wordChunkRx.findAll(it).count().coerceAtLeast(1) } }
            val lineSlices = ArrayList<List<MeasuredWordTiming>>(subCounts.size)
            var curIdx = 0
            for (cnt in subCounts) {
                val sl = if (curIdx < allWords.size) allWords.subList(curIdx, min(allWords.size, curIdx + cnt)) else emptyList()
                lineSlices.add(sl)
                curIdx = min(allWords.size, curIdx + cnt)
            }
            val lineFirstMeasured = LongArray(lineSlices.size) { li ->
                lineSlices[li].firstOrNull { it.measured && it.endSec > it.startSec + 0.02 }
                    ?.let { (it.startSec * 1000.0).roundToLong() } ?: -1L
            }
            val realSet = realIndices.toHashSet()
            var rIdx = 0
            var prevEnd = 0L
            for (pos in rawLines.indices) {
                val lo = rawLines[pos]
                if (pos !in realSet) { outLines.add(JSONObject(lo.toString())); continue }
                val curR = rIdx
                val (standaloneBg, leadPair, alignText) = parsedMeta[curR]
                val (leadTxt, trailBg) = leadPair
                val slice = lineSlices[curR]
                var nextAnchorIdx = -1
                var nextHintMs = -1L
                for (k in (curR + 1) until min(lineSlices.size, curR + 5)) {
                    val m = lineFirstMeasured[k]
                    if (m > prevEnd + 220L) { nextAnchorIdx = k; nextHintMs = m; break }
                }
                rIdx++
                val fallbackS: Long
                val fallbackE: Long
                if (nextAnchorIdx > curR && nextHintMs > prevEnd + 250L) {
                    val steps = (nextAnchorIdx - curR).toLong()
                    val stepSpan = ((nextHintMs - prevEnd) / steps).coerceIn(700L, 4200L)
                    fallbackS = prevEnd + 80L
                    fallbackE = min(nextHintMs - 40L, fallbackS + stepSpan).coerceAtLeast(fallbackS + 300L)
                } else {
                    fallbackS = max(prevEnd + 100L, if (prevEnd > 0L) prevEnd + 150L else ((curR.toDouble() / max(1, realIndices.size)) * trackDurMs).toLong())
                    fallbackE = min(trackDurMs, fallbackS + 2800L)
                }
                val syls = buildLineSyllables(alignText, slice, fallbackS, fallbackE, prevEnd, trackDurMs, nextHintMs, audio = audio)
                val sMs = syls.firstOrNull()?.optLong("s", fallbackS) ?: fallbackS
                val eMs = max(sMs + 200L, syls.lastOrNull()?.optLong("e", fallbackE) ?: fallbackE)
                prevEnd = eMs

                val canAttachStandalone = standaloneBg != null && outLines.isNotEmpty() &&
                    !outLines.last().optBoolean("il", false) &&
                    (outLines.last().optJSONArray("bg")?.length() ?: 0) < 2 &&
                    (sMs - outLines.last().optLong("e", 0L)) <= 2600L
                val trailSplit = if (trailBg != null) splitSyllablesByLeadText(syls, leadTxt) else null

                if (canAttachStandalone) {
                    val bgObj = JSONObject().put("s", sMs).put("e", eMs)
                        .put("t", standaloneBg!!)
                        .put("sy", JSONArray().apply { syls.forEach { put(it) } })
                    appendBgLine(outLines.last(), bgObj)
                } else if (trailBg != null && trailSplit != null) {
                    val (lSyls, bSyls) = trailSplit
                    val lS = lSyls.firstOrNull()?.optLong("s", sMs) ?: sMs
                    val lE = max(lS + 150L, lSyls.lastOrNull()?.optLong("e", eMs) ?: eMs)
                    val bS = bSyls.first().optLong("s", lE)
                    val bE = max(bS + 60L, bSyls.last().optLong("e", eMs))
                    val bgObj = JSONObject().put("s", bS).put("e", bE)
                        .put("t", trailBg)
                        .put("sy", JSONArray().apply { bSyls.forEach { put(it) } })
                    val lineObj = JSONObject(lo.toString()).apply {
                        put("t", leadTxt); put("s", lS); put("e", lE)
                        put("sy", JSONArray().apply { lSyls.forEach { put(it) } })
                    }
                    appendBgLine(lineObj, bgObj)
                    outLines.add(lineObj)
                    alignedSpans.add(outLines.lastIndex to (lS to lE))
                } else {
                    outLines.add(JSONObject(lo.toString()).apply {
                        put("s", sMs); put("e", eMs)
                        put("sy", JSONArray().apply { syls.forEach { put(it) } })
                    })
                    alignedSpans.add(outLines.lastIndex to (sMs to eMs))
                }
            }
        }

        onProgress(0.85f)
        val alreadyHasDuet = outLines.indices.count { i ->
            outLines[i].optString("al") == "R" && i >= 2 && i < outLines.size - 2
        } >= 2
        var duetApplied = false
        if (!alreadyHasDuet && alignedSpans.size >= 6 && (artistTag.isBlank() || collabRx.containsMatchIn(artistTag))) {
            val camAudio = rawMid ?: audio
            val rightLines = getCamModel(ctx)?.detectDuetRightLines(camAudio, alignedSpans, artistTag, checkCancel).orEmpty()
            if (rightLines.isNotEmpty()) {
                duetApplied = true
                for (idx in rightLines) {
                    if (idx in outLines.indices) setLineAlignRight(outLines[idx])
                }
            }
        }
        assignTagAlignments(outLines, artistTag)

        val finalLines = if (!hasLineTimings && outLines.none { it.optBoolean("il", false) }) {
            val withIl = ArrayList<JSONObject>(outLines.size + 8)
            var lastEnd = 0L
            for (lo in outLines) {
                val sMs = lo.optLong("s", -1L)
                val eMs = lo.optLong("e", -1L)
                if (sMs >= 0L && lo.optString("t").isNotBlank()) {
                    if (lastEnd == 0L && sMs >= 6000L && isInstrumentalGap(unsyncedEm, 0L, sMs - 150L)) {
                        withIl.add(JSONObject().put("s", 0L).put("e", sMs - 150L).put("t", "").put("il", true))
                    } else if (lastEnd > 0L && sMs - lastEnd >= 5800L && isInstrumentalGap(unsyncedEm, lastEnd + 250L, sMs - 150L)) {
                        withIl.add(JSONObject().put("s", lastEnd + 250L).put("e", sMs - 150L).put("t", "").put("il", true))
                    }
                    if (eMs > lastEnd) lastEnd = eMs
                }
                withIl.add(lo)
            }
            withIl
        } else outLines

        onProgress(0.98f)
        val usedDspGuide = hasLineTimings && rawLines.any { (it.optJSONArray("sy")?.length() ?: 0) > 0 }
        val baseSrc = root.optString("src", "").replace(Regex("\\s*·\\s*(Neural|Forced Align).*$"), "").trim()
        val tag = when {
            isIsolatedVocal && duetApplied -> "Neural Stem + Duet"
            isIsolatedVocal -> "Neural Stem"
            usedDspGuide && duetApplied -> "Neural Hybrid + Duet"
            usedDspGuide -> "Neural Hybrid"
            duetApplied -> "Neural CTC + Duet"
            else -> "Neural CTC"
        }
        return JSONObject().apply {
            put("sync", "SYLLABLE")
            put("src", if (baseSrc.isBlank()) tag else "$baseSrc · $tag")
            put("cred", root.optString("cred", ""))
            put("lines", JSONArray().apply { finalLines.forEach { put(it) } })
        }.toString()
        } finally {
            endRun()
        }
    }

    private val trailingBgRx = Regex("^(.+?)\\s*\\(([^()]{1,48})\\)\\s*$")
    private val bgIgnoreRx = Regex("(?i)^(x?\\d+x?|\\d+\\s*раза?|припев|куплет|бридж|интро|аутро|chorus|verse|bridge|intro|outro|repeat|instrumental)$")

    private fun extractStandaloneBg(text: String): String? {
        val t = text.trim()
        if (t.length < 3 || !t.startsWith('(') || !t.endsWith(')')) return null
        val inner = t.substring(1, t.length - 1).trim()
        if (inner.isEmpty() || '(' in inner || ')' in inner || inner.length > 48) return null
        if (bgIgnoreRx.matches(inner)) return null
        return if (inner.split(Regex("\\s+")).size <= 5) inner else null
    }

    private fun splitTrailingBg(text: String): Pair<String, String?> {
        val t = text.trim()
        val m = trailingBgRx.matchEntire(t) ?: return t to null
        val lead = m.groupValues[1].trim()
        val bg = m.groupValues[2].trim()
        if (lead.isEmpty() || bg.isEmpty() || bgIgnoreRx.matches(bg)) return t to null
        return if (bg.split(Regex("\\s+")).size <= 5) lead to bg else t to null
    }

    private fun splitSyllablesByLeadText(allSyls: List<JSONObject>, leadTxt: String): Pair<List<JSONObject>, List<JSONObject>>? {
        val leadLen = leadTxt.count { !it.isWhitespace() }
        if (leadLen <= 0 || allSyls.size < 2) return null
        var acc = 0
        var splitIdx = -1
        for (i in allSyls.indices) {
            acc += allSyls[i].optString("t").count { !it.isWhitespace() }
            if (acc == leadLen) { splitIdx = i + 1; break }
            if (acc > leadLen) return null
        }
        if (splitIdx <= 0 || splitIdx >= allSyls.size) return null
        val leadSyls = allSyls.subList(0, splitIdx).map { JSONObject(it.toString()) }
        leadSyls.last().put("sp", false)
        val bgSyls = allSyls.subList(splitIdx, allSyls.size).map { JSONObject(it.toString()) }
        return leadSyls to bgSyls
    }

    private fun setLineAlignRight(lineObj: JSONObject) {
        lineObj.put("al", "R")
        val bgArr = lineObj.optJSONArray("bg") ?: return
        for (i in 0 until bgArr.length()) {
            bgArr.optJSONObject(i)?.put("al", "R")
        }
    }

    private fun appendBgLine(parent: JSONObject, bgObj: JSONObject) {
        if (parent.optString("al") == "R") bgObj.put("al", "R")
        val arr = parent.optJSONArray("bg") ?: JSONArray().also { parent.put("bg", it) }
        arr.put(bgObj)
    }

    private fun assignTagAlignments(lines: List<JSONObject>, artistTag: String) {
        val realIdx = lines.indices.filter {
            !lines[it].optBoolean("il", false) &&
            lines[it].optString("t").isNotBlank() &&
            lines[it].optLong("s", -1L) >= 0L
        }
        if (realIdx.size < 4) return
        val artistTokens = artistTag.lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 3 }.toSet()
        val genericTags = setOf("mp3", "prod", "мяу", "meow", "tag", "beats", "produced", "прод")
        for (k in realIdx.indices) {
            if (k >= 2 && k < realIdx.size - 2) continue
            val ln = lines[realIdx[k]]
            val txt = ln.optString("t").trim()
            if (txt.split(Regex("\\s+")).size <= 4) {
                val low = txt.lowercase()
                val wordSet = low.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.toSet()
                if (artistTokens.any { low.contains(it) } || genericTags.any { it in wordSet }) {
                    setLineAlignRight(ln)
                }
            }
        }
    }

    private fun sliceEmissions(em: Emissions, startFrame: Int, endFrame: Int): Emissions {
        val s = startFrame.coerceIn(0, em.frames)
        val e = endFrame.coerceIn(s, em.frames)
        val count = e - s
        val out = Emissions(count, em.vocab)
        if (count > 0) System.arraycopy(em.data, s * em.vocab, out.data, 0, count * em.vocab)
        return out
    }

    private fun isVocalization(word: String): Boolean {
        val clean = word.trim { !it.isLetter() && it != '-' }
        if (!clean.contains('-')) return false
        val parts = clean.split('-').filter { it.isNotEmpty() }
        return parts.size >= 2 && parts.all { it.length <= 2 }
    }

    private fun buildLineSyllables(
        lineText: String,
        measured: List<MeasuredWordTiming>,
        fallbackStartMs: Long,
        fallbackEndMs: Long,
        hardMinMs: Long,
        hardMaxMs: Long,
        nextHintMs: Long = -1L,
        audio: FloatArray? = null,
        allowEnergyFallback: Boolean = false,
        tailMaxMs: Long = hardMaxMs,
        dspGuide: List<JSONObject>? = null
    ): List<JSONObject> {
        val displayWords = lineText.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (displayWords.isEmpty()) return emptyList()

        val rawRanges = Array<Pair<Long, Long>?>(displayWords.size) { null }
        val useDirect = measured.size == displayWords.size
        var mi = 0
        var lastGoodEnd = hardMinMs - 50L
        for (i in displayWords.indices) {
            val w = displayWords[i]
            val cnt = if (useDirect) 1 else wordChunkRx.findAll(w).count().coerceAtLeast(1)
            var sMs = Long.MAX_VALUE; var eMs = Long.MIN_VALUE; var goodCount = 0
            repeat(cnt) {
                if (mi < measured.size) {
                    val m = measured[mi++]
                    if (m.measured && m.endSec > m.startSec + 0.02) {
                        val st = ((m.startSec * 1000.0).roundToLong() - 80L).coerceAtLeast(0L)
                        val et = ((m.endSec * 1000.0).roundToLong() - 5L).coerceAtLeast(st + 45L)
                        sMs = min(sMs, st)
                        eMs = max(eMs, et)
                        goodCount++
                    }
                }
            }
            if (goodCount > 0 && !isVocalization(w)) {
                val cs = sMs.clamp(hardMinMs, hardMaxMs)
                val ce = eMs.clamp(cs, hardMaxMs)
                val dur = ce - cs
                val minExpected = if (w.length >= 8) 65L else 25L
                val maxExpected = when {
                    i == displayWords.lastIndex -> 3500L
                    w.length <= 2 -> 750L
                    w.length <= 4 -> 1150L
                    else -> 2000L
                }
                if (dur in minExpected..maxExpected && cs >= lastGoodEnd - 40L) {
                    val ns = max(cs, lastGoodEnd)
                    val ne = max(ns + 40L, ce).coerceAtMost(hardMaxMs)
                    if (ne > ns + 25L) { rawRanges[i] = ns to ne; lastGoodEnd = ne }
                }
            }
        }

        // Prune outlier clusters separated by large gaps (>2.2s) inside a single line
        val anchors = rawRanges.indices.filter { rawRanges[it] != null }
        if (anchors.size >= 2) {
            val splitGap = if (dspGuide == null) 2200L else 3200L
            val clusters = ArrayList<MutableList<Int>>()
            var curCl = mutableListOf(anchors[0])
            for (k in 1 until anchors.size) {
                val prevA = anchors[k - 1]; val curA = anchors[k]
                if (rawRanges[curA]!!.first - rawRanges[prevA]!!.second > splitGap) {
                    clusters.add(curCl)
                    curCl = mutableListOf(curA)
                } else {
                    curCl.add(curA)
                }
            }
            clusters.add(curCl)
            if (clusters.size >= 2) {
                val best = clusters.maxWithOrNull(compareBy<List<Int>> { it.size }.thenBy { cl ->
                    val endCl = rawRanges[cl.last()]!!.second
                    val startCl = rawRanges[cl.first()]!!.first
                    when {
                        nextHintMs > 0L && endCl <= nextHintMs + 400L -> -kotlin.math.abs(nextHintMs - endCl)
                        else -> -kotlin.math.abs(startCl - fallbackStartMs)
                    }
                })
                for (cl in clusters) {
                    if (cl !== best) {
                        for (idx in cl) rawRanges[idx] = null
                    }
                }
            }
        }

        val filled = Array(displayWords.size) { 0L to 0L }
        var i = 0
        while (i < displayWords.size) {
            val r = rawRanges[i]
            if (r != null) { filled[i] = r; i++; continue }
            var j = i
            while (j < displayWords.size && rawRanges[j] == null) j++
            val gapStart: Long
            val gapEnd: Long
            if (i == 0 && j < displayWords.size) {
                val anchorS = rawRanges[j]!!.first.clamp(hardMinMs, hardMaxMs)
                val estLead = (i until j).sumOf { (displayWords[it].length * 85L + 115L).coerceIn(160L, 900L) }
                val rawS = fallbackStartMs.clamp(hardMinMs, anchorS)
                gapStart = if (anchorS - rawS > estLead + 350L) max(hardMinMs, anchorS - estLead).coerceAtMost(anchorS) else rawS
                gapEnd = anchorS
            } else if (i > 0 && j == displayWords.size) {
                gapStart = filled[i - 1].second.clamp(hardMinMs, hardMaxMs)
                val estTail = (i until j).sumOf { (displayWords[it].length * 90L + 120L).coerceIn(170L, 1000L) }
                val rawE = fallbackEndMs.clamp(min(hardMaxMs, gapStart + 40L), hardMaxMs)
                val minSpan = min(hardMaxMs, gapStart + 45L * (j - i))
                gapEnd = if (rawE - gapStart > estTail + 550L || rawE <= minSpan) (gapStart + estTail).clamp(minSpan, hardMaxMs) else rawE
            } else {
                gapStart = (if (i > 0) filled[i - 1].second else fallbackStartMs).clamp(hardMinMs, hardMaxMs)
                val targetEnd = if (j < displayWords.size) rawRanges[j]!!.first else fallbackEndMs.clamp(min(hardMaxMs, gapStart + 40L), hardMaxMs)
                gapEnd = max(gapStart + 45L * (j - i), targetEnd).coerceAtMost(hardMaxMs)
            }
            val weights = (i until j).map { displayWords[it].length.coerceAtLeast(1) }
            val totalW = weights.sum().coerceAtLeast(1)
            var cur = gapStart
            for (k in i until j) {
                val isLast = k == j - 1
                val dur = ((gapEnd - gapStart) * weights[k - i].toDouble() / totalW).roundToLong().coerceAtLeast(35L)
                val end = if (isLast) gapEnd else min(gapEnd, cur + dur)
                filled[k] = cur to max(cur + 25L, end).coerceAtMost(hardMaxMs)
                cur = filled[k].second
            }
            i = j
        }

        val dspWords = if (dspGuide != null) extractDspWordSpans(displayWords, dspGuide) else null
        if (audio != null && displayWords.size >= 2) {
            refineRepeatedWords(displayWords, filled, hardMaxMs, audio)
            if (allowEnergyFallback && dspGuide != null) {
                val goodCnt = rawRanges.count { it != null }
                val lineSpan = (fallbackEndMs - fallbackStartMs).coerceAtLeast(1L)
                val lowCov = (displayWords.size >= 3 && goodCnt.toFloat() / displayWords.size < 0.42f) ||
                    (displayWords.size == 2 && goodCnt == 0)
                val crampedTail = displayWords.size >= 4 && lineSpan >= 1200L &&
                    (filled.last().second - filled[displayWords.size - 2].first) < 130L &&
                    (filled[0].second - filled[0].first) > lineSpan * 0.45
                val frozenLead = displayWords.size >= 3 && lineSpan >= 1200L &&
                    displayWords[0].length <= 4 &&
                    (filled[0].second - filled[0].first) > lineSpan * 0.48
                val repeatCollapsed = hasCollapsedRepeat(displayWords, filled)
                if (lowCov || crampedTail || frozenLead || repeatCollapsed) {
                    return finalizeDspGuide(dspGuide, displayWords, hardMinMs, hardMaxMs, tailMaxMs, audio)
                }
                if (dspWords != null) {
                    fuseWordsWithDsp(displayWords, rawRanges, filled, dspWords, hardMinMs, hardMaxMs)
                }
            }
        }

        if (audio != null && tailMaxMs > hardMaxMs + 100L) {
            extendSustainedTail(displayWords, filled, hardMaxMs, tailMaxMs, audio)
        }
        smoothWordSpans(displayWords, filled, hardMinMs, hardMaxMs, tailMaxMs)

        val out = ArrayList<JSONObject>(displayWords.size * 2)
        var prevEnd = hardMinMs
        for (wi in displayWords.indices) {
            val word = displayWords[wi]
            val isLastWord = wi == displayWords.lastIndex
            val wCap = if (isLastWord) max(hardMaxMs, tailMaxMs) else hardMaxMs
            val wS = max(prevEnd, filled[wi].first).coerceAtMost(max(hardMinMs, hardMaxMs - 30L))
            val wE = max(wS + 30L, filled[wi].second).coerceAtMost(wCap)
            prevEnd = wE
            val parts = if (isVocalization(word)) listOf(word) else splitWordIntoSyllables(word)
            if (parts.size <= 1 || (wE - wS) < 125L) {
                out.add(JSONObject().put("t", word).put("s", wS).put("e", wE).put("sp", !isLastWord))
            } else {
                val tailBoost = isLastWord && wE > hardMaxMs + 100L
                val pWeights = parts.indices.map { si ->
                    val base = parts[si].length + 0.65
                    if (tailBoost && si == parts.lastIndex) base * 1.75 else base
                }
                val totalW = pWeights.sum()
                var cur = wS
                for (si in parts.indices) {
                    val isLastSyl = si == parts.lastIndex
                    val frac = pWeights[si] / totalW
                    val rawEnd = cur + max(40L, ((wE - wS) * frac).roundToLong())
                    val end = if (isLastSyl) wE else min(wE - 35L * (parts.lastIndex - si), rawEnd).coerceAtLeast(cur + 35L)
                    out.add(JSONObject().put("t", parts[si]).put("s", cur).put("e", min(wE, end)).put("sp", isLastSyl && !isLastWord))
                    cur = min(wE, end)
                }
            }
        }
        return out
    }

    private fun isInstrumentalGap(em: Emissions?, sMs: Long, eMs: Long): Boolean {
        if (em == null || eMs - sMs < 4000L) return true
        val f0 = (((sMs + 450L) * FPS) / 1000.0).toInt().coerceIn(0, em.frames)
        val f1 = (((eMs - 450L) * FPS) / 1000.0).toInt().coerceIn(f0, em.frames)
        val n = f1 - f0
        if (n < 20) return true
        var vocalFrames = 0
        for (f in f0 until f1) {
            if (em[f, 0] < -0.75f) vocalFrames++
        }
        return vocalFrames.toFloat() / n < 0.26f
    }

    private fun smoothWordSpans(
        words: List<String>,
        filled: Array<Pair<Long, Long>>,
        hardMinMs: Long,
        hardMaxMs: Long,
        tailMaxMs: Long
    ) {
        val lineCap = max(hardMaxMs, tailMaxMs)
        for (wi in words.indices) {
            val w = words[wi]
            val letters = w.count { it.isLetterOrDigit() }.coerceAtLeast(1)
            val minSmooth = (letters * 26L + 85L).coerceIn(115L, 260L)
            var wS = filled[wi].first
            var wE = filled[wi].second
            val prevE = if (wi > 0) filled[wi - 1].second else hardMinMs
            val nextS = if (wi + 1 < words.size) filled[wi + 1].first else lineCap

            if (wE - wS < minSmooth) {
                val capE = if (wi + 1 < words.size) max(wE, nextS - 15L) else lineCap
                wE = min(capE, wS + minSmooth)
                if (wE - wS < minSmooth && wS - prevE > 25L) {
                    val pull = min(40L, minSmooth - (wE - wS))
                    wS = max(max(hardMinMs, prevE + 10L), wS - pull)
                }
            }

            if (wi + 1 < words.size) {
                val gap = nextS - wE
                val lastCh = w.trimEnd().lastOrNull()
                val strongPunct = lastCh == '.' || lastCh == '?' || lastCh == '!' || lastCh == ';' || lastCh == '…'
                val maxNaturalDur = max(480L, letters * 110L)
                when {
                    gap in 1L..160L && !strongPunct -> wE = nextS
                    gap in 161L..420L && !strongPunct -> {
                        val bridged = wE + (gap * 70L) / 100L
                        wE = min(nextS - 30L, min(bridged, wS + maxNaturalDur))
                    }
                    gap in 1L..220L && strongPunct -> {
                        wE = min(nextS - 45L, wE + gap / 2L)
                    }
                }
            } else {
                val minEnd = min(lineCap, wS + minSmooth + 65L)
                if (wE < minEnd && lineCap - wE <= 320L) wE = minEnd
            }

            filled[wi] = wS to max(wS + 45L, min(lineCap, wE))
        }
    }

    private fun extendSustainedTail(
        words: List<String>,
        filled: Array<Pair<Long, Long>>,
        hardMaxMs: Long,
        tailMaxMs: Long,
        audio: FloatArray
    ) {
        val lastIdx = words.lastIndex
        val lastWord = words[lastIdx].trim()
        if (lastWord.endsWith(")") || lastWord.endsWith("]")) return
        if (lastWord.none { it.lowercaseChar() in VOWELS }) return
        val (wS, wE) = filled[lastIdx]
        // Only extend genuinely held final words that push right against the line boundary
        if (wE - wS < 220L || hardMaxMs - wE > 180L) return

        val capEnd = min(tailMaxMs, hardMaxMs + 560L)
        if (capEnd <= wE + 60L) return

        val sr = AudioDecoder.TARGET_SR
        val hop = 320 // 20 ms
        val winStart = max(wS, wE - 240L)
        val sIdx = ((winStart * sr) / 1000L).toInt().coerceIn(0, audio.size)
        val eIdx = ((capEnd * sr) / 1000L).toInt().coerceIn(sIdx, audio.size)
        val nF = (eIdx - sIdx) / hop
        if (nF < 8) return

        val rms = FloatArray(nF)
        for (f in 0 until nF) {
            var sum = 0.0
            val base = sIdx + f * hop
            for (k in 0 until hop) { val v = audio[base + k]; sum += v * v }
            rms[f] = kotlin.math.sqrt(sum / hop).toFloat()
        }
        val bndF = (((wE - winStart) / 20L).toInt()).coerceIn(3, nF - 2)
        var bndRef = 0f
        for (f in (bndF - 3) until bndF) bndRef += rms[f]
        bndRef /= 3f
        if (bndRef < 1e-4f) return

        // Require continuous strong vocal energy (>=52% of boundary level) without any breath dip
        val holdThr = bndRef * 0.44f
        var lastHold = bndF - 1
        var dipRun = 0
        for (f in bndF until nF) {
            if (rms[f] >= holdThr) {
                lastHold = f
                dipRun = 0
            } else {
                dipRun++
                if (dipRun >= 2) break // >= 40 ms dip => vocal ended or new phrase attacked
            }
        }
        val newEnd = (winStart + (lastHold + 1) * 20L).clamp(wE, capEnd)
        if (newEnd > wE + 60L) filled[lastIdx] = wS to newEnd
    }

    private fun extractJsonSylList(arr: JSONArray?): List<JSONObject>? {
        if (arr == null || arr.length() == 0) return null
        val out = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: return null
            if (o.optLong("s", -1L) < 0L) return null
            out.add(JSONObject(o.toString()))
        }
        return out
    }

    private fun computeCamSpan(lineText: String, syls: List<JSONObject>, fallbackS: Long, fallbackE: Long): Pair<Long, Long> {
        val t = lineText.trim()
        if (t.startsWith('(') && syls.size >= 3) {
            val closeIdx = t.indexOf(')')
            if (closeIdx in 1 until t.length - 3) {
                val prefixLen = t.substring(0, closeIdx + 1).count { !it.isWhitespace() }
                var acc = 0
                for (i in syls.indices) {
                    acc += syls[i].optString("t").count { !it.isWhitespace() }
                    if (acc >= prefixLen && i + 1 < syls.size) {
                        val afterS = syls[i + 1].optLong("s", fallbackS)
                        if (fallbackE - afterS >= 650L) return afterS to fallbackE
                        break
                    }
                }
            }
        }
        return fallbackS to fallbackE
    }

    private fun extractDspWordSpans(words: List<String>, dspGuide: List<JSONObject>): Array<Pair<Long, Long>?>? {
        if (words.isEmpty() || dspGuide.isEmpty()) return null
        val groups = ArrayList<Pair<Long, Long>>()
        var gs = dspGuide[0].optLong("s", 0L)
        var ge = dspGuide[0].optLong("e", gs + 40L)
        for (i in dspGuide.indices) {
            val o = dspGuide[i]
            if (i > 0 && dspGuide[i - 1].optBoolean("sp", true)) {
                groups.add(gs to max(gs + 30L, ge))
                gs = o.optLong("s", ge)
                ge = o.optLong("e", gs + 40L)
            } else {
                ge = max(ge, o.optLong("e", gs + 40L))
            }
        }
        groups.add(gs to max(gs + 30L, ge))
        if (groups.size == words.size) {
            return Array(words.size) { groups[it] }
        }
        val out = arrayOfNulls<Pair<Long, Long>>(words.size)
        var si = 0
        for (wi in words.indices) {
            val need = words[wi].count { !it.isWhitespace() }
            if (need <= 0 || si >= dspGuide.size) return null
            var acc = 0
            val ws = dspGuide[si].optLong("s", 0L)
            var we = ws + 30L
            while (si < dspGuide.size && acc < need) {
                acc += dspGuide[si].optString("t").count { !it.isWhitespace() }
                we = max(we, dspGuide[si].optLong("e", ws + 30L))
                si++
            }
            if (acc != need) return null
            out[wi] = ws to we
        }
        return out
    }

    private fun hasCollapsedRepeat(words: List<String>, filled: Array<Pair<Long, Long>>): Boolean {
        if (words.size < 3) return false
        var i = 0
        while (i < words.size) {
            val k = normRepeatKey(words[i])
            if (k.length < 2) { i++; continue }
            var j = i + 1
            while (j < words.size && normRepeatKey(words[j]) == k) j++
            if (j - i >= 2) {
                var minD = Long.MAX_VALUE; var maxD = 0L
                for (r in i until j) {
                    val d = filled[r].second - filled[r].first
                    if (d < minD) minD = d
                    if (d > maxD) maxD = d
                }
                if ((minD < 160L && maxD > minD * 2.4) || (maxD > 1100L && maxD > minD * 3.2)) return true
            }
            i = j
        }
        return false
    }

    private fun fuseWordsWithDsp(
        words: List<String>,
        rawRanges: Array<Pair<Long, Long>?>,
        filled: Array<Pair<Long, Long>>,
        dspWords: Array<Pair<Long, Long>?>,
        hardMinMs: Long,
        hardMaxMs: Long
    ) {
        for (i in words.indices) {
            val dw = dspWords[i] ?: continue
            val (ds, de) = dw
            val (cs, ce) = filled[i]
            val prevEnd = if (i > 0) filled[i - 1].second else hardMinMs
            val nextStart = if (i + 1 < words.size) filled[i + 1].first else hardMaxMs
            val isLeadParen = i == 0 && words[0].startsWith("(") && cs > ds + 180L
            val isUnmeasured = rawRanges[i] == null
            val isGlitchStretch = i < words.lastIndex && words[i].length <= 5 &&
                (ce - cs) > 500L && (ce - cs) > (de - ds) * 1.9
            if (isUnmeasured || isLeadParen || isGlitchStretch) {
                val ns = ds.clamp(prevEnd, max(prevEnd, nextStart - 40L))
                val ne = de.clamp(min(hardMaxMs, ns + 35L), min(hardMaxMs, max(ns + 40L, nextStart)))
                if (ne > ns + 25L) filled[i] = ns to ne
            }
        }
    }

    private fun finalizeDspGuide(
        dspGuide: List<JSONObject>,
        displayWords: List<String>,
        hardMinMs: Long,
        hardMaxMs: Long,
        tailMaxMs: Long,
        audio: FloatArray
    ): List<JSONObject> {
        val out = ArrayList<JSONObject>(dspGuide.size)
        var prevEnd = hardMinMs
        for (i in dspGuide.indices) {
            val o = JSONObject(dspGuide[i].toString())
            val rawS = o.optLong("s", prevEnd)
            val rawE = o.optLong("e", rawS + 60L)
            val ns = max(prevEnd, rawS.clamp(hardMinMs, max(hardMinMs, hardMaxMs - 30L)))
            val ne = max(ns + 30L, rawE).coerceAtMost(hardMaxMs)
            o.put("s", ns); o.put("e", ne)
            out.add(o)
            prevEnd = ne
        }
        if (out.isNotEmpty() && tailMaxMs > hardMaxMs + 100L) {
            val lastWord = displayWords.lastOrNull().orEmpty()
            val lastO = out.last()
            val fakeFilled = arrayOf(lastO.optLong("s") to lastO.optLong("e"))
            extendSustainedTail(listOf(lastWord), fakeFilled, hardMaxMs, tailMaxMs, audio)
            lastO.put("e", fakeFilled[0].second)
        }
        return out
    }

    private fun normRepeatKey(w: String): String =
        w.lowercase().filter { it.isLetterOrDigit() }

    private fun refineRepeatedWords(
        words: List<String>,
        filled: Array<Pair<Long, Long>>,
        hardMaxMs: Long,
        audio: FloatArray
    ) {
        val sr = AudioDecoder.TARGET_SR
        val hop = 320 // 20 ms
        var i = 0
        while (i < words.lastIndex) {
            val key = normRepeatKey(words[i])
            if (key.length < 2) { i++; continue }
            var runEnd = i
            while (runEnd + 1 < words.size && normRepeatKey(words[runEnd + 1]) == key) runEnd++
            val cnt = runEnd - i + 1
            if (cnt >= 2) {
                val spanStart = filled[i].first
                val curEnd = filled[runEnd].second
                val maxEnd = if (runEnd + 1 < words.size) filled[runEnd + 1].first else hardMaxMs
                if (maxEnd - curEnd >= 220L && maxEnd - spanStart >= 360L) {
                    val sIdx = ((spanStart * sr) / 1000L).toInt().coerceIn(0, audio.size)
                    val eIdx = ((maxEnd * sr) / 1000L).toInt().coerceIn(sIdx, audio.size)
                    val nFrames = (eIdx - sIdx) / hop
                    if (nFrames >= 12) {
                        val raw = FloatArray(nFrames)
                        for (f in 0 until nFrames) {
                            var sum = 0.0
                            val base = sIdx + f * hop
                            for (k in 0 until hop) { val v = audio[base + k]; sum += v * v }
                            raw[f] = kotlin.math.sqrt(sum / hop).toFloat()
                        }
                        val rms = FloatArray(nFrames) { f ->
                            0.25f * raw[max(0, f - 1)] + 0.5f * raw[f] + 0.25f * raw[min(nFrames - 1, f + 1)]
                        }
                        var peak = 0f
                        for (v in rms) if (v > peak) peak = v
                        if (peak > 1e-4f) {
                            var lastAct = nFrames - 1
                            val thresh = peak * 0.22f
                            while (lastAct > 0 && rms[lastAct] < thresh) lastAct--
                            val vocalEnd = (spanStart + (lastAct + 1) * 20L).clamp(curEnd, maxEnd)
                            if (vocalEnd - curEnd >= 220L) {
                                if (cnt == 2) {
                                    val totF = ((vocalEnd - spanStart) / 20L).toInt().coerceIn(6, nFrames)
                                    val loF = max(3, (totF * 0.28f).toInt())
                                    val hiF = min(totF - 3, (totF * 0.74f).toInt())
                                    var bestF = -1
                                    var bestScore = Float.NEGATIVE_INFINITY
                                    for (f in loF..hiF) {
                                        var preMin = rms[f]
                                        for (q in max(0, f - 2)..f) if (rms[q] < preMin) preMin = rms[q]
                                        var postMax = 0f
                                        for (q in (f + 1)..min(totF - 1, f + 5)) if (rms[q] > postMax) postMax = rms[q]
                                        val centerDist = kotlin.math.abs(f - totF * 0.5f) / totF
                                        val sc = (postMax - preMin) - 0.3f * preMin - 0.12f * peak * centerDist
                                        if (sc > bestScore) { bestScore = sc; bestF = f }
                                    }
                                    val splitMs = if (bestF > 0 && bestScore > peak * 0.08f) spanStart + bestF * 20L
                                        else (spanStart + vocalEnd) / 2L
                                    val safeSplit = splitMs.clamp(spanStart + 80L, max(spanStart + 80L, vocalEnd - 80L))
                                    filled[i] = spanStart to max(spanStart + 60L, safeSplit - 20L)
                                    filled[i + 1] = safeSplit to max(safeSplit + 60L, vocalEnd)
                                } else {
                                    val step = (vocalEnd - spanStart) / cnt
                                    for (k in 0 until cnt) {
                                        val a = spanStart + k * step
                                        val b = if (k == cnt - 1) vocalEnd else spanStart + (k + 1) * step
                                        filled[i + k] = a to max(a + 40L, b)
                                    }
                                }
                            }
                        }
                    }
                }
                i = runEnd + 1
            } else i++
        }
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
            if (cut > start && cut < word.length) { res.add(word.substring(start, cut)); start = cut }
        }
        if (start < word.length) res.add(word.substring(start))
        return res.ifEmpty { listOf(word) }
    }
}
