package com.roanyromano.rifflab.core

import kotlin.math.*

/**
 * Stima degli effetti di una traccia di chitarra (porting di backend/app/effects.py).
 * Ogni effetto è stimato con una misura fisica dedicata e una confidenza; phaser/flanger/wah
 * non sono stimati perché la misura non ha passato i test.
 * Differenze dal server: f0 con YIN invece di pYIN, cepstrum su finestre di 2,97 s invece di 4 s.
 */
data class Effect(
    val effect: String,
    val detected: Boolean?,
    val label: String? = null,
    val confidence: Double = 0.0,
    val params: Map<String, Any?> = emptyMap(),
    val description: String = "",
)

data class ChainItem(val blocco: String, val impostazioni: String)

data class EffectsReport(
    val effects: List<Effect>,
    val chain: List<ChainItem>,
    val a4Hz: Double,
    val offsetCent: Double,
    val silent: Boolean = false,
)

object Effects {
    const val SR = 22050
    private const val HOP_ENV = 220

    private fun clip01(x: Double) = x.coerceIn(0.0, 1.0)
    private fun db(x: Double) = 20 * log10(max(x, 1e-10))
    private fun r1(x: Double) = (x * 10).roundToInt() / 10.0
    private fun r2(x: Double) = (x * 100).roundToInt() / 100.0

    // ---------------------------------------------------------------- segmenti tenuti
    private fun sustainedSegments(y: FloatArray, env: FloatArray, onsetsSamples: IntArray,
                                  minLen: Double, maxTotal: Double): List<IntRange> {
        val activeThr = env.max() - 35
        val bounds = onsetsSamples.toList() + y.size
        val segs = ArrayList<IntRange>()
        var total = 0.0
        for (k in 0 until bounds.size - 1) {
            val a2 = bounds[k] + (0.06 * SR).toInt(); val b = bounds[k + 1]
            if ((b - a2).toDouble() / SR < minLen) continue
            val e = env.copyOfRange(min(a2 / HOP_ENV, env.size), min(b / HOP_ENV, env.size))
            if (e.isEmpty() || Dsp.percentile(e, 50.0) < activeThr) continue
            segs.add(a2 until b)
            total += (b - a2).toDouble() / SR
            if (total >= maxTotal) break
        }
        return segs
    }

    // ---------------------------------------------------------------- distorsione
    private fun noteDecaySlope(env: FloatArray, onsets: IntArray, len: Int): Double {
        val fs = SR.toDouble() / HOP_ENV
        val top = env.max()
        val slopes = ArrayList<Double>()
        val ends = onsets.drop(1) + len
        for (k in onsets.indices) {
            val i0 = onsets[k] / HOP_ENV + 5
            val i1 = min(ends[k] / HOP_ENV - 2, i0 + 30)
            if (i1 - i0 > 10 && i1 <= env.size && env[i0] > top - 30) {
                val t = DoubleArray(i1 - i0) { it / fs }
                val v = DoubleArray(i1 - i0) { env[i0 + it].toDouble() }
                slopes.add(Dsp.linearSlope(t, v))
            }
        }
        return if (slopes.size >= 3) Dsp.percentile(slopes.toDoubleArray(), 50.0) else -10.0
    }

