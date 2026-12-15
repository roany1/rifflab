package com.roanyromano.rifflab.core

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Divide lo stem chitarra in centro / sinistra / destra (porting di backend/app/guitar_split.py).
 * Centro = parte COERENTE tra i canali (coerenza mediata su 16 frame, metodo Avendano-Jot);
 * le due take doppiate aperte L/R hanno fasi indipendenti e restano nei canali laterali.
 * L'uscita ricostruisce lo stem: centro + sinistra + destra = originale.
 * Lavora in streaming (frame per frame), quindi la memoria non dipende dalla durata.
 */
object GuitarSplit {
    private const val N = 4096
    private const val HOP = 1024
    private const val SMOOTH = 16

    fun stereoWidth(l: FloatArray, r: FloatArray): Double {
        var em = 0.0; var es = 0.0
        for (i in l.indices) { val m = 0.5 * (l[i] + r[i]); val s = 0.5 * (l[i] - r[i]); em += m * m; es += s * s }
        return es / (em + 1e-12)
    }

    /** Ritorna (centroL, centroR); sinistra = L - centroL (solo canale L), destra = R - centroR. */
    fun center(l: FloatArray, r: FloatArray): Pair<FloatArray, FloatArray> {
        val n = l.size
        val win = hannPeriodic(N)
        val fft = Fft.of(N)
        val bins = N / 2 + 1
        // scipy.signal.stft: padding a zero di N/2 ai bordi, scala 1/sum(win); istft inverte con OLA
        val nFrames = (n + N) / HOP + 1
        // spettri di tutti i frame servirebbero troppa memoria: buffer circolare di SMOOTH+1 frame
        val ringL = Array(SMOOTH + 1) { DoubleArray(2 * bins) }
        val ringR = Array(SMOOTH + 1) { DoubleArray(2 * bins) }
        val outL = DoubleArray(n + 2 * N); val outR = DoubleArray(n + 2 * N); val wsum = DoubleArray(n + 2 * N)
        val re = DoubleArray(N); val im = DoubleArray(N)
        // somme mobili di L·R*, |L|², |R|² su finestra centrata di SMOOTH frame (uniform_filter1d, mode nearest)
        val half = SMOOTH / 2

        fun spectrum(x: FloatArray, f: Int, dst: DoubleArray) {
            val start = f * HOP - N / 2
            for (i in 0 until N) { val k = start + i; re[i] = if (k in 0 until n) x[k] * win[i] else 0.0; im[i] = 0.0 }
            fft.transform(re, im)
            for (b in 0 until bins) { dst[2 * b] = re[b]; dst[2 * b + 1] = im[b] }
        }
        val cache = HashMap<Int, Pair<DoubleArray, DoubleArray>>()
        fun frame(f: Int): Pair<DoubleArray, DoubleArray> {
            val ff = f.coerceIn(0, nFrames - 1)
            return cache.getOrPut(ff) {
                val slot = ff % (SMOOTH + 1)
                spectrum(l, ff, ringL[slot]); spectrum(r, ff, ringR[slot])
                ringL[slot] to ringR[slot]
            }
        }
        val cr = DoubleArray(bins); val ci = DoubleArray(bins); val pl = DoubleArray(bins); val pr = DoubleArray(bins)
        for (t in 0 until nFrames) {
            // finestra centrata [t - half, t + half - 1] (come scipy uniform_filter1d con size pari)
            java.util.Arrays.fill(cr, 0.0); java.util.Arrays.fill(ci, 0.0); java.util.Arrays.fill(pl, 0.0); java.util.Arrays.fill(pr, 0.0)
            cache.keys.removeIf { it < t - half - 1 }
            for (k in t - half until t - half + SMOOTH) {
                val (a, b) = frame(k)
                for (bin in 0 until bins) {
                    val ar = a[2 * bin]; val ai = a[2 * bin + 1]; val br = b[2 * bin]; val bi = b[2 * bin + 1]
                    cr[bin] += ar * br + ai * bi; ci[bin] += ai * br - ar * bi
                    pl[bin] += ar * ar + ai * ai; pr[bin] += br * br + bi * bi
                }
            }
            val (a, b) = frame(t)
            val cL = DoubleArray(N); val cLi = DoubleArray(N); val cR = DoubleArray(N); val cRi = DoubleArray(N)
            for (bin in 0 until bins) {
                val coh = sqrt(cr[bin] * cr[bin] + ci[bin] * ci[bin]) / sqrt(pl[bin] * pr[bin] + 1e-24)
                val sl = sqrt(pl[bin]); val sr = sqrt(pr[bin])
                val pan = (sr - sl) / (sl + sr + 1e-18)
                val centered = 1.0 - ((abs(pan) - 0.2) / 0.4).coerceIn(0.0, 1.0)
                val c = ((coh - 0.7) / 0.25).coerceIn(0.0, 1.0)
                val w = c * c * centered
                cL[bin] = a[2 * bin] * w; cLi[bin] = a[2 * bin + 1] * w
                cR[bin] = b[2 * bin] * w; cRi[bin] = b[2 * bin + 1] * w
            }
            for (bin in 1 until N / 2) { cL[N - bin] = cL[bin]; cLi[N - bin] = -cLi[bin]; cR[N - bin] = cR[bin]; cRi[N - bin] = -cRi[bin] }
            cLi[0] = 0.0; cRi[0] = 0.0; cLi[N / 2] = 0.0; cRi[N / 2] = 0.0
            fft.transform(cL, cLi, inverse = true); fft.transform(cR, cRi, inverse = true)
            val off = t * HOP   // posizione nel buffer con offset N/2
            for (i in 0 until N) {
                val p = off + i
                if (p >= outL.size) break
                outL[p] += cL[i] / N * win[i]; outR[p] += cR[i] / N * win[i]; wsum[p] += win[i] * win[i]
            }
        }
        val resL = FloatArray(n); val resR = FloatArray(n)
        for (i in 0 until n) {
            val p = i + N / 2
            if (wsum[p] > 1e-9) { resL[i] = (outL[p] / wsum[p]).toFloat(); resR[i] = (outR[p] / wsum[p]).toFloat() }
        }
        return resL to resR
    }
}
