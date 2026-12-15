package com.roanyromano.rifflab.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** FFT radix-2 iterativa (n potenza di 2), in place su parte reale e immaginaria. */
class Fft(val n: Int) {
    init { require(n > 0 && n and (n - 1) == 0) { "n deve essere potenza di 2: $n" } }

    private val cosT = DoubleArray(n / 2) { cos(-2.0 * PI * it / n) }
    private val sinT = DoubleArray(n / 2) { sin(-2.0 * PI * it / n) }
    private val rev = IntArray(n).also { r ->
        val bits = Integer.numberOfTrailingZeros(n)
        for (i in 0 until n) r[i] = Integer.reverse(i) ushr (32 - bits)
        if (n == 1) r[0] = 0
    }

    /** Trasformata diretta (inverse=false) o inversa NON normalizzata (inverse=true). */
    fun transform(re: DoubleArray, im: DoubleArray, inverse: Boolean = false) {
        for (i in 0 until n) {
            val j = rev[i]
            if (j > i) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        val sign = if (inverse) -1.0 else 1.0
        var size = 2
        while (size <= n) {
            val half = size / 2
            val step = n / size
            var start = 0
            while (start < n) {
                var k = 0
                for (j in start until start + half) {
                    val wr = cosT[k]; val wi = sign * sinT[k]
                    val l = j + half
                    val tr = re[l] * wr - im[l] * wi
                    val ti = re[l] * wi + im[l] * wr
                    re[l] = re[j] - tr; im[l] = im[j] - ti
                    re[j] += tr; im[j] += ti
                    k += step
                }
                start += size
            }
            size *= 2
        }
    }

    companion object {
        private val cache = HashMap<Int, Fft>()
        @Synchronized fun of(n: Int): Fft = cache.getOrPut(n) { Fft(n) }
        fun nextPow2(x: Int): Int { var n = 1; while (n < x) n = n shl 1; return n }
    }
}

/** Finestra di Hann "periodica" (come torch.hann_window e librosa). */
fun hannPeriodic(n: Int) = DoubleArray(n) { 0.5 - 0.5 * cos(2.0 * PI * it / n) }

/** Finestra di Hann simmetrica (come numpy.hanning). */
fun hannSymmetric(n: Int) = if (n == 1) doubleArrayOf(1.0) else DoubleArray(n) { 0.5 - 0.5 * cos(2.0 * PI * it / (n - 1)) }