    private fun drive(y: FloatArray, env: FloatArray, S: Array<FloatArray>, onsets: IntArray): Effect {
        val win = (0.1 * SR).toInt()
        val n = y.size / win
        val rms = DoubleArray(n); val peak = DoubleArray(n)
        for (f in 0 until n) {
            var s = 0.0; var p = 0.0
            for (i in f * win until (f + 1) * win) { s += y[i].toDouble() * y[i]; p = max(p, abs(y[i].toDouble())) }
            rms[f] = sqrt(s / win) + 1e-12; peak[f] = p
        }
        val loudThr = Dsp.percentile(rms, 70.0)
        val crest = Dsp.percentile((0 until n).filter { rms[it] >= loudThr }.map { db(peak[it] / rms[it]) }.toDoubleArray(), 50.0)

        val freqs = Dsp.fftFreqs(SR, 2048)
        val e = DoubleArray(S.size) { f -> S[f].sumOf { it.toDouble() } }
        val eThr = Dsp.percentile(e, 70.0)
        val band = freqs.indices.filter { freqs[it] in 1000.0..6000.0 }
        val flats = ArrayList<Double>()
        for (f in S.indices) if (e[f] >= eThr) {
            var lg = 0.0; var ar = 0.0
            for (b in band) { val v = S[f][b] + 1e-10; lg += ln(v); ar += v }
            flats.add(exp(lg / band.size) / (ar / band.size))
        }
        val flat = Dsp.percentile(flats.toDoubleArray(), 50.0)
        val actEnv = env.filter { it > env.max() - 40 }.map { it.toDouble() }.toDoubleArray()
        val dr = if (actEnv.isNotEmpty()) Dsp.percentile(actEnv, 95.0) - Dsp.percentile(actEnv, 10.0) else 0.0
        val slope = noteDecaySlope(env, onsets, y.size)

        val score = 0.40 * clip01((10.0 - crest) / 4.0) + 0.50 * clip01((slope + 12.0) / 11.0) +
            0.10 * clip01((flat - 0.20) / 0.15)
        val (label, desc) = when {
            score < 0.25 -> "pulito" to "Suono clean, poca o nessuna saturazione."
            score < 0.45 -> "crunch leggero" to "Ampli al limite della saturazione (edge of breakup) o overdrive leggero."
            score < 0.68 -> "overdrive / crunch" to "Saturazione media: overdrive tipo Tube Screamer o ampli crunch."
            else -> "distorsione high-gain" to "Distorsione pesante: ampli high-gain o pedale distortion."
        }
        return Effect("distorsione", score >= 0.25, label, r2(0.5 + 0.5 * abs(score - 0.35) / 0.65),
            linkedMapOf("gain_0_10" to r1(score * 10), "crest_db" to r1(crest), "flatness_hf" to (flat * 1000).roundToInt() / 1000.0,
                "range_dinamico_db" to r1(dr), "decadimento_note_db_s" to r1(slope)), desc)
    }

    private fun dynamics(env: FloatArray, driveScore: Double, dr: Double): List<Effect> {
        val comp = dr < 9.0 && driveScore < 0.3
        val gaps = env.filter { it < env.max() - 45 }
        val gate = gaps.size > 0.05 * env.size && Dsp.percentile(gaps.toFloatArray(), 50.0) < -80
        return listOf(
            Effect("compressore", comp, null, r2(clip01(abs(dr - 9.0) / 6.0) * (if (driveScore >= 0.45) 0.4 else 0.8)),
                mapOf("range_dinamico_db" to r1(dr)),
                if (comp) "Dinamica schiacciata con suono poco saturo: probabile compressore."
                else "Dinamica naturale (o compressione dovuta al gain)."),
            Effect("noise gate", gate, null, if (gate) 0.4 else 0.3, emptyMap(),
                if (gate) "Silenzi netti tra le note: probabile noise gate (tipico nell'high-gain). Attenzione: anche la separazione può azzerare i silenzi."
                else "Nessun gate evidente."),
        )
    }

