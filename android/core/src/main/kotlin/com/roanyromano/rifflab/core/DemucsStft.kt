package com.roanyromano.rifflab.core

import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * STFT / iSTFT con le stesse identiche convenzioni di HTDemucs (_spec/_ispec in demucs/htdemucs.py
 * e spectro/ispectro in demucs/spec.py): nfft 4096, hop 1024, Hann periodica, normalized=True,
 * center=True con padding reflect, ripadding di 3/2 hop e taglio dei 2 frame ai bordi.
 * Verificata contro i valori prodotti dal vero demucs (vedi test).
 */
class DemucsStft(val nfft: Int = 4096, val hop: Int = 1024) {
    val bins = nfft / 2            // demucs scarta l'ultimo bin (Nyquist)
    private val win = hannPeriodic(nfft)
    private val norm = 1.0 / sqrt(nfft.toDouble())
    private val fft = Fft.of(nfft)

    fun frames(length: Int) = ceil(length.toDouble() / hop).toInt()

    /**
     * Spettro di un canale. Ritorna re/im come [bin][frame] appiattiti: idx = bin * frames + frame.
     */
    fun spec(x: FloatArray, length: Int = x.size): Pair<FloatArray, FloatArray> {
        val le = frames(length)
        val pad = hop / 2 * 3
        // 1) pad1d reflect di demucs: (pad, pad + le*hop - length)
        val padded = reflectPad(x, length, pad, pad + le * hop - length)
        // 2) torch.stft center=True: altro reflect di nfft/2
        val c = reflectPad(padded, padded.size, nfft / 2, nfft / 2)
        val totalFrames = 1 + (c.size - nfft) / hop           // = le + 4
        val re = FloatArray(bins * le); val im = FloatArray(bins * le)
        val br = DoubleArray(nfft); val bi = DoubleArray(nfft)
        for (f in 0 until le) {
            val t = f + 2                                     // z[..., 2:2+le]
            val off = t * hop
            for (i in 0 until nfft) { br[i] = c[off + i] * win[i]; bi[i] = 0.0 }
            fft.transform(br, bi)
            for (b in 0 until bins) {
                re[b * le + f] = (br[b] * norm).toFloat()
                im[b * le + f] = (bi[b] * norm).toFloat()
            }
        }
        check(totalFrames == le + 4)
        return re to im
    }

    /** Inversa di [spec]: re/im [bin][frame] con `frames` frame, uscita di `length` campioni. */
    fun ispec(re: FloatArray, im: FloatArray, frames: Int, length: Int): FloatArray {
        val pad = hop / 2 * 3
        val le = hop * ceil(length.toDouble() / hop).toInt() + 2 * pad
        val nFr = frames + 4                                  // F.pad(z, (2, 2))
        // torch.istft center=True, length=le
        val outLen = nfft + hop * (nFr - 1)
        val acc = DoubleArray(outLen); val wsum = DoubleArray(outLen)
        val br = DoubleArray(nfft); val bi = DoubleArray(nfft)
        val scale = sqrt(nfft.toDouble()) / nfft              // normalized=True + 1/N dell'IFFT
        for (t in 0 until nFr) {
            val f = t - 2
            java.util.Arrays.fill(br, 0.0); java.util.Arrays.fill(bi, 0.0)
            if (f in 0 until frames) {
                for (b in 0 until bins) {                     // bin di Nyquist = 0 (F.pad)
                    br[b] = re[b * frames + f].toDouble(); bi[b] = im[b * frames + f].toDouble()
                }
                for (b in 1 until bins) { br[nfft - b] = br[b]; bi[nfft - b] = -bi[b] }   // simmetria hermitiana
                bi[0] = 0.0
            }
            fft.transform(br, bi, inverse = true)
            val off = t * hop
            for (i in 0 until nfft) {
                acc[off + i] += br[i] * scale * win[i]
                wsum[off + i] += win[i] * win[i]
            }
        }
        // togli center (nfft/2), prendi le campioni, poi [pad : pad+length]
        val out = FloatArray(length)
        for (i in 0 until length) {
            val k = nfft / 2 + pad + i
            if (k < outLen && k - nfft / 2 < le) out[i] = if (wsum[k] > 1e-11) (acc[k] / wsum[k]).toFloat() else 0f
        }
        return out
    }

    companion object {
        /** Padding "reflect" come torch/numpy (bordo escluso); gestisce pad > lunghezza come torch non fa. */
        fun reflectPad(x: FloatArray, length: Int, left: Int, right: Int): FloatArray {
            val out = FloatArray(left + length + right)
            for (i in out.indices) {
                var j = i - left
                if (length == 1) { out[i] = x[0]; continue }
                val period = 2 * (length - 1)
                j = ((j % period) + period) % period
                if (j >= length) j = period - j
                out[i] = x[j]
            }
            return out
        }
    }
}
