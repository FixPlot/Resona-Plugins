package com.aidj.plugin.stems

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Zero-allocation Stockham mixed-radix FFT supporting any N = 2^a * 3^b * 5^c
 * (e.g., 4096, 6144 = 3*2048, 7680 = 15*512, 8192).
 */
class MixedRadixFft(val n: Int) {
    private val radices: IntArray
    private val fwdCos: Array<FloatArray>
    private val fwdSin: Array<FloatArray>
    private val invCos: Array<FloatArray>
    private val invSin: Array<FloatArray>
    private val tmpRe = FloatArray(n)
    private val tmpIm = FloatArray(n)

    init {
        val list = ArrayList<Int>()
        var rem = n
        while (rem % 5 == 0) { list.add(5); rem /= 5 }
        while (rem % 3 == 0) { list.add(3); rem /= 3 }
        while (rem % 2 == 0) { list.add(2); rem /= 2 }
        require(rem == 1) { "Unsupported FFT size $n (must factor into 2, 3, 5)" }
        radices = list.toIntArray()

        fwdCos = Array(radices.size) { FloatArray(0) }
        fwdSin = Array(radices.size) { FloatArray(0) }
        invCos = Array(radices.size) { FloatArray(0) }
        invSin = Array(radices.size) { FloatArray(0) }

        var s = 1
        for (stage in radices.indices) {
            val r = radices[stage]
            val rs = r * s
            val count = (r - 1) * s
            val fc = FloatArray(count); val fs = FloatArray(count)
            val ic = FloatArray(count); val isin = FloatArray(count)
            for (k in 0 until s) {
                for (p in 1 until r) {
                    val idx = k * (r - 1) + (p - 1)
                    val ang = 2.0 * PI * k * p / rs
                    val c = cos(ang).toFloat()
                    val sn = sin(ang).toFloat()
                    fc[idx] = c; fs[idx] = -sn
                    ic[idx] = c; isin[idx] = sn
                }
            }
            fwdCos[stage] = fc; fwdSin[stage] = fs
            invCos[stage] = ic; invSin[stage] = isin
            s = rs
        }
    }

    fun forward(re: FloatArray, im: FloatArray) = transform(re, im, inverse = false)

    fun inverse(re: FloatArray, im: FloatArray) {
        transform(re, im, inverse = true)
        val invN = 1f / n
        for (i in 0 until n) {
            re[i] *= invN
            im[i] *= invN
        }
    }