    // ---------------------------------------------------------------- riverbero
    private fun reverb(env: FloatArray, l: FloatArray, r: FloatArray): Effect {
        val fsEnv = SR.toDouble() / HOP_ENV
        val floor = Dsp.percentile(env, 5.0)
        val top = env.max()
        val rt60s = ArrayList<Double>(); val tails = ArrayList<Double>(); val corr = ArrayList<Double>()
        val k6 = (0.06 * fsEnv).toInt()
        var i = k6
        while (i < env.size - (0.3 * fsEnv).toInt()) {
            val pre = env[i - k6]
            if (pre > top - 30 && pre - env[i] > 7) {
                var seg = env.copyOfRange(i, min(env.size, i + (0.8 * fsEnv).toInt()))
                var runMin = Float.MAX_VALUE
                for (k in seg.indices) {
                    runMin = min(runMin, seg[k])
                    if (k >= 3 && seg[k] - runMin > 4) { seg = seg.copyOfRange(0, k); break }
                }
                if (seg.size >= (0.25 * fsEnv).toInt()) {
                    val tailRel = (env[min(i + 5, env.size - 1)] - pre).toDouble()
                    val idx = seg.indices.filter { seg[it] > max(floor, -100.0) + 6 }
                    if (idx.size > 10) {
                        val slope = Dsp.linearSlope(DoubleArray(idx.size) { idx[it] / fsEnv }, DoubleArray(idx.size) { seg[idx[it]].toDouble() })
                        if (slope < -1) {
                            rt60s.add(min(-60.0 / slope, 10.0)); tails.add(tailRel)
                            val a = i * HOP_ENV; val b = min(a + (0.3 * SR).toInt(), l.size)
                            if (b - a > 10) {
                                val c = Dsp.corr(DoubleArray(b - a) { l[a + it].toDouble() }, DoubleArray(b - a) { r[a + it].toDouble() })
                                if (c != 0.0) corr.add(c)
                            }
                        }
                    }
                } else { rt60s.add(0.1); tails.add(-60.0) }
                i += (0.5 * fsEnv).toInt()
            } else i++
        }
        if (rt60s.size < 3) return Effect("riverbero", null, null, 0.2, emptyMap(),
            "Non ci sono abbastanza stop netti per misurare la coda.")
        val rt60 = Dsp.percentile(rt60s.toDoubleArray(), 50.0)
        val tail = Dsp.percentile(tails.toDoubleArray(), 50.0)
        val c = if (corr.isNotEmpty()) Dsp.percentile(corr.toDoubleArray(), 50.0) else 1.0
        val detected = rt60 > 0.5 && tail > -24
        val kind = when { rt60 < 0.8 -> "room / spring corto"; rt60 < 1.8 -> "plate / hall medio"; rt60 < 3.5 -> "hall grande"; else -> "ambient / shimmer" }
        val mix = (10.0.pow(tail / 20) * 170).coerceIn(0.0, 100.0).toInt()
        return Effect("riverbero", detected, if (detected) kind else "secco",
            r2(min(0.9, 0.3 + 0.05 * rt60s.size) * (if (c < 0.9) 1.0 else 0.8)),
            linkedMapOf("rt60_s" to r2(rt60), "livello_coda_db" to r1(tail), "mix_percent_stimato" to mix,
                "correlazione_LR_coda" to r2(c), "stop_misurati" to rt60s.size),
            if (detected) "Coda di %.1f s (%s), mix circa %d%%.".format(rt60, kind, mix) else "Suono asciutto o con ambiente molto corto.")
    }

    // ---------------------------------------------------------------- delay (cepstrum)
    private val NOTE_DIVS = linkedMapOf(1.0 to "1/4", 0.75 to "1/8 puntato", 0.5 to "1/8", 2.0 / 3 to "1/4 terzina",
        1.0 / 3 to "1/8 terzina", 0.25 to "1/16", 1.5 to "1/4 puntato", 2.0 to "1/2")

    class Cepstrum(val c: DoubleArray, val med: Double, val mad: Double)

