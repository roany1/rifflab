package com.roanyromano.rifflab.core

import kotlin.math.*

/** Strumenti DSP di base (equivalenti delle funzioni librosa/scipy usate dal server). */
object Dsp {

    // ------------------------------------------------------------------ ricampionamento
    /** Ricampionamento sinc con finestra di Kaiser (qualità paragonabile a soxr "hq"). */
    fun resample(x: FloatArray, inRate: Int, outRate: Int, zeroCrossings: Int = 24): FloatArray {
        if (inRate == outRate) return x.copyOf()
        val ratio = outRate.toDouble() / inRate
        val n = floor(x.size * ratio).toInt()
        val fc = min(1.0, ratio) * 0.97                    // frequenza di taglio relativa all'ingresso
        val half = ceil(zeroCrossings / fc).toInt()
        val phases = 512
        val beta = 8.6
        val i0b = besselI0(beta)
        // tabella del kernel: kernel(d) per d in [-half, half] campionata a 1/phases
        val tableLen = half * phases + 1
        val table = DoubleArray(tableLen) { k ->
            val d = k.toDouble() / phases
            val s = if (d == 0.0) 1.0 else sin(PI * d * fc) / (PI * d * fc)
            val r = d / half
            val w = if (r >= 1.0) 0.0 else besselI0(beta * sqrt(1 - r * r)) / i0b
            s * w * fc
        }
        val out = FloatArray(n)
        for (j in 0 until n) {
            val t = j / ratio
            val center = floor(t).toInt()
            var acc = 0.0
            for (k in center - half + 1..center + half) {
                if (k < 0 || k >= x.size) continue
                val d = abs(t - k) * phases
                val i = d.toInt()
                if (i + 1 >= tableLen) continue
                val frac = d - i
                acc += x[k] * (table[i] * (1 - frac) + table[i + 1] * frac)
            }
            out[j] = acc.toFloat()
        }
        return out
    }

    private fun besselI0(x: Double): Double {
        var sum = 1.0; var term = 1.0; var k = 1
        while (term > 1e-12 * sum) { term *= (x / (2 * k)) * (x / (2 * k)); sum += term; k++ }
        return sum
    }

    // ------------------------------------------------------------------ inviluppi e spettri
    /** RMS a frame (librosa.feature.rms con center=True, padding a zero) in dB. */
    fun rmsDb(y: FloatArray, frame: Int = 1024, hop: Int = 220): FloatArray {
        val n = 1 + y.size / hop
        val out = FloatArray(n)
        val halfF = frame / 2
        for (f in 0 until n) {
            val c = f * hop
            var s = 0.0
            for (i in c - halfF until c - halfF + frame) if (i in y.indices) s += y[i].toDouble() * y[i]
            out[f] = (20 * log10(max(sqrt(s / frame), 1e-10))).toFloat()
        }
        return out
    }

    /** Modulo STFT [frame][bin] (Hann periodica, center con padding a zero, come librosa). */
    fun stftMag(y: FloatArray, nfft: Int, hop: Int, power: Boolean = false): Array<FloatArray> {
        val fft = Fft.of(nfft)
        val win = hannPeriodic(nfft)
        val nFrames = 1 + y.size / hop
        val re = DoubleArray(nfft); val im = DoubleArray(nfft)
        return Array(nFrames) { f ->
            val start = f * hop - nfft / 2
            for (i in 0 until nfft) { val k = start + i; re[i] = if (k in y.indices) y[k] * win[i] else 0.0; im[i] = 0.0 }
            fft.transform(re, im)
            FloatArray(nfft / 2 + 1) { b -> val p = re[b] * re[b] + im[b] * im[b]; (if (power) p else sqrt(p)).toFloat() }
        }
    }

    fun fftFreqs(sr: Int, nfft: Int) = DoubleArray(nfft / 2 + 1) { it.toDouble() * sr / nfft }

    // ------------------------------------------------------------------ mel e attacchi
    private fun hzToMel(f: Double): Double {
        val fSp = 200.0 / 3; val minLogHz = 1000.0; val minLogMel = minLogHz / fSp; val logstep = ln(6.4) / 27.0
        return if (f >= minLogHz) minLogMel + ln(f / minLogHz) / logstep else f / fSp
    }
    private fun melToHz(m: Double): Double {
        val fSp = 200.0 / 3; val minLogHz = 1000.0; val minLogMel = minLogHz / fSp; val logstep = ln(6.4) / 27.0
        return if (m >= minLogMel) minLogHz * exp(logstep * (m - minLogMel)) else fSp * m
    }