    private fun transform(re: FloatArray, im: FloatArray, inverse: Boolean) {
        var inRe = re; var inIm = im
        var outRe = tmpRe; var outIm = tmpIm
        val sign = if (inverse) 1f else -1f
        val twCosAll = if (inverse) invCos else fwdCos
        val twSinAll = if (inverse) invSin else fwdSin

        val c3 = -0.5f
        val s3 = sign * 0.8660254037844386f
        val c51 = 0.30901699437494745f
        val s51 = sign * 0.9510565162951535f
        val c52 = -0.8090169943749474f
        val s52 = sign * 0.5877852522924731f

        var s = 1
        for (stage in radices.indices) {
            val r = radices[stage]
            val rs = r * s
            val q = n / rs
            val twCos = twCosAll[stage]
            val twSin = twSinAll[stage]

            when (r) {
                2 -> {
                    for (j in 0 until q) {
                        val inBase = j * s
                        val outBase = j * rs
                        val qs = q * s
                        for (k in 0 until s) {
                            val i0 = inBase + k
                            val i1 = i0 + qs
                            val a0r = inRe[i0]; val a0i = inIm[i0]
                            val wr = twCos[k]; val wi = twSin[k]
                            val r1 = inRe[i1]; val m1 = inIm[i1]
                            val a1r = r1 * wr - m1 * wi
                            val a1i = r1 * wi + m1 * wr
                            val o0 = outBase + k
                            outRe[o0] = a0r + a1r; outIm[o0] = a0i + a1i
                            outRe[o0 + s] = a0r - a1r; outIm[o0 + s] = a0i - a1i
                        }
                    }
                }
                3 -> {
                    val qs = q * s
                    val qs2 = 2 * qs
                    for (j in 0 until q) {
                        val inBase = j * s
                        val outBase = j * rs
                        for (k in 0 until s) {
                            val i0 = inBase + k
                            val a0r = inRe[i0]; val a0i = inIm[i0]
                            val tw = k * 2
                            val w1r = twCos[tw]; val w1i = twSin[tw]
                            val w2r = twCos[tw + 1]; val w2i = twSin[tw + 1]
                            val r1 = inRe[i0 + qs]; val m1 = inIm[i0 + qs]
                            val r2 = inRe[i0 + qs2]; val m2 = inIm[i0 + qs2]
                            val a1r = r1 * w1r - m1 * w1i; val a1i = r1 * w1i + m1 * w1r
                            val a2r = r2 * w2r - m2 * w2i; val a2i = r2 * w2i + m2 * w2r
                            val t1r = a1r + a2r; val t1i = a1i + a2i
                            val t2r = a1r - a2r; val t2i = a1i - a2i
                            val mr = a0r + c3 * t1r; val mi = a0i + c3 * t1i
                            val o0 = outBase + k
                            outRe[o0] = a0r + t1r; outIm[o0] = a0i + t1i
                            outRe[o0 + s] = mr - s3 * t2i; outIm[o0 + s] = mi + s3 * t2r
                            outRe[o0 + 2 * s] = mr + s3 * t2i; outIm[o0 + 2 * s] = mi - s3 * t2r
                        }
                    }
                }
                5 -> {
                    val qs = q * s
                    for (j in 0 until q) {
                        val inBase = j * s
                        val outBase = j * rs
                        for (k in 0 until s) {
                            val i0 = inBase + k
                            val a0r = inRe[i0]; val a0i = inIm[i0]
                            val tw = k * 4
                            val r1 = inRe[i0 + qs]; val m1 = inIm[i0 + qs]
                            val r2 = inRe[i0 + 2 * qs]; val m2 = inIm[i0 + 2 * qs]
                            val r3 = inRe[i0 + 3 * qs]; val m3 = inIm[i0 + 3 * qs]
                            val r4 = inRe[i0 + 4 * qs]; val m4 = inIm[i0 + 4 * qs]
                            val a1r = r1 * twCos[tw] - m1 * twSin[tw]
                            val a1i = r1 * twSin[tw] + m1 * twCos[tw]
                            val a2r = r2 * twCos[tw + 1] - m2 * twSin[tw + 1]
                            val a2i = r2 * twSin[tw + 1] + m2 * twCos[tw + 1]
                            val a3r = r3 * twCos[tw + 2] - m3 * twSin[tw + 2]
                            val a3i = r3 * twSin[tw + 2] + m3 * twCos[tw + 2]
                            val a4r = r4 * twCos[tw + 3] - m4 * twSin[tw + 3]
                            val a4i = r4 * twSin[tw + 3] + m4 * twCos[tw + 3]
                            val t1r = a1r + a4r; val t1i = a1i + a4i
                            val t2r = a2r + a3r; val t2i = a2i + a3i
                            val t3r = a1r - a4r; val t3i = a1i - a4i
                            val t4r = a2r - a3r; val t4i = a2i - a3i
                            val m1r = a0r + c51 * t1r + c52 * t2r
                            val m1i = a0i + c51 * t1i + c52 * t2i
                            val n1r = s51 * t3r + s52 * t4r
                            val n1i = s51 * t3i + s52 * t4i
                            val m2r = a0r + c52 * t1r + c51 * t2r
                            val m2i = a0i + c52 * t1i + c51 * t2i
                            val n2r = s52 * t3r - s51 * t4r
                            val n2i = s52 * t3i - s51 * t4i
                            val o0 = outBase + k
                            outRe[o0] = a0r + t1r + t2r; outIm[o0] = a0i + t1i + t2i
                            outRe[o0 + s] = m1r - n1i; outIm[o0 + s] = m1i + n1r
                            outRe[o0 + 2 * s] = m2r - n2i; outIm[o0 + 2 * s] = m2i + n2r
                            outRe[o0 + 3 * s] = m2r + n2i; outIm[o0 + 3 * s] = m2i - n2r
                            outRe[o0 + 4 * s] = m1r + n1i; outIm[o0 + 4 * s] = m1i - n1r
                        }
                    }
                }
            }
            val sr = inRe; inRe = outRe; outRe = sr
            val si = inIm; inIm = outIm; outIm = si
            s = rs
        }
        if (inRe !== re) {
            System.arraycopy(inRe, 0, re, 0, n)
            System.arraycopy(inIm, 0, im, 0, n)
        }
    }
}