    private fun delay(y: FloatArray, onsetEnv256: FloatArray, tempo: Double?): Pair<Effect, Cepstrum?> {
        val nwin = 65536
        val hop = nwin / 2
        val qmin = (0.06 * SR).toInt(); val qmax = (1.2 * SR).toInt()
        val w = hannSymmetric(nwin)
        val fft = Fft.of(nwin)
        val sum = DoubleArray(nwin); var count = 0
        val re = DoubleArray(nwin); val im = DoubleArray(nwin)
        var a = 0
        while (a + nwin <= y.size) {
            var e = 0.0
            for (i in 0 until nwin) e += y[a + i].toDouble() * y[a + i]
            if (sqrt(e / nwin) >= 1e-3) {
                for (i in 0 until nwin) { re[i] = y[a + i] * w[i]; im[i] = 0.0 }
                fft.transform(re, im)
                for (i in 0 until nwin) { re[i] = ln(sqrt(re[i] * re[i] + im[i] * im[i]) + 1e-9); im[i] = 0.0 }
                fft.transform(re, im, inverse = true)
                for (i in 0 until nwin) sum[i] += re[i] / nwin
                count++
            }
            a += hop
        }
        if (count < 2) return Effect("delay", null, null, 0.2, emptyMap(), "Traccia troppo corta o silenziosa per cercare echi.") to null
        val c = DoubleArray(nwin) { sum[it] / count }
        val region = c.copyOfRange(qmin, qmax)
        val med = Dsp.percentile(region, 50.0)
        val mad = Dsp.percentile(DoubleArray(region.size) { abs(region[it] - med) }, 50.0) + 1e-9

        val oenv = onsetEnv256
        val om = oenv.average()
        val o = DoubleArray(oenv.size) { oenv[it] - om }
        val o0 = o.sumOf { it * it } + 1e-9
        fun oac(lag: Int): Double { var s = 0.0; for (i in 0 until o.size - lag) s += o[i] * o[i + lag]; return s / o0 }
        val fsO = SR / 256.0
        fun isolation(q: Int): Double {
            val lo = (0.002 * SR).toInt(); val hi = (0.030 * SR).toInt()
            var mx = Double.NEGATIVE_INFINITY
            for (k in max(q - hi, 0) until q - lo) mx = max(mx, c[k])
            for (k in q + lo until min(q + hi, c.size)) mx = max(mx, c[k])
            return if (mx.isFinite()) c[q] / (mx + 1e-9) else 0.0
        }
        val order = region.indices.sortedByDescending { region[it] }.take(400)
        var q = qmin; var peak = 0.0; var z = 0.0; var iso = 0.0; var onsetCorr = 0.0
        val taken = ArrayList<Int>()
        for (k in order) {
            val qq = qmin + k
            if (taken.any { abs(qq - it) < (0.005 * SR).toInt() }) continue
            taken.add(qq)
            if (taken.size > 8) break
            val isq = isolation(qq)
            val lag = (qq.toDouble() / SR * fsO).roundToInt()
            val oc = if (lag + 2 < o.size) maxOf(oac(max(lag - 1, 0)), oac(lag), oac(lag + 1)) else 0.0
            if (isq > 4.0 || (isq > 1.6 && oc > 0.12)) {
                q = qq; peak = c[qq]; iso = isq; onsetCorr = oc; z = (peak - med) / mad
                break
            }
        }
        val tau = q.toDouble() / SR
        val c2 = if (2 * q + 4 < c.size) (2 * q - 3..2 * q + 3).maxOf { c[it] } else 0.0
        val feedback = (c2 / (peak + 1e-9) + peak / 2).coerceIn(0.0, 0.95)
        val detected = z > 12 && peak > 0.01
        var sync: String? = null
        if (tempo != null && tempo > 0 && detected) {
            val ratio = tau / (60.0 / tempo)
            val best = NOTE_DIVS.keys.minByOrNull { abs(ratio / it - 1) }!!
            if (abs(ratio / best - 1) < 0.04) sync = NOTE_DIVS[best]
        }
        val kind = if (!detected) null else if (tau < 0.15) "slapback" else if (sync != null) "delay ritmico" else "delay"
        val params: Map<String, Any?> = if (detected) linkedMapOf(
            "tempo_ms" to (tau * 1000).roundToInt(), "feedback_percent" to (feedback * 100).roundToInt(),
            "mix_percent_stimato" to (peak * 200).coerceIn(5.0, 100.0).toInt(), "suddivisione" to sync,
            "z_score" to r1(z), "isolamento" to r1(iso), "conferma_attacchi" to r2(onsetCorr))
        else mapOf("z_score" to r1(z))
        val desc = if (detected) "Eco a %.0f ms".format(tau * 1000) + (sync?.let { " (in tempo: $it)" } ?: "") +
            ", feedback circa %.0f%%.".format(feedback * 100) else "Nessuna eco regolare rilevata."
        return Effect("delay", detected, kind, r2(clip01((z - 6) / 20)), params, desc) to Cepstrum(c, med, mad)
    }

