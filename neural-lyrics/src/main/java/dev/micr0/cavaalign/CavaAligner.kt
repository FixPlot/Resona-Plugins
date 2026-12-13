// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.micr0.cavaalign

import kotlin.math.max
import kotlin.math.min

/**
 * CavaAlign forced aligner: model emissions + text -> a start and end time for every word.
 *
 * Kotlin port of `cavaalign/align.py`; given the same emissions it produces the same timings.
 *
 * ```
 * val model = CavaAlignModel(modelPath)
 * val aligner = CavaAligner.fromText(text)
 * val words = aligner.align(model.logProbs(audio16kMono)).words
 * ```
 */

/** Per-frame log-probabilities over the vocabulary, row-major [frames][vocab]. One frame is 20 ms. */
class Emissions(val frames: Int, val vocab: Int) {
    val data: FloatArray = FloatArray(frames * vocab)

    operator fun get(t: Int, c: Int): Float = data[t * vocab + c]
    fun row(t: Int): FloatArray = data.copyOfRange(t * vocab, (t + 1) * vocab)

    companion object {
        fun fromMatrix(m: Array<FloatArray>): Emissions {
            val e = Emissions(m.size, m[0].size)
            for (t in m.indices) System.arraycopy(m[t], 0, e.data, t * e.vocab, e.vocab)
            return e
        }
    }
}

/** Alignment settings. The defaults match `align_config.json`. */
data class AlignParams(
    val blank: Int = 0,
    /** Added to the frame's best non-blank log-prob for a frame of sound that is not in the text. */
    val logAudioSkip: Float = -5.0f,
    /** Cost per character of text that is never spoken. */
    val logTextSkip: Float = -4.0f,
    /** Cost per character of unspoken leading text (front matter). See [freeTextPrefix]. */
    val logPrefixSkip: Float = -0.15f,
    /** How many leading characters may be skipped at [logPrefixSkip]. */
    val maxPrefixTokens: Int = 6000,
    val freeTextPrefix: Boolean = true,
    /** Lower bound on emission scores. */
    val emitFloor: Float = -20.0f,
    /** Band half-width in characters; 0 disables banding. */
    val band: Int = 512,
)

/** Frame span of one character of the expanded text. [unmatched] means the span is inherited. */
data class CharSpan(
    val charIndex: Int,
    val startFrame: Int,
    val endFrame: Int,          // exclusive
    val skippedText: Boolean = false,
    val unmatched: Boolean = false,
    val space: Boolean = false,
)

/** Start and end of word [wordIndex] in seconds. */
data class WordTiming(val wordIndex: Int, val startSec: Double, val endSec: Double)

/**
 * A word timing plus whether it was measured: more than half of the word's characters were
 * matched to audio. Unmeasured words inherit the previous word's position.
 */
data class MeasuredWordTiming(
    val wordIndex: Int,
    val startSec: Double,
    val endSec: Double,
    val measured: Boolean,
) {
    fun toWordTiming() = WordTiming(wordIndex, startSec, endSec)
}

/** Diagnostics from one alignment. */
data class AlignReport(
    val chars: List<CharSpan>,
    val totalScore: Double,
    val frames: Int,
    val audioSkips: Int,
    val textSkips: Int,
    val unmatched: Int,
    val prefixSkipped: Int,
    val matchedFrames: Int,
) {
    /** Fraction of audio frames accounted for by the text. */
    val audioMatchedFraction: Double get() = matchedFrames.toDouble() / max(1, frames)

    /** Fraction of non-space characters after the prefix that were matched to audio. */
    val spokenFraction: Double
        get() {
            val ev = chars.subList(min(prefixSkipped, chars.size), chars.size).filter { !it.space }
            return if (ev.isEmpty()) 0.0 else ev.count { !it.unmatched }.toDouble() / ev.size
        }

    /** Fraction of the text treated as unspoken front matter. */
    val prefixRatio: Double get() = prefixSkipped.toDouble() / max(1, chars.size)

    /** True when the recording most likely does not correspond to the text. */
    val isProbableMismatch: Boolean get() = prefixRatio > 0.25 && audioMatchedFraction < 0.5
}

/**
 * Text expanded into alignable characters, with the map back to word indices.
 *
 * Built by [CavaAligner.expandText] and [Romanizer.expansion].
 */
class Expansion(
    val text: String,
    /** Expanded char index -> word index, or -1 for an inter-word space. */
    val charToWord: IntArray,
    val words: List<String>,
)

