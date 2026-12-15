package com.roanyromano.rifflab.core

import java.io.File
import kotlin.math.sqrt

/** Esegue la parte neurale di HTDemucs su un segmento (implementato con ONNX Runtime nell'app). */
interface SegmentModel {
    val sources: List<String>
    val segment: Int                       // campioni per segmento (343980 = 7.8 s a 44.1 kHz)
    /**
     * mix: [2][segment] appiattito; mag: [4][bins][frames] (re/im per canale).
     * Ritorna spec [S][4][bins][frames] e wave [S][2][segment], appiattiti.
     */
    fun run(mix: FloatArray, mag: FloatArray): Pair<FloatArray, FloatArray>
}

/**
 * Replica di demucs.apply.apply_model(split=True, overlap=0.25, shifts=0) + la normalizzazione
 * di demucs.separate, con ricomposizione in streaming verso un file WAV per sorgente.
 */
class DemucsSeparator(private val model: SegmentModel, private val stft: DemucsStft = DemucsStft()) {

    fun separate(
        input: WavReader,
        outDir: File,
        progress: (Float) -> Unit = {},
        cancelled: () -> Boolean = { false },
    ): Map<String, File> {
        require(input.sampleRate == 44100) { "Demucs richiede 44.1 kHz" }
        val length = input.frames.toInt()
        val L = model.segment
        val S = model.sources.size
        val frames = stft.frames(L)
        val bins = stft.bins

        // --- normalizzazione come demucs.separate: ref = media dei canali, (x - mean) / std
        val block = 1 shl 16
        val tmp = FloatArray(maxOf(block, L) * 2)
        var sum = 0.0; var sum2 = 0.0
        var pos = 0L
        while (pos < length) {
            val got = input.readStereo(pos, block, tmp)
            for (i in 0 until got) { val m = 0.5 * (tmp[2 * i] + tmp[2 * i + 1]); sum += m; sum2 += m * m }
            pos += got
        }
        val mean = sum / length
        val std = sqrt(((sum2 - length * mean * mean) / (length - 1).coerceAtLeast(1)).coerceAtLeast(1e-12))

        // --- pesi triangolari (transition_power = 1)
        val half = L / 2
        val weight = FloatArray(L) { i -> if (i < half) (i + 1).toFloat() else (L - i).toFloat() }
        val wmax = weight.max()
        for (i in weight.indices) weight[i] /= wmax
        val stride = (0.75 * L).toInt()

        // --- buffer di ricomposizione: copre [base, base + 2L)
        val bufLen = 2 * L
        val acc = Array(S) { Array(2) { FloatArray(bufLen) } }
        val wsum = FloatArray(bufLen)
        var base = 0
        val files = model.sources.associateWith { File(outDir, "$it.wav") }
        val writers = model.sources.map { WavWriter(files.getValue(it), 44100, 2) }

        val mix = FloatArray(2 * L)
        val mag = FloatArray(4 * bins * frames)
        val chan = FloatArray(L)
        val offsets = (0 until length step stride).toList()
        try {
            offsets.forEachIndexed { idx, offset ->
                if (cancelled()) throw InterruptedException("Annullato")
                val chunkLen = minOf(L, length - offset)
                // come TensorChunk.padded: un segmento corto viene centrato con audio reale prima
                val delta = L - chunkLen
                val start = offset - delta / 2
                java.util.Arrays.fill(mix, 0f)
                val readFrom = maxOf(start, 0)
                val skip = readFrom - start
                val got = input.readStereo(readFrom.toLong(), L - skip, tmp)
                for (i in 0 until got) {
                    mix[skip + i] = ((tmp[2 * i] - mean) / std).toFloat()
                    mix[L + skip + i] = ((tmp[2 * i + 1] - mean) / std).toFloat()
                }
                for (c in 0 until 2) {
                    System.arraycopy(mix, c * L, chan, 0, L)
                    val (re, im) = stft.spec(chan, L)
                    System.arraycopy(re, 0, mag, (2 * c) * bins * frames, bins * frames)
                    System.arraycopy(im, 0, mag, (2 * c + 1) * bins * frames, bins * frames)
                }
                val (spec, wave) = model.run(mix, mag)
                val o = offset - base
                for (s in 0 until S) for (c in 0 until 2) {
                    val so = (s * 4 + 2 * c) * bins * frames
                    val re = spec.copyOfRange(so, so + bins * frames)
                    val im = spec.copyOfRange(so + bins * frames, so + 2 * bins * frames)
                    val y = stft.ispec(re, im, frames, L)
                    val wo = (s * 2 + c) * L
                    val a = acc[s][c]
                    val d2 = delta / 2
                    for (i in 0 until chunkLen) a[o + i] += weight[i] * (y[d2 + i] + wave[wo + d2 + i])
                }
                for (i in 0 until chunkLen) wsum[o + i] += weight[i]

                // tutto ciò che precede il prossimo segmento è definitivo
                val next = if (idx + 1 < offsets.size) offsets[idx + 1] else length
                val ready = next - base
                flush(acc, wsum, writers, ready, mean, std)
                shift(acc, wsum, ready)
                base = next
                progress((idx + 1).toFloat() / offsets.size)
            }
        } finally {
            writers.forEach { it.close() }
        }
        return files
    }

    private fun flush(acc: Array<Array<FloatArray>>, wsum: FloatArray, w: List<WavWriter>, n: Int, mean: Double, std: Double) {
        if (n <= 0) return
        val out = Array(2) { FloatArray(n) }
        for (s in acc.indices) {
            for (c in 0 until 2) for (i in 0 until n) {
                val ws = wsum[i]
                out[c][i] = if (ws > 0f) ((acc[s][c][i] / ws) * std + mean).toFloat() else 0f
            }
            w[s].writePlanar(out, 0, n)
        }
    }

    private fun shift(acc: Array<Array<FloatArray>>, wsum: FloatArray, n: Int) {
        if (n <= 0) return
        val len = wsum.size
        for (s in acc) for (a in s) { System.arraycopy(a, n, a, 0, len - n); java.util.Arrays.fill(a, len - n, len, 0f) }
        System.arraycopy(wsum, n, wsum, 0, len - n); java.util.Arrays.fill(wsum, len - n, len, 0f)
    }
}