    // ---------------------------------------------------------------- modulazioni
    private class Lomb(val f: Double?, val prom: Double, val amp: Double)

    private fun lomb(t: List<Double>, v: List<Double>, fminIn: Double, fmax: Double, n: Int = 600): Lomb {
        var fmin = fminIn
        if (t.size < 50) return Lomb(null, 0.0, 0.0)
        val span = t.max() - t.min()
        if (span < 2.0 / fmin) fmin = 2.0 / max(span, 1e-3)
        if (fmin >= fmax) return Lomb(null, 0.0, 0.0)
        val tt = t.toDoubleArray()
        val mean = v.average()
        val vv = DoubleArray(v.size) { v[it] - mean }
        val freqs = DoubleArray(n) { fmin + (fmax - fmin) * it / (n - 1) }
        val p = Dsp.lombScargle(tt, vv, freqs)
        val i = p.indices.maxByOrNull { p[it] }!!
        if (i == 0 || i == n - 1) return Lomb(null, 0.0, 0.0)
        val prom = p[i] / (Dsp.percentile(p, 50.0) + 1e-12)
        val w = 2 * PI * freqs[i]
        return Lomb(freqs[i], prom, sinAmp(tt, vv, w).first)
    }

    /** Ampiezza e fase della sinusoide a pulsazione w che meglio approssima v(t). */
    private fun sinAmp(t: DoubleArray, v: DoubleArray, w: Double): Pair<Double, Double> {
        var ss = 0.0; var sc = 0.0; var cc = 0.0; var vs = 0.0; var vc = 0.0
        for (i in t.indices) {
            val s = sin(w * t[i]); val c = cos(w * t[i])
            ss += s * s; sc += s * c; cc += c * c; vs += v[i] * s; vc += v[i] * c
        }
        val det = ss * cc - sc * sc
        if (abs(det) < 1e-12) return 0.0 to 0.0
        val a = (vs * cc - vc * sc) / det; val b = (vc * ss - vs * sc) / det
        return hypot(a, b) to atan2(b, a)
    }

    private fun rhythmPenalty(f: Double?, tempo: Double?): Double {
        if (tempo == null || f == null) return 1.0
        val beatHz = tempo / 60.0
        for (m in doubleArrayOf(0.25, 0.5, 1.0, 1.5, 2.0, 3.0, 4.0, 6.0, 8.0)) if (abs(f / (beatHz * m) - 1) < 0.03) return 3.0
        return 1.0
    }