    /** Banco di filtri mel Slaney (come librosa.filters.mel, norm="slaney"). */
    fun melFilters(sr: Int, nfft: Int, nMels: Int = 128): Array<FloatArray> {
        val freqs = fftFreqs(sr, nfft)
        val mMin = hzToMel(0.0); val mMax = hzToMel(sr / 2.0)
        val melF = DoubleArray(nMels + 2) { melToHz(mMin + (mMax - mMin) * it / (nMels + 1)) }
        return Array(nMels) { m ->
            val lo = melF[m]; val c = melF[m + 1]; val hi = melF[m + 2]
            val enorm = 2.0 / (hi - lo)
            FloatArray(freqs.size) { b ->
                val f = freqs[b]
                (max(0.0, min((f - lo) / (c - lo), (hi - f) / (hi - c))) * enorm).toFloat()
            }
        }
    }

    /** Forza degli attacchi (librosa.onset.onset_strength: flusso spettrale sul mel in dB). */
    fun onsetStrength(y: FloatArray, sr: Int, hop: Int = 512, nfft: Int = 2048): FloatArray {
        val S = stftMag(y, nfft, hop, power = true)
        val mel = melFilters(sr, nfft)
        val db = Array(S.size) { f ->
            FloatArray(mel.size) { m ->
                var s = 0.0; val w = mel[m]; val row = S[f]
                for (b in row.indices) if (w[b] != 0f) s += w[b] * row[b]
                (10 * log10(max(s, 1e-10))).toFloat()
            }
        }
        var top = Float.NEGATIVE_INFINITY
        for (r in db) for (v in r) top = max(top, v)
        for (r in db) for (i in r.indices) r[i] = max(r[i], top - 80f)   // top_db = 80
        val env = FloatArray(S.size)
        for (f in 1 until S.size) {
            var s = 0.0
            for (m in mel.indices) s += max(0f, db[f][m] - db[f - 1][m])
            env[f] = (s / mel.size).toFloat()
        }
        // librosa sposta di lag + nfft/(2*hop) frame (center=True): l'allineamento resta in frame
        val shift = 1 + nfft / (2 * hop) - 1
        val out = FloatArray(env.size)
        for (i in env.indices) out[i] = if (i - shift >= 0) env[i - shift] else 0f
        return out
    }

    /** librosa.util.peak_pick + onset_detect (valori di default): ritorna gli indici di frame. */
    fun onsetDetect(y: FloatArray, sr: Int, hop: Int = 512, delta: Float = 0.07f): IntArray {
        val env = onsetStrength(y, sr, hop)
        if (env.isEmpty()) return IntArray(0)
        val mn = env.min(); val mx = env.max()
        val e = FloatArray(env.size) { if (mx > mn) (env[it] - mn) / (mx - mn) else 0f }
        val preMax = (0.03 * sr / hop).toInt().coerceAtLeast(1)
        val postMax = 1
        val preAvg = (0.10 * sr / hop).toInt()
        val postAvg = (0.10 * sr / hop).toInt() + 1
        val wait = (0.03 * sr / hop).toInt()
        val peaks = ArrayList<Int>()
        var last = -wait - 1
        for (i in e.indices) {
            var isMax = true
            for (k in max(0, i - preMax) until min(e.size, i + postMax)) if (e[k] > e[i]) { isMax = false; break }
            if (!isMax) continue
            var s = 0.0; var c = 0
            for (k in max(0, i - preAvg) until min(e.size, i + postAvg)) { s += e[k]; c++ }
            if (e[i] >= s / c + delta && i > last + wait) { peaks.add(i); last = i }
        }
        return peaks.toIntArray()
    }

    // ------------------------------------------------------------------ tempo e beat
    data class Beats(val tempo: Double, val times: DoubleArray)