/** Backpointer arc ids; the same as `cavaalign/align.py`. */
private const val ARC_BLANK = 0
private const val ARC_EMIT = 1
private const val ARC_AUDIO_SKIP = 2
private const val ARC_TEXT_SKIP = 3
private const val ARC_EXTEND = 4

private const val BIG = -1.0e18f

class CavaAligner(
    private val expansion: Expansion,
    private val tokenIds: IntArray,
    private val isSpace: BooleanArray,
    private val params: AlignParams = AlignParams(),
    private val frameShiftSec: Double = FRAME_SHIFT_SEC,
) {
    private val j = tokenIds.size

    /**
     * Align [em] against the whole text. [offsetSec] is added to every time.
     *
     * Memory is about `2 * frames * (2 * band + maxPrefixTokens)` bytes for long texts, so align
     * long books a chapter or section at a time, each with its own audio.
     */
    fun align(em: Emissions, offsetSec: Double = 0.0, padSec: Double = 0.0): AlignResult {
        val t = em.frames
        if (t == 0 || j == 0) {
            return AlignResult(emptyList(), 0.0, t, 0, 0, j, 0, emptyList())
        }
        val (lo, hi, width) = bandLimits(t)
        val bpIn = ByteArray(t * width).apply { fill(255.toByte()) }
        val bpBd = ByteArray(t * width).apply { fill(255.toByte()) }
        val (sIn, sBd) = forward(em, lo, hi, width, bpIn, bpBd)
        val bucket = if (sIn > sBd) 1 else 0
        val score = max(sIn, sBd).toDouble()
        if (score <= BIG / 2f) {
            val chars = (0 until j).map { CharSpan(it, 0, 0, unmatched = true, space = isSpace[it]) }
            val report = AlignReport(chars, Double.NEGATIVE_INFINITY, t, 0, 0, j, 0, 0)
            return AlignResult(chars, report.totalScore, t, 0, 0, j, 0,
                toWords(chars, offsetSec, padSec), report)
        }
        val (chars, report) = backtrack(lo, t, width, score, bucket, bpIn, bpBd)
        val words = toWords(chars, offsetSec, padSec, em = em)
        return AlignResult(chars, report.totalScore, t, report.audioSkips, report.textSkips,
            report.unmatched, report.prefixSkipped, words, report)
    }

    data class AlignResult(
        val chars: List<CharSpan>,
        val score: Double,
        val frames: Int,
        val audioSkips: Int,
        val textSkips: Int,
        val unmatched: Int,
        val prefixSkipped: Int,
        val words: List<MeasuredWordTiming>,
        val report: AlignReport? = null,
    )

    // --------------------------------------------------------------------- DP

    private fun emissionAt(em: Emissions, t: Int, k: Int, blankLogp: Float): Float {
        if (isSpace[k]) return blankLogp           // a word gap is silence: scored by blank
        return max(em[t, tokenIds[k]], params.emitFloor)
    }

    /** Runs the forward pass and returns the terminal (inside, boundary) scores. */
    private fun forward(
        em: Emissions, lo: IntArray, hi: IntArray, width: Int,
        bpIn: ByteArray, bpBd: ByteArray,
    ): Pair<Float, Float> {
        // Best non-blank log-prob per frame; prices the audio-skip arc.
        val speechCol = FloatArray(em.frames) { t ->
            var best = Float.NEGATIVE_INFINITY
            for (c in 0 until em.vocab) {
                if (c == params.blank) continue
                val v = em[t, c]
                if (v > best) best = v
            }
            if (best < params.emitFloor) params.emitFloor else best
        }
        var pIn = FloatArray(j + 1) { BIG }
        var pBd = FloatArray(j + 1) { BIG }
        var cIn = FloatArray(j + 1) { BIG }
        var cBd = FloatArray(j + 1) { BIG }
        // Initial row: unspoken leading text is nearly free.
        if (params.freeTextPrefix) {
            val cap = min(params.maxPrefixTokens, j)
            for (k in 0..cap) pBd[k] = k * params.logPrefixSkip
        } else {
            pBd[0] = 0f
        }

        // Row buffers are swapped, so slots outside the current band are reset to BIG.
        var prevA = 0
        var prevB = 0
        var cDlo = 0
        var cDhi = j + 1
        var pDlo = 0
        var pDhi = j + 1
        for (t in 0 until em.frames) {
            val a = lo[t]
            val b = hi[t]
            for (k in prevA until a) { pIn[k] = BIG; pBd[k] = BIG }
            for (k in b until prevB) { pIn[k] = BIG; pBd[k] = BIG }
            prevA = a
            prevB = b
            for (k in cDlo until min(a, cDhi)) { cIn[k] = BIG; cBd[k] = BIG }
            for (k in max(b, cDlo) until cDhi) { cIn[k] = BIG; cBd[k] = BIG }
            cDlo = a
            cDhi = b
            val bt = em[t, params.blank]
            val rowIn = t * width
            for (k in a until b) {
                cIn[k] = BIG
                cBd[k] = BIG
                val off = rowIn + (k - a)
                val pInK = pIn[k]
                val pBdK = pBd[k]
                val pAny = max(pInK, pBdK)
                var best = BIG
                var choice = 255
                if (pAny > BIG / 2f) {
                    val srcK = if (pInK >= pBdK) 1 else 0
                    best = pAny + bt                                   // blank
                    choice = ARC_BLANK * 2 + srcK
                    val cand = pAny + speechCol[t] + params.logAudioSkip  // audio skip
                    if (cand > best) {
                        best = cand
                        choice = ARC_AUDIO_SKIP * 2 + srcK
                    }
                }
                cBd[k] = best
                bpBd[off] = choice.toByte()

                var besti = BIG
                var choicei = 255
                if (k > 0) {
                    val e = emissionAt(em, t, k - 1, bt)
                    val qIn = pIn[k - 1]
                    val qBd = pBd[k - 1]
                    val qAny = max(qIn, qBd)
                    var cand = qAny + e                                // emit char k-1
                    if (cand > besti) {
                        besti = cand
                        choicei = ARC_EMIT * 2 + if (qIn >= qBd) 1 else 0
                    }
                    cand = pInK + e                                    // extend char k-1
                    if (cand > besti) {
                        besti = cand
                        choicei = ARC_EXTEND * 2 + 1
                    }
                }
                cIn[k] = besti
                bpIn[off] = choicei.toByte()
            }
            // text skip: exclusive running max over k within this frame
            var run = BIG
            var runBucket = 0
            for (k in a until b) {
                val cand = run + k * params.logTextSkip
                if (cand > cBd[k]) {
                    cBd[k] = cand
                    bpBd[rowIn + (k - a)] = (ARC_TEXT_SKIP * 2 + runBucket).toByte()
                }
                val v: Float
                val vb: Int
                if (cIn[k] >= cBd[k]) { v = cIn[k]; vb = 1 } else { v = cBd[k]; vb = 0 }
                val shifted = v - k * params.logTextSkip
                if (shifted > run) { run = shifted; runBucket = vb }
            }
            val tIn = pIn; pIn = cIn; cIn = tIn
            val tBd = pBd; pBd = cBd; cBd = tBd
            val tLo = pDlo; pDlo = cDlo; cDlo = tLo
            val tHi = pDhi; pDhi = cDhi; cDhi = tHi
        }
        for (k in prevB..j) { pIn[k] = BIG; pBd[k] = BIG }
        for (k in 0 until min(pDlo, j + 1)) { pIn[k] = BIG; pBd[k] = BIG }
        return pIn[j] to pBd[j]
    }

    /** Per-frame half-open band [lo, hi) over character index, non-decreasing in t. */
    private fun bandLimits(t: Int): Triple<IntArray, IntArray, Int> {
        val lo = IntArray(t)
        val hi = IntArray(t)
        if (params.band > 0) {
            // Band center: straight line from (0, 0) to (t-1, j).
            val span = max(1, t - 1)
            val slope = j.toDouble() / span.toDouble()
            for (k in 0 until t) {
                val c = if (t > 1 && k == t - 1) j else (k * slope).toInt()
                lo[k] = min(j, max(0, c - params.band))
                hi[k] = min(j + 1, max(1, c + params.band + 1))
            }
            // With a free prefix the path may start up to `cap` characters ahead of the center,
            // so the upper edge is widened by that amount, decaying to zero at the last frame.
            if (params.freeTextPrefix) {
                val cap = min(params.maxPrefixTokens, j)
                for (k in 0 until t) {
                    val fracLeft = 1.0 - k.toDouble() / span.toDouble()
                    hi[k] = min(j + 1, hi[k] + Math.rint(cap * fracLeft).toInt())
                }
            }
        } else {
            for (k in 0 until t) { lo[k] = 0; hi[k] = j + 1 }
        }
        for (k in 1 until t) {
            if (lo[k] < lo[k - 1]) lo[k] = lo[k - 1]
            if (hi[k] < hi[k - 1]) hi[k] = hi[k - 1]
        }
        lo[0] = 0
        hi[t - 1] = j + 1
        for (k in 0 until t) {
            lo[k] = min(lo[k], j)
            hi[k] = max(hi[k], lo[k] + 1)
            hi[k] = min(hi[k], j + 1)
        }
        var width = 0
        for (k in 0 until t) {
            val hiNext = if (k + 1 < t) hi[k + 1] else j + 1
            width = max(width, hiNext - lo[k])
        }
        return Triple(lo, hi, width + 1)
    }

    private fun backtrack(
        lo: IntArray, t: Int, width: Int, score: Double, startBucket: Int,
        bpIn: ByteArray, bpBd: ByteArray,
    ): Pair<List<CharSpan>, AlignReport> {
        val starts = IntArray(j) { -1 }
        val ends = IntArray(j)
        val skipped = BooleanArray(j)
        var audioSkips = 0
        var textSkips = 0
        var matchedFrames = 0
        var prefixSkipped = 0
        var tt = t
        var jj = j
        var bucket = startBucket
        var guard = (t + j) * 4L + 64
        while ((tt > 0 || jj > 0) && guard-- > 0) {
            if (tt == 0) {
                // audio exhausted: the remaining leading text is unspoken front matter
                jj--
                if (jj >= 0) { prefixSkipped++; skipped[jj] = true }
                bucket = 0
                continue
            }
            val col = jj - lo[tt - 1]
            check(col in 0 until width) { "backtrack out of band at t=$tt j=$jj" }
            val off = (tt - 1) * width + col
            val raw = (if (bucket == 1) bpIn[off] else bpBd[off]).toInt() and 0xFF
            if (raw == 255) break
            val arc = raw / 2
            val src = raw % 2
            when (arc) {
                ARC_BLANK -> { tt--; bucket = src }
                ARC_AUDIO_SKIP -> { tt--; audioSkips++; bucket = src }
                ARC_EMIT -> {
                    tt--; jj--
                    record(starts, ends, jj, tt)
                    matchedFrames++
                    bucket = src
                }
                ARC_EXTEND -> {
                    tt--
                    record(starts, ends, jj - 1, tt)
                    matchedFrames++
                    bucket = src
                }
                else -> {
                    jj--; textSkips++
                    if (jj >= 0) skipped[jj] = true
                    bucket = src
                }
            }
        }
        val chars = ArrayList<CharSpan>(j)
        var unmatched = 0
        var lastEnd = 0
        for (k in 0 until j) {
            if (starts[k] >= 0) {
                lastEnd = ends[k]
                chars.add(CharSpan(k, starts[k], ends[k], skipped[k], false, isSpace[k]))
            } else {
                unmatched++
                chars.add(CharSpan(k, lastEnd, lastEnd, skipped[k], true, isSpace[k]))
            }
        }
        val report = AlignReport(chars, score, t, audioSkips, textSkips, unmatched,
            prefixSkipped, matchedFrames)
        return chars to report
    }

    /** Record that character [k] was spoken at frame [t]. */
    private fun record(starts: IntArray, ends: IntArray, k: Int, t: Int) {
        if (k < 0) return
        if (starts[k] < 0 || t < starts[k]) starts[k] = t
        if (t + 1 > ends[k]) ends[k] = t + 1
    }

    // --------------------------------------------------------------------- words

    /**
     * Character spans -> word timings.
     *
     * With [em], each word's end is moved to the blank peak within 8 frames after it (never past
     * the next word's start). Starts are moved earlier by [startOffsetSec] (default one frame).
     * Times never go backwards.
     */
    fun toWords(
        chars: List<CharSpan>, offsetSec: Double = 0.0, padSec: Double = 0.0,
        startOffsetSec: Double? = null, em: Emissions? = null,
    ): List<MeasuredWordTiming> {
        val nWords = expansion.words.size
        val c2w = expansion.charToWord
        val shift = startOffsetSec ?: frameShiftSec
        val snap = if (em != null) snapWordEnds(em, chars, nWords) else null
        val nChars = IntArray(nWords)
        val nHit = IntArray(nWords)
        val starts = DoubleArray(nWords) { Double.POSITIVE_INFINITY }
        val ends = DoubleArray(nWords) { Double.NEGATIVE_INFINITY }
        for (sp in chars) {
            if (sp.charIndex >= c2w.size) continue
            val wi = c2w[sp.charIndex]
            if (wi < 0) continue
            nChars[wi]++
            if (sp.unmatched) continue
            nHit[wi]++
            val sFrame: Int
            val eFrame: Int
            if (snap != null && snap.first[wi] >= 0) {
                sFrame = snap.first[wi]; eFrame = snap.second[wi]
            } else {
                sFrame = sp.startFrame; eFrame = sp.endFrame
            }
            val eRel = eFrame * frameShiftSec
            val sRel = max(0.0, min(sFrame * frameShiftSec - shift, eRel))
            val s = sRel + offsetSec
            val e = eRel + offsetSec
            if (s < starts[wi]) starts[wi] = s
            if (e > ends[wi]) ends[wi] = e
        }
        val out = ArrayList<MeasuredWordTiming>(nWords)
        var lastEnd = 0.0
        for (wi in 0 until nWords) {
            val measured = nChars[wi] > 0 && nHit[wi] * 2 > nChars[wi]
            var s = starts[wi]
            var e = ends[wi]
            if (s == Double.POSITIVE_INFINITY) s = lastEnd
            if (e == Double.NEGATIVE_INFINITY || e < s) e = s + frameShiftSec
            if (lastEnd > 0 && s < lastEnd - frameShiftSec) s = lastEnd - frameShiftSec
            if (e < s) e = s
            if (measured) lastEnd = max(lastEnd, e)
            out.add(MeasuredWordTiming(wi, max(0.0, s - padSec), e + padSec, measured))
        }
        return out
    }

    /** Per-word (start, end) frames with ends moved to the following blank peak; -1 if unmeasured. */
    private fun snapWordEnds(em: Emissions, chars: List<CharSpan>, nWords: Int,
                             maxExpand: Int = 8): Pair<IntArray, IntArray> {
        val t = em.frames
        val c2w = expansion.charToWord
        val starts = IntArray(nWords) { -1 }
        val ends = IntArray(nWords) { -1 }
        for (sp in chars) {
            if (sp.charIndex >= c2w.size) break
            val wi = c2w[sp.charIndex]
            if (wi < 0 || sp.unmatched) continue
            if (starts[wi] < 0 || sp.startFrame < starts[wi]) starts[wi] = sp.startFrame
            if (ends[wi] < 0 || sp.endFrame > ends[wi]) ends[wi] = sp.endFrame
        }
        for (wi in 0 until nWords) {
            if (starts[wi] < 0) continue
            val e = ends[wi]
            val nextStart = if (wi + 1 < nWords) starts[wi + 1] else -1
            val lo = min(max(e, 0), t)
            val hi = if (nextStart < 0) t else min(t, nextStart)
            val stop = min(hi, lo + maxExpand)
            if (hi - lo > 0 && stop > lo) {
                var peak = lo
                var best = em[lo, params.blank]
                for (f in lo + 1 until stop) {
                    val v = em[f, params.blank]
                    if (v > best) { best = v; peak = f }
                }
                ends[wi] = max(e, peak)
            }
        }
        return starts to ends
    }

    companion object {
        /** Frame duration of cavaalign.onnx (`frame_shift_sec` in align_config.json). */
        const val FRAME_SHIFT_SEC = 0.02

        /** Output classes of cavaalign.onnx (`vocab_tokens` in align_config.json). */
        val VOCAB_TOKENS: List<String> = listOf("<blank>") +
            "aienoutsrmkldghybpwcvjzf'qx".map { it.toString() } + listOf("<unk>")

        /** Word segmentation: letter/digit runs with apostrophe continuations. */
        private val WORD_RE = Regex("[\\p{L}\\p{Nd}]+(?:['’][\\p{L}]+)*")

        /**
         * Rewrite text into alignable characters plus the map back to word indices.
         *
         * One space per inter-word gap (word -1); digit runs are replaced by an English reading.
         * The output keeps the original script; pass it through [Romanizer.expansion].
         */
        fun expandText(text: String): Expansion {
            val out = StringBuilder()
            val c2w = ArrayList<Int>()
            val words = ArrayList<String>()
            fun put(s: String, wi: Int) {
                for (ch in s) { out.append(ch); c2w.add(wi) }
            }
            for (m in WORD_RE.findAll(text)) {
                val word = m.value
                val wi = words.size
                words.add(word)
                if (out.isNotEmpty() && out[out.length - 1] != ' ') put(" ", -1)
                val core = word.trim { !it.isLetterOrDigit() }
                if (core.isEmpty()) { put(word, wi); continue }
                if (core.all { it.isDigit() }) {
                    val readings = numberReadings(core)
                    put(readings.firstOrNull { r -> r.any { it.isLetter() } } ?: readings.first(), wi)
                    continue
                }
                put(word, wi)
            }
            return Expansion(out.toString(), c2w.toIntArray(), words)
        }

        /** [expandText] followed by [Romanizer.expansion]: ready for [tokenize]. */
        fun prepareText(text: String): Expansion = Romanizer.expansion(expandText(text))

        /** Token ids and space flags for a romanized expansion. A space maps to blank (id 0). */
        fun tokenize(exp: Expansion, vocabTokens: List<String> = VOCAB_TOKENS): Pair<IntArray, BooleanArray> {
            val index = HashMap<Char, Int>()
            for ((i, tok) in vocabTokens.withIndex()) if (tok.length == 1) index[tok[0]] = i
            val unk = vocabTokens.indexOf("<unk>")
            require(unk >= 0 && vocabTokens[0] == "<blank>") { "unexpected vocabulary" }
            val ids = IntArray(exp.text.length)
            val space = BooleanArray(exp.text.length)
            for ((i, ch) in exp.text.withIndex()) {
                space[i] = ch == ' '
                ids[i] = if (space[i]) 0 else index[ch.lowercaseChar()] ?: unk
            }
            return ids to space
        }

        /** Build an aligner for [text]: expand, romanize and tokenize it. */
        fun fromText(
            text: String,
            params: AlignParams = AlignParams(),
            vocabTokens: List<String> = VOCAB_TOKENS,
            frameShiftSec: Double = FRAME_SHIFT_SEC,
        ): CavaAligner {
            val exp = prepareText(text)
            val (ids, space) = tokenize(exp, vocabTokens)
            return CavaAligner(exp, ids, space, params, frameShiftSec)
        }

        /** Plausible English spoken forms of a digit run, likeliest first. */
        fun numberReadings(digits: String): List<String> {
            val n = digits.toLongOrNull()
                ?: return listOf(digits, digits.map { ONES[it.digitToInt()] }.joinToString(" "))
            val cardinal = numberToWords(n)
            val out = ArrayList<String>()
            if (digits.length == 4) {
                val hi = digits.substring(0, 2).toInt()
                val lo = digits.substring(2).toInt()
                if (hi in 10..99) {
                    when {
                        lo == 0 -> out.add("${numberToWords(hi.toLong())} hundred")
                        lo < 10 -> {
                            out.add("${numberToWords(hi.toLong())} oh ${ONES[lo]}")
                            out.add("${numberToWords(hi.toLong())} ${numberToWords(lo.toLong())}")
                        }
                        else -> out.add("${numberToWords(hi.toLong())} ${numberToWords(lo.toLong())}")
                    }
                }
            }
            val yearLike = digits.length in 3..4 && n in 100..2100 && out.isNotEmpty()
            if (!yearLike) {
                out.clear()
                out.add(cardinal)
            }
            if (cardinal !in out) out.add(cardinal)
            out.add(digits.map { ONES[it.digitToInt()] }.joinToString(" "))
            return out.distinct().filter { it.isNotEmpty() }
        }

        private val ONES = listOf(
            "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
            "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen",
            "eighteen", "nineteen")
        private val TENS = listOf(
            "", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")

        fun numberToWords(n: Long): String {
            if (n < 0) return "negative ${numberToWords(-n)}"
            if (n < 20) return ONES[n.toInt()]
            if (n < 100) {
                val t = (n / 10).toInt(); val o = (n % 10).toInt()
                return TENS[t] + (if (o == 0) "" else " ${ONES[o]}")
            }
            if (n < 1000) {
                val h = (n / 100).toInt(); val r = n % 100
                return "${ONES[h]} hundred" + (if (r == 0L) "" else " ${numberToWords(r)}")
            }
            if (n < 1_000_000) {
                val th = n / 1000; val r = n % 1000
                return "${numberToWords(th)} thousand" + (if (r == 0L) "" else " ${numberToWords(r)}")
            }
            return n.toString()
        }
    }
}