    private fun modulation(y: FloatArray, env: FloatArray, onsets: IntArray, tempo: Double?): List<Effect> {
        val segs = sustainedSegments(y, env, onsets, 0.35, 40.0)
        if (segs.size < 3) return listOf(Effect("modulazione", null, null, 0.2, emptyMap(),
            "Mancano note tenute abbastanza lunghe per misurare modulazioni."))
        val out = ArrayList<Effect>()
        val hop = 256
        val pt = ArrayList<Double>(); val pv = ArrayList<Double>()
        val at = ArrayList<Double>(); val av = ArrayList<Double>()
        val ampSegs = ArrayList<Pair<DoubleArray, DoubleArray>>()
        for (s in segs) {
            val seg = y.copyOfRange(s.first, s.last + 1)
            val f0 = Dsp.yin(seg, SR, hop = hop)
            val idx = f0.indices.filter { !f0[it].isNaN() }
            if (idx.size > 10) {
                val cents = idx.map { 1200 * log2(f0[it]) }
                val med = Dsp.percentile(cents.toDoubleArray(), 50.0)
                val keep = idx.indices.filter { abs(cents[it] - med) < 80 }
                if (keep.size > 10) {
                    val kc = keep.map { cents[it] - med }
                    val med2 = Dsp.percentile(kc.toDoubleArray(), 50.0)
                    val win = hannSymmetric(keep.size + 2)
                    keep.forEachIndexed { j, k ->
                        pt.add(s.first.toDouble() / SR + idx[k] * hop.toDouble() / SR)
                        pv.add((kc[j] - med2) * win[j + 1])
                    }
                }
            }
            if ((s.last - s.first).toDouble() / SR < 0.8) continue
            val e = Dsp.rmsDb(seg, 1024, HOP_ENV)
            val m = e.size
            if (m > 15) {
                val resid = Dsp.polyfitResidual(DoubleArray(m) { e[it].toDouble() }, 2)
                val win = hannSymmetric(m + 2)
                val tl = DoubleArray(m) { it * HOP_ENV.toDouble() / SR }
                val rv = DoubleArray(m) { resid[it] * win[it + 1] }
                for (k in 0 until m) { at.add(s.first.toDouble() / SR + tl[k]); av.add(rv[k]) }
                ampSegs.add(tl to rv)
            }
        }
        // chorus / vibrato
        val lp = lomb(pt, pv, 0.2, 9.0)
        if (lp.f != null && lp.prom > 25 * rhythmPenalty(lp.f, tempo) && lp.amp > 2.0) {
            val conf = r2(clip01(0.3 + lp.prom / 150))
            out.add(if (lp.f < 3.5) Effect("chorus", true, "chorus", conf,
                linkedMapOf("rate_hz" to r2(lp.f), "depth_cent" to r1(lp.amp)),
                "Intonazione che ondeggia in modo regolare a %.1f Hz su tutte le note: chorus.".format(lp.f))
            else Effect("vibrato", true, "vibrato (pedale)", conf,
                linkedMapOf("rate_hz" to r2(lp.f), "depth_cent" to r1(lp.amp)),
                "Vibrato regolare a %.1f Hz, costante su tutto il brano: pedale vibrato/Uni-Vibe.".format(lp.f)))
        } else out.add(Effect("chorus", false, null, 0.5, mapOf("prominenza" to r1(lp.prom)), "Nessuna modulazione di intonazione regolare."))
        // tremolo
        val la = lomb(at, av, 2.5, 15.0)
        fun notAnLfo(freq: Double, globalAmp: Double): Boolean {
            if (ampSegs.size < 4) return true
            val w = 2 * PI * freq
            val fits = ampSegs.map { (tl, v) -> sinAmp(tl, v, w) }
            var cr = 0.0; var ci = 0.0
            for ((_, ph) in fits) { cr += cos(ph); ci += sin(ph) }
            val locked = hypot(cr, ci) / fits.size > 0.75
            val spread = fits.count { it.first > 0.5 * globalAmp }.toDouble() / fits.size < 0.6
            return locked || spread
        }
        if (ampSegs.size >= 4 && la.f != null && la.prom > 60 * rhythmPenalty(la.f, tempo) && la.amp > 1.0 && !notAnLfo(la.f, la.amp))
            out.add(Effect("tremolo", true, "tremolo", r2(clip01(0.3 + la.prom / 150)),
                linkedMapOf("rate_hz" to r2(la.f), "profondita_db" to r1(2 * la.amp)),
                "Volume che pulsa a %.1f Hz sulle note tenute: tremolo.".format(la.f)))
        out.add(Effect("phaser/flanger/wah", null, null, 0.0, emptyMap(), "Non stimati in questa versione (misura non affidabile)."))
        return out
    }