    /** Tempo (autocorrelazione con prior log-normale a 120 BPM) + beat con DP di Ellis (librosa.beat). */
    fun beatTrack(y: FloatArray, sr: Int, hop: Int = 512): Beats {
        val env = onsetStrength(y, sr, hop)
        val fps = sr.toDouble() / hop
        if (env.size < 16) return Beats(120.0, DoubleArray(0))
        // --- tempo come librosa.feature.tempo: tempogramma (autocorrelazione su finestre di 8 s con
        //     Hann, normalizzata), media nel tempo, poi argmax di log1p(1e6*tg) + prior log-normale
        val win = (8.0 * fps).roundToInt()
        val hannW = hannSymmetric(win)
        val nfftT = Fft.nextPow2(2 * win)
        val fftT = Fft.of(nfftT)
        val tg = DoubleArray(win)
        val pad = win / 2
        var count = 0
        val re = DoubleArray(nfftT); val im = DoubleArray(nfftT)
        var c = 0
        while (c < env.size) {
            java.util.Arrays.fill(re, 0.0); java.util.Arrays.fill(im, 0.0)
            for (i in 0 until win) { val k = c - pad + i; re[i] = (if (k in env.indices) env[k].toDouble() else 0.0) * hannW[i] }
            fftT.transform(re, im)
            for (i in 0 until nfftT) { re[i] = re[i] * re[i] + im[i] * im[i]; im[i] = 0.0 }
            fftT.transform(re, im, inverse = true)
            val z = re[0]
            if (z > 1e-12) { for (l in 0 until win) tg[l] += re[l] / z; count++ }
            c += 1
        }
        var bestLag = (fps * 0.5).roundToInt(); var best = Double.NEGATIVE_INFINITY
        for (lag in 1 until win) {
            val bpm = 60.0 * fps / lag
            if (bpm > 320) continue
            val v = tg[lag] / max(count, 1)
            val score = ln(1 + 1e6 * max(v, 0.0)) - 0.5 * ((log2(bpm) - log2(120.0)) / 1.0).pow(2)
            if (score > best) { best = score; bestLag = lag }
        }
        val mean = env.average()
        val tempo = 60.0 * fps / bestLag
        // --- programmazione dinamica
        val period = fps * 60.0 / tempo
        val sd = sqrt(env.map { (it - mean) * (it - mean) }.sum() / (env.size - 1)).takeIf { it > 0 } ?: 1.0
        val onset = DoubleArray(env.size) { env[it] / sd }
        val w = (-period.roundToInt()..period.roundToInt()).map { exp(-0.5 * (it * 32.0 / period).pow(2)) }
        val half = w.size / 2
        val local = DoubleArray(onset.size) { i ->
            var s = 0.0
            for (k in w.indices) { val j = i + k - half; if (j in onset.indices) s += onset[j] * w[k] }
            s
        }
        val cum = DoubleArray(local.size); val back = IntArray(local.size) { -1 }
        val wMin = (period / 2).roundToInt(); val wMax = (2 * period).roundToInt()
        val tight = 100.0
        val thresh = 0.01 * local.max()
        var first = true
        for (i in local.indices) {
            var bestScore = Double.NEGATIVE_INFINITY; var arg = -1
            for (lag in wMin..wMax) {
                val j = i - lag
                if (j < 0) break
                val score = cum[j] - tight * ln(lag / period).pow(2)
                if (score > bestScore) { bestScore = score; arg = j }
            }
            cum[i] = local[i] + if (arg >= 0) bestScore else 0.0
            if (first && local[i] < thresh) back[i] = -1 else { back[i] = arg; first = false }
        }
        // ultimo beat: massimo locale di cum sopra metà della mediana dei massimi
        val maxima = (1 until cum.size - 1).filter { cum[it] > cum[it - 1] && cum[it] >= cum[it + 1] }
        if (maxima.isEmpty()) return Beats(tempo, DoubleArray(0))
        val med = maxima.map { cum[it] }.sorted()[maxima.size / 2]
        var tail = maxima.last { cum[it] >= 0.5 * med }
        val beats = ArrayList<Int>()
        while (tail >= 0) { beats.add(tail); tail = back[tail] }
        beats.reverse()
        // taglia i beat deboli alle estremità
        val rms = sqrt(beats.map { local[it] * local[it] }.average())
        val keep = beats.filter { local[it] >= 0.5 * rms }
        val trimmed = if (keep.isEmpty()) beats else beats.filter { it >= keep.first() && it <= keep.last() }
        return Beats(tempo, DoubleArray(trimmed.size) { trimmed[it] / fps })
    }