    // ---------------------------------------------------------------- stereo e timbro
    private fun stereo(l: FloatArray, r: FloatArray): Effect {
        var sm = 0.0; var ss = 0.0; var el = 0.0; var er = 0.0
        for (i in l.indices) {
            val m = 0.5 * (l[i] + r[i]); val s = 0.5 * (l[i] - r[i])
            sm += m * m; ss += s * s; el += l[i].toDouble() * l[i]; er += r[i].toDouble() * r[i]
        }
        val width = ss / (sm + 1e-12)
        val corr = Dsp.corr(DoubleArray(l.size) { l[it].toDouble() }, DoubleArray(r.size) { r[it].toDouble() })
        val sl = meanSpectrumDb(l); val sr = meanSpectrumDb(r)
        val specCorr = Dsp.corr(sl, sr)
        val bal = 10 * log10((er + 1e-12) / (el + 1e-12))
        val double = corr < 0.4 && specCorr > 0.9 && abs(bal) < 4
        val img = when {
            width < 0.02 -> "mono / centrata"
            double -> "doppia ripresa aperta L/R (double tracking)"
            abs(bal) > 6 -> "spostata a " + if (bal > 0) "destra" else "sinistra"
            else -> "stereo (effetti stereo o microfoni multipli)"
        }
        return Effect("immagine stereo", true, img, 0.7,
            linkedMapOf("larghezza" to (width * 1000).roundToInt() / 1000.0, "correlazione_LR" to r2(corr), "bilanciamento_db" to r1(bal)),
            if (double) "Due take diverse panpottate: per suonarci sopra togli una delle due (split chitarre SX/DX)." else "Immagine: $img.")
    }

    private fun meanSpectrumDb(x: FloatArray): DoubleArray {
        val S = Dsp.stftMag(x, 2048, 512)
        val m = DoubleArray(S[0].size)
        for (f in S) for (b in f.indices) m[b] += f[b].toDouble()
        return DoubleArray(m.size) { db(m[it] / S.size) }
    }

    private val BANDS = linkedMapOf("bassi" to (80.0 to 250.0), "medio-bassi" to (250.0 to 500.0),
        "medi" to (500.0 to 1500.0), "medio-alti" to (1500.0 to 4000.0), "presenza" to (4000.0 to 8000.0))

    private fun tone(y: FloatArray): Effect {
        val P = Dsp.stftMag(y, 4096, 1024, power = true)
        val f = Dsp.fftFreqs(SR, 4096)
        var tot = 0.0
        val bandSum = DoubleArray(BANDS.size)
        val keys = BANDS.keys.toList()
        val cents = ArrayList<Double>()
        for (frame in P) {
            var num = 0.0; var den = 0.0
            for (b in frame.indices) {
                tot += frame[b]
                keys.forEachIndexed { k, name -> val (lo, hi) = BANDS.getValue(name); if (f[b] >= lo && f[b] < hi) bandSum[k] += frame[b] }
                val m = sqrt(frame[b].toDouble()); num += f[b] * m; den += m
            }
            if (den > 0) cents.add(num / den)
        }
        val lv = keys.mapIndexed { k, name -> name to 10 * log10(bandSum[k] / (tot + 1e-30) + 1e-12) }.toMap()
        val centroid = Dsp.percentile(cents.toDoubleArray(), 50.0)
        val scoop = lv.getValue("medi") < (lv.getValue("medio-bassi") + lv.getValue("medio-alti")) / 2 - 3
        val bright = if (centroid < 1200) "scuro" else if (centroid > 2600) "brillante" else "bilanciato"
        fun eq(v: Double, ref: Double) = r1((5 + (v - ref) / 2).coerceIn(0.0, 10.0))
        val ampEq = linkedMapOf("bass" to eq(lv.getValue("bassi"), -6.0), "middle" to eq(lv.getValue("medi"), -3.0),
            "treble" to eq(lv.getValue("medio-alti"), -6.5), "presence" to eq(lv.getValue("presenza"), -14.0))
        return Effect("EQ / timbro", true, bright + if (scoop) " + mid scoop" else "", 0.6,
            linkedMapOf("centroide_hz" to centroid.roundToInt(), "bande_db" to lv.mapValues { r1(it.value) }, "eq_ampli_suggerito" to ampEq),
            "Timbro $bright" + (if (scoop) ", medi scavati (mid scoop)" else "") + ".")
    }

    // ---------------------------------------------------------------- catena
    fun chain(results: List<Effect>): List<ChainItem> {
        val by = results.filter { it.detected == true }.associateBy { it.effect }
        val out = ArrayList<ChainItem>()
        if ("compressore" in by) out.add(ChainItem("Compressore", "sustain medio, attacco lento"))
        val d = by["distorsione"]
        out.add(if (d != null) ChainItem("Drive / Ampli", "${d.label}, gain ~${d.params["gain_0_10"]}/10") else ChainItem("Ampli", "clean"))
        by["EQ / timbro"]?.let {
            @Suppress("UNCHECKED_CAST") val eq = it.params["eq_ampli_suggerito"] as Map<String, Any?>
            out.add(ChainItem("EQ ampli", "Bass ${eq["bass"]} · Mid ${eq["middle"]} · Treble ${eq["treble"]} · Presence ${eq["presence"]}"))
        }
        if ("noise gate" in by) out.add(ChainItem("Noise gate", "soglia medio-alta"))
        for (k in listOf("chorus", "tremolo", "vibrato")) by[k]?.let { out.add(ChainItem(k.replaceFirstChar { c -> c.uppercase() }, "rate ${it.params["rate_hz"]} Hz")) }
        by["delay"]?.let { e ->
            val p = e.params
            out.add(ChainItem("Delay", "${p["tempo_ms"]} ms" + (p["suddivisione"]?.let { " ($it)" } ?: "") +
                ", feedback ${p["feedback_percent"]}%, mix ${p["mix_percent_stimato"]}%"))
        }
        by["riverbero"]?.let { e -> val p = e.params
            out.add(ChainItem("Riverbero", "${e.label}, decay ${p["rt60_s"]} s, mix ${p["mix_percent_stimato"]}%")) }
        return out
    }

    // ---------------------------------------------------------------- ingresso
    /**
     * Analizza uno stem stereo (canali planari) a qualsiasi frequenza di campionamento.
     * isPart = true per gli stem SX/centro/DX (l'immagine stereo è data dallo split).
     */
    fun analyze(left: FloatArray, right: FloatArray, sr: Int, tempo: Double?, isPart: Boolean = false): EffectsReport {
        val l = Dsp.resample(left, sr, SR); val r = Dsp.resample(right, sr, SR)
        val y = FloatArray(l.size) { 0.5f * (l[it] + r[it]) }
        var rms = 0.0; var peak = 0f
        for (v in y) { rms += v.toDouble() * v; peak = max(peak, abs(v)) }
        if (sqrt(rms / max(y.size, 1)) < 1e-4) return EffectsReport(emptyList(), emptyList(), 440.0, 0.0, silent = true)
        for (i in y.indices) y[i] /= (peak + 1e-9f)

        val env = Dsp.rmsDb(y, 1024, HOP_ENV)
        val onsets = Dsp.onsetDetect(y, SR, 512).map { it * 512 }.toIntArray()
        val S = Dsp.stftMag(y, 2048, 512)
        val dr = drive(y, env, S, onsets)
        val results = ArrayList<Effect>()
        results.add(dr)
        results.addAll(dynamics(env, (dr.params["gain_0_10"] as Double) / 10, dr.params["range_dinamico_db"] as Double))
        val rev = reverb(env, l, r)
        val (dly, ceps) = delay(y, Dsp.onsetStrength(y, SR, 256), tempo)
        var revOut = rev
        if (dly.detected == true && rev.detected == true) revOut = rev.copy(confidence = r2(rev.confidence * 0.7),
            description = rev.description + " La coda misurata include anche le ripetizioni del delay: il decay reale è probabilmente più corto.")
        results.add(revOut); results.add(dly)
        var mods = modulation(y, env, onsets, tempo)
        if (dly.detected == true) {
            val rep = 1000.0 / (dly.params["tempo_ms"] as Int)
            mods = mods.filterNot { m -> m.effect == "tremolo" && m.detected == true &&
                listOf(1, 2, 3).minOf { k -> abs((m.params["rate_hz"] as Double) / (rep * k) - 1) } < 0.08 }
        }
        results.addAll(mods)
        if (!isPart) results.add(stereo(l, r))
        results.add(tone(y))
        val cents = Dsp.tuningCents(y, SR)
        return EffectsReport(results, chain(results), r1(440 * 2.0.pow(cents / 1200)), r1(cents))
    }
}