    // ------------------------------------------------------------------ tonalità e accordatura
    private val KS_MAJ = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val KS_MIN = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)
    val NOTE_NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

    fun detectKey(y: FloatArray, sr: Int): String {
        val nfft = 8192
        val S = stftMag(y, nfft, 4096)
        val freqs = fftFreqs(sr, nfft)
        val chroma = DoubleArray(12)
        for (frame in S) for (b in frame.indices) {
            val f = freqs[b]
            if (f < 55 || f > 2000) continue
            val pc = ((12 * log2(f / 440.0) + 69).roundToInt() % 12 + 12) % 12
            chroma[pc] += frame[b].toDouble()
        }
        var best = -2.0; var name = "C"
        for (i in 0 until 12) for ((prof, mode) in listOf(KS_MAJ to "", KS_MIN to "m")) {
            val rolled = DoubleArray(12) { prof[((it - i) % 12 + 12) % 12] }
            val r = corr(rolled, chroma)
            if (r > best) { best = r; name = NOTE_NAMES[i] + mode }
        }
        return name
    }

    /** Scostamento d'accordatura in cent (come librosa.estimate_tuning, risoluzione 1 cent). */
    fun tuningCents(y: FloatArray, sr: Int): Double {
        val nfft = 4096
        val S = stftMag(y, nfft, 1024)
        val hist = IntArray(100)
        for (frame in S) {
            val thr = frame.sorted()[frame.size / 2] * 4
            for (b in 2 until frame.size - 1) {
                val f0 = b.toDouble() * sr / nfft
                if (f0 < 150 || f0 > 4000) continue
                val a = frame[b - 1]; val c = frame[b]; val d = frame[b + 1]
                if (c <= a || c < d || c < thr) continue
                val p = 0.5 * (a - d) / (a - 2 * c + d)              // interpolazione parabolica
                val f = (b + p) * sr / nfft
                val dev = 12 * log2(f / 440.0)
                val cents = ((dev - floor(dev + 0.5)) * 100).roundToInt()
                hist[((cents + 50) % 100 + 100) % 100]++
            }
        }
        val i = hist.indices.maxByOrNull { hist[it] } ?: 50
        return (i - 50).toDouble()
    }

    // ------------------------------------------------------------------ pitch (YIN)
    /**
     * f0 con YIN (de Cheveigné & Kawahara) via FFT. Ritorna f0 per frame (NaN se non intonato).
     * Usato al posto del pYIN di librosa per stimare chorus/vibrato.
     */
    fun yin(y: FloatArray, sr: Int, fmin: Double = 70.0, fmax: Double = 1200.0,
            frame: Int = 2048, hop: Int = 256, threshold: Double = 0.15): DoubleArray {
        val tauMin = (sr / fmax).toInt().coerceAtLeast(2)
        val tauMax = min((sr / fmin).toInt(), frame / 2)
        val n = if (y.size < frame) 0 else 1 + (y.size - frame) / hop
        val nfft = Fft.nextPow2(frame * 2)
        val fft = Fft.of(nfft)
        val re = DoubleArray(nfft); val im = DoubleArray(nfft)
        val w = frame - tauMax
        val out = DoubleArray(n) { Double.NaN }
        val d = DoubleArray(tauMax + 1); val cmnd = DoubleArray(tauMax + 1)
        val sq = DoubleArray(frame + 1)
        for (f in 0 until n) {
            val off = f * hop
            for (i in 0 until nfft) { re[i] = if (i < frame) y[off + i].toDouble() else 0.0; im[i] = 0.0 }
            // autocorrelazione r(tau) = sum_{j<w} x[j] x[j+tau]: con x0 = x[0:w] e x intero
            val xr = DoubleArray(nfft); val xi = DoubleArray(nfft)
            for (i in 0 until w) xr[i] = y[off + i].toDouble()
            fft.transform(re, im); fft.transform(xr, xi)
            for (i in 0 until nfft) {      // X * conj(X0)
                val a = re[i] * xr[i] + im[i] * xi[i]; val b = im[i] * xr[i] - re[i] * xi[i]
                re[i] = a; im[i] = b
            }
            fft.transform(re, im, inverse = true)
            sq[0] = 0.0
            for (i in 0 until frame) sq[i + 1] = sq[i] + y[off + i].toDouble() * y[off + i]
            val e0 = sq[w]
            for (tau in 0..tauMax) {
                val r = re[tau] / nfft
                val et = sq[tau + w] - sq[tau]
                d[tau] = e0 + et - 2 * r
            }
            cmnd[0] = 1.0
            var run = 0.0
            for (tau in 1..tauMax) { run += d[tau]; cmnd[tau] = if (run > 0) d[tau] * tau / run else 1.0 }
            var tau = tauMin
            var found = -1
            while (tau < tauMax) {
                if (cmnd[tau] < threshold) {
                    while (tau + 1 < tauMax && cmnd[tau + 1] < cmnd[tau]) tau++
                    found = tau; break
                }
                tau++
            }
            if (found > 0 && found < tauMax) {
                val a = cmnd[found - 1]; val b = cmnd[found]; val c = cmnd[found + 1]
                val den = a - 2 * b + c
                val shift = if (abs(den) > 1e-12) 0.5 * (a - c) / den else 0.0
                out[f] = sr / (found + shift)
            }
        }
        return out
    }

    // ------------------------------------------------------------------ statistica
    /** Periodogramma di Lomb-Scargle (come scipy.signal.lombscargle, non normalizzato). */
    fun lombScargle(t: DoubleArray, v: DoubleArray, freqsHz: DoubleArray): DoubleArray =
        DoubleArray(freqsHz.size) { k ->
            val w = 2 * PI * freqsHz[k]
            var s2 = 0.0; var c2 = 0.0
            for (i in t.indices) { s2 += sin(2 * w * t[i]); c2 += cos(2 * w * t[i]) }
            val tau = atan2(s2, c2) / (2 * w)
            var yc = 0.0; var ys = 0.0; var cc = 0.0; var ss = 0.0
            for (i in t.indices) {
                val a = w * (t[i] - tau)
                val c = cos(a); val s = sin(a)
                yc += v[i] * c; ys += v[i] * s; cc += c * c; ss += s * s
            }
            0.5 * (yc * yc / max(cc, 1e-12) + ys * ys / max(ss, 1e-12))
        }

    fun corr(a: DoubleArray, b: DoubleArray): Double {
        val ma = a.average(); val mb = b.average()
        var sab = 0.0; var saa = 0.0; var sbb = 0.0
        for (i in a.indices) { sab += (a[i] - ma) * (b[i] - mb); saa += (a[i] - ma).pow(2); sbb += (b[i] - mb).pow(2) }
        return if (saa > 0 && sbb > 0) sab / sqrt(saa * sbb) else 0.0
    }

    fun percentile(x: FloatArray, p: Double): Double = percentile(DoubleArray(x.size) { x[it].toDouble() }, p)

    /** Percentile con interpolazione lineare (come numpy). */
    fun percentile(x: DoubleArray, p: Double): Double {
        if (x.isEmpty()) return 0.0
        val s = x.sorted()
        val pos = p / 100 * (s.size - 1)
        val i = floor(pos).toInt(); val f = pos - i
        return if (i + 1 < s.size) s[i] * (1 - f) + s[i + 1] * f else s[i]
    }

    fun polyfitResidual(y: DoubleArray, deg: Int): DoubleArray {
        // minimi quadrati su base polinomiale (deg <= 2), x normalizzato per stabilità
        val n = y.size
        if (n <= deg) return DoubleArray(n)
        val x = DoubleArray(n) { if (n > 1) 2.0 * it / (n - 1) - 1 else 0.0 }
        val m = deg + 1
        val ata = Array(m) { DoubleArray(m) }; val aty = DoubleArray(m)
        for (i in 0 until n) {
            val p = DoubleArray(m) { k -> x[i].pow(k) }
            for (r in 0 until m) { aty[r] += p[r] * y[i]; for (c in 0 until m) ata[r][c] += p[r] * p[c] }
        }
        val coef = solve(ata, aty)
        return DoubleArray(n) { i -> y[i] - (0 until m).sumOf { k -> coef[k] * x[i].pow(k) } }
    }

    fun linearSlope(t: DoubleArray, y: DoubleArray): Double {
        val mt = t.average(); val my = y.average()
        var num = 0.0; var den = 0.0
        for (i in t.indices) { num += (t[i] - mt) * (y[i] - my); den += (t[i] - mt).pow(2) }
        return if (den > 0) num / den else 0.0
    }

    private fun solve(a: Array<DoubleArray>, b: DoubleArray): DoubleArray {
        val n = b.size
        val m = Array(n) { r -> a[r].copyOf() + b[r] }
        for (c in 0 until n) {
            val p = (c until n).maxByOrNull { abs(m[it][c]) }!!
            val t = m[c]; m[c] = m[p]; m[p] = t
            if (abs(m[c][c]) < 1e-15) continue
            for (r in 0 until n) if (r != c) {
                val f = m[r][c] / m[c][c]
                for (k in c..n) m[r][k] -= f * m[c][k]
            }
        }
        return DoubleArray(n) { if (abs(m[it][it]) < 1e-15) 0.0 else m[it][n] / m[it][it] }
    }
}
