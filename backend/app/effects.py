"""Stima degli effetti di una traccia di chitarra separata.

Non esiste un modello pubblico affidabile che "riconosca la pedaliera" da un mix,
quindi ogni effetto è stimato con una misura fisica dedicata e una confidenza:

  distorsione/gain  -> crest factor, flatness spettrale 1-6 kHz, energia in alta
  compressione      -> range dinamico dell'inviluppo RMS
  noise gate        -> silenzio digitale netto tra le note
  riverbero         -> decadimento a due pendenze dopo gli stop (RT60 della coda)
  delay             -> picco nel cepstrum di potenza (un'eco di ritardo t crea un picco
                       alla quefrency t; il rapporto picco 2t/t dà il feedback)
  chorus/vibrato    -> modulazione del pitch (pYIN) coerente in fase su tutto il brano
                       (Lomb-Scargle sulle note tenute unite sull'asse dei tempi)
  tremolo           -> come sopra, sull'ampiezza
  phaser/flanger/wah-> NON stimati: la misura sul centroide non ha passato i test
  stereo            -> larghezza, correlazione L/R, doppia ripresa (double tracking)
  EQ/timbro         -> energia per banda, mid scoop, brillantezza

Le soglie sono una prima taratura su segnali sintetici: vanno rifinite con brani
di riferimento di cui si conosce la catena effetti (vedi tests/test_effects.py).
Gli artefatti della separazione (code di riverbero finite in 'other', bleed)
abbassano l'affidabilità: per questo ogni voce riporta una confidenza.
"""
from __future__ import annotations

import librosa
import numpy as np
from scipy.signal import butter, sosfiltfilt

SR_A = 22050
HOP_ENV = 220            # 10 ms
FRAME = 2048


# ------------------------------------------------------------------ helpers
def _db(x, floor=1e-10):
    return 20.0 * np.log10(np.maximum(x, floor))


def _clip01(x):
    return float(np.clip(x, 0.0, 1.0))


def _band(y, sr, lo, hi):
    sos = butter(4, [lo, hi], btype="band", fs=sr, output="sos")
    return sosfiltfilt(sos, y)


def _envelope_db(y):
    rms = librosa.feature.rms(y=y, frame_length=1024, hop_length=HOP_ENV, center=True)[0]
    return _db(rms)


def _sustained_segments(y, sr, min_len=0.45, max_total=40.0):
    """Tratti senza nuovi attacchi (note/accordi tenuti) dove misurare le modulazioni."""
    onsets = librosa.onset.onset_detect(y=y, sr=sr, units="samples", backtrack=False,
                                        delta=0.07)
    env = _envelope_db(y)
    active_thr = env.max() - 35
    bounds = np.concatenate([onsets, [len(y)]])
    segs, total = [], 0.0
    for a, b in zip(bounds[:-1], bounds[1:]):
        a2 = a + int(0.06 * sr)                     # salta il transitorio d'attacco
        if (b - a2) / sr < min_len:
            continue
        e = env[a2 // HOP_ENV: b // HOP_ENV]
        if e.size == 0 or np.median(e) < active_thr:
            continue
        segs.append((a2, b))
        total += (b - a2) / sr
        if total >= max_total:
            break
    return segs


def _consistent(rates, tol=0.2):
    """Un LFO vero ha la stessa velocità su tutte le note; il fraseggio no."""
    r = np.asarray(rates, float)
    return r.size >= 2 and float(np.std(r) / (np.mean(r) + 1e-9)) < tol


def _periodicity(sig, fs, fmin, fmax):
    """Frequenza dominante e 'prominenza' (picco / mediana dello spettro) di un segnale lento."""
    sig = np.asarray(sig, float)
    if sig.size < 8:
        return None, 0.0, 0.0
    t = np.arange(sig.size)
    sig = sig - np.polyval(np.polyfit(t, sig, 1), t)          # toglie il decadimento lineare
    n = max(int(2 ** np.ceil(np.log2(sig.size * 4))), 256)
    spec = np.abs(np.fft.rfft(sig * np.hanning(sig.size), n))
    f = np.fft.rfftfreq(n, 1 / fs)
    m = (f >= fmin) & (f <= fmax)
    fmin = max(fmin, 1.25 * fs / sig.size)     # serve più di un ciclo completo
    m = (f >= fmin) & (f <= fmax)
    if m.sum() < 3:
        return None, 0.0, 0.0
    i = int(np.argmax(spec[m]))
    if i == 0 or i == m.sum() - 1:              # massimo sul bordo = trend, non oscillazione
        return None, 0.0, 0.0
    prom = float(spec[m][i] / (np.median(spec[(f > 0) & (f <= fmax * 2)]) + 1e-12))
    amp = float(np.std(sig) * np.sqrt(2))
    return float(f[m][i]), prom, amp


# ------------------------------------------------------------------ singoli effetti
def _note_decay_slope(y, sr):
    """Pendenza mediana (dB/s) dell'inviluppo 50-350 ms dopo ogni attacco.
    Una nota pulita decade (-10/-30 dB/s), una nota saturata resta piatta (~0)."""
    onsets = librosa.onset.onset_detect(y=y, sr=sr, units="samples")
    env = _envelope_db(y)
    fs = sr / HOP_ENV
    slopes = []
    for a, b in zip(onsets, np.concatenate([onsets[1:], [len(y)]])):
        i0 = a // HOP_ENV + 5
        i1 = min(b // HOP_ENV - 2, i0 + 30)
        if i1 - i0 > 10 and env[i0] > env.max() - 30:
            slopes.append(np.polyfit(np.arange(i1 - i0) / fs, env[i0:i1], 1)[0])
    return float(np.median(slopes)) if len(slopes) >= 3 else -10.0


def analyze_drive(y, sr):
    win = int(0.1 * sr)
    n = len(y) // win
    frames = y[: n * win].reshape(n, win)
    rms = np.sqrt((frames ** 2).mean(axis=1)) + 1e-12
    loud = rms >= np.percentile(rms, 70)          # solo suono diretto, niente code
    crest = float(np.median(_db(np.abs(frames[loud]).max(axis=1) / rms[loud])))

    S = np.abs(librosa.stft(y, n_fft=FRAME, hop_length=512))
    freqs = librosa.fft_frequencies(sr=sr, n_fft=FRAME)
    e = S.sum(axis=0)
    a = e >= np.percentile(e, 70)
    band = S[(freqs >= 1000) & (freqs <= 6000)][:, a] + 1e-10
    flat = float(np.median(np.exp(np.mean(np.log(band), axis=0)) / np.mean(band, axis=0)))
    env = _envelope_db(y)
    act_env = env[env > env.max() - 40]
    dr = float(np.percentile(act_env, 95) - np.percentile(act_env, 10)) if act_env.size else 0.0
    slope = _note_decay_slope(y, sr)

    # la saturazione "squadra" la forma d'onda (crest basso), annulla il decadimento
    # delle note (sustain) e riempie lo spettro tra le armoniche (flatness)
    score = (0.40 * _clip01((10.0 - crest) / 4.0)
             + 0.50 * _clip01((slope + 12.0) / 11.0)
             + 0.10 * _clip01((flat - 0.20) / 0.15))
    if score < 0.25:
        label, desc = "pulito", "Suono clean, poca o nessuna saturazione."
    elif score < 0.45:
        label, desc = "crunch leggero", "Ampli al limite della saturazione (edge of breakup) o overdrive leggero."
    elif score < 0.68:
        label, desc = "overdrive / crunch", "Saturazione media: overdrive tipo Tube Screamer o ampli crunch."
    else:
        label, desc = "distorsione high-gain", "Distorsione pesante: ampli high-gain o pedale distortion."
    return {
        "effect": "distorsione", "detected": score >= 0.25, "label": label,
        "confidence": round(0.5 + 0.5 * abs(score - 0.35) / 0.65, 2),
        "params": {"gain_0_10": round(score * 10, 1), "crest_db": round(crest, 1),
                   "flatness_hf": round(flat, 3), "range_dinamico_db": round(dr, 1),
                   "decadimento_note_db_s": round(slope, 1)},
        "description": desc,
    }


def analyze_dynamics(y, sr, drive_score, dr):
    env = _envelope_db(y)
    # la distorsione comprime già di suo: la compressione "vera" si giudica sui suoni puliti
    comp = dr < 9.0 and drive_score < 0.3
    gaps = env[(env < env.max() - 45)]
    gate = bool(gaps.size > 0.05 * env.size and np.percentile(gaps, 50) < -80)
    return [
        {"effect": "compressore", "detected": comp,
         "confidence": round(_clip01(abs(dr - 9.0) / 6.0) * (0.4 if drive_score >= 0.45 else 0.8), 2),
         "params": {"range_dinamico_db": round(dr, 1)},
         "description": ("Dinamica schiacciata con suono poco saturo: probabile compressore."
                         if comp else "Dinamica naturale (o compressione dovuta al gain).")},
        {"effect": "noise gate", "detected": gate, "confidence": 0.4 if gate else 0.3,
         "params": {},
         "description": ("Silenzi netti tra le note: probabile noise gate (tipico nell'high-gain). "
                         "Attenzione: anche la separazione può azzerare i silenzi.")
                        if gate else "Nessun gate evidente."},
    ]


def analyze_reverb(y, stereo, sr):
    env = _envelope_db(y)
    fs_env = sr / HOP_ENV
    floor = np.percentile(env, 5)
    top = env.max()
    rt60s, tails, corr = [], [], []
    k6 = int(0.06 * fs_env)
    i = k6
    while i < len(env) - int(0.3 * fs_env):
        pre = env[i - k6]
        if pre > top - 30 and pre - env[i] > 7:          # stop netto della nota
            seg = env[i: i + int(0.8 * fs_env)]
            rise = np.where(seg[3:] - np.minimum.accumulate(seg)[3:] > 4)[0]
            if rise.size:                                 # la coda finisce al prossimo attacco
                seg = seg[: rise[0] + 3]
            if seg.size >= int(0.25 * fs_env):
                tail_rel = float(env[i + 5] - pre)       # livello della coda 50 ms dopo
                valid = seg > max(floor, -100) + 6
                if valid.sum() > 10:
                    t = np.arange(seg.size)[valid] / fs_env
                    slope = np.polyfit(t, seg[valid], 1)[0]
                    if slope < -1:
                        rt60s.append(min(-60.0 / slope, 10.0))
                        tails.append(tail_rel)
                        a = i * HOP_ENV
                        b = a + int(0.3 * sr)
                        l, r = stereo[0][a:b], stereo[1][a:b]
                        if np.std(l) > 0 and np.std(r) > 0:
                            corr.append(float(np.corrcoef(l, r)[0, 1]))
                else:
                    rt60s.append(0.1)                     # coda già sparita: secco
                    tails.append(-60.0)
            i += int(0.5 * fs_env)
        else:
            i += 1
    if len(rt60s) < 3:
        return {"effect": "riverbero", "detected": None, "confidence": 0.2, "params": {},
                "description": "Non ci sono abbastanza stop netti per misurare la coda."}
    rt60 = float(np.median(rt60s))
    tail = float(np.median(tails))
    c = float(np.median(corr)) if corr else 1.0
    detected = rt60 > 0.5 and tail > -24
    if rt60 < 0.8:
        kind = "room / spring corto"
    elif rt60 < 1.8:
        kind = "plate / hall medio"
    elif rt60 < 3.5:
        kind = "hall grande"
    else:
        kind = "ambient / shimmer"
    mix = int(np.clip(10 ** (tail / 20) * 170, 0, 100))
    return {
        "effect": "riverbero", "detected": detected, "label": kind if detected else "secco",
        "confidence": round(min(0.9, 0.3 + 0.05 * len(rt60s)) * (1.0 if c < 0.9 else 0.8), 2),
        "params": {"rt60_s": round(rt60, 2), "livello_coda_db": round(tail, 1),
                   "mix_percent_stimato": mix, "correlazione_LR_coda": round(c, 2),
                   "stop_misurati": len(rt60s)},
        "description": (f"Coda di {rt60:.1f} s ({kind}), mix circa {mix}%."
                        if detected else "Suono asciutto o con ambiente molto corto."),
    }


NOTE_DIVS = {1.0: "1/4", 0.75: "1/8 puntato", 0.5: "1/8", 2 / 3: "1/4 terzina",
             1 / 3: "1/8 terzina", 0.25: "1/16", 1.5: "1/4 puntato", 2.0: "1/2"}


def analyze_delay(y, sr, tempo):
    nwin = int(4.0 * sr)
    hop = nwin // 2
    qmin, qmax = int(0.06 * sr), int(1.2 * sr)
    w = np.hanning(nwin)
    ceps = []
    for a in range(0, max(len(y) - nwin, 1), hop):
        seg = y[a: a + nwin]
        if seg.size < nwin or np.sqrt(np.mean(seg ** 2)) < 1e-3:
            continue
        spec = np.abs(np.fft.rfft(seg * w)) + 1e-9
        ceps.append(np.fft.irfft(np.log(spec))[: qmax + qmax + 4])
    if len(ceps) < 2:
        return {"effect": "delay", "detected": None, "confidence": 0.2, "params": {},
                "description": "Traccia troppo corta o silenziosa per cercare echi."}
    c = np.mean(ceps, axis=0)
    region = c[qmin:qmax]
    med = np.median(region)
    mad = np.median(np.abs(region - med)) + 1e-9

    # flusso spettrale (attacchi): un'eco ripete gli attacchi esattamente dopo tau
    oenv = librosa.onset.onset_strength(y=y, sr=sr, hop_length=256)
    oenv = oenv - oenv.mean()
    oac = np.correlate(oenv, oenv, "full")[len(oenv) - 1:]
    oac /= oac[0] + 1e-9
    fs_o = sr / 256

    def isolation(q):
        """Picco / massimo dei vicini a 2-30 ms: le 'rahmoniche' del pitch formano un pettine."""
        a, b = int(0.002 * sr), int(0.030 * sr)
        nb = np.concatenate([c[max(q - b, 0): q - a], c[q + a: q + b]])
        return float(c[q] / (np.max(nb) + 1e-9)) if nb.size else 0.0

    order = np.argsort(region)[::-1]
    q, peak, z, iso, onset_corr = qmin, 0.0, 0.0, 0.0, 0.0
    taken: list[int] = []
    for k in order[:400]:
        qq = qmin + int(k)
        if any(abs(qq - t) < int(0.005 * sr) for t in taken):
            continue
        taken.append(qq)
        if len(taken) > 8:
            break
        isq = isolation(qq)
        lag = int(round(qq / sr * fs_o))
        oc = float(np.max(oac[max(lag - 1, 0): lag + 2])) if lag + 2 < len(oac) else 0.0
        if isq > 4.0 or (isq > 1.6 and oc > 0.12):
            q, peak, iso, onset_corr = qq, float(c[qq]), isq, oc
            z = (peak - med) / mad
            break
    tau = q / sr
    c2 = float(np.max(c[2 * q - 3: 2 * q + 4])) if 2 * q + 4 < len(c) else 0.0
    mix = peak
    feedback = float(np.clip(c2 / (peak + 1e-9) + mix / 2, 0.0, 0.95))
    detected = z > 12 and peak > 0.01
    sync = None
    if tempo and detected:
        beat = 60.0 / tempo
        ratio = tau / beat
        best = min(NOTE_DIVS, key=lambda r: abs(ratio / r - 1))
        if abs(ratio / best - 1) < 0.04:
            sync = NOTE_DIVS[best]
    kind = None
    if detected:
        kind = "slapback" if tau < 0.15 else ("delay ritmico" if sync else "delay")
    return {
        "_ceps": (c, med, mad),
        "effect": "delay", "detected": detected, "label": kind,
        "confidence": round(_clip01((z - 6) / 20), 2),
        "params": ({"tempo_ms": round(tau * 1000), "feedback_percent": round(feedback * 100),
                    "mix_percent_stimato": int(np.clip(mix * 200, 5, 100)),
                    "suddivisione": sync, "z_score": round(float(z), 1),
                    "isolamento": round(iso, 1), "conferma_attacchi": round(onset_corr, 2)} if detected
                   else {"z_score": round(float(z), 1)}),
        "description": (f"Eco a {tau * 1000:.0f} ms" + (f" (in tempo: {sync})" if sync else "")
                        + f", feedback circa {feedback * 100:.0f}%."
                        if detected else "Nessuna eco regolare rilevata."),
    }


def _lomb(t, v, fmin, fmax, n=600):
    """Periodogramma di Lomb-Scargle su campioni irregolari (note separate da buchi).
    Ritorna (freq, prominenza, ampiezza della sinusoide alla freq di picco)."""
    from scipy.signal import lombscargle
    t, v = np.asarray(t, float), np.asarray(v, float)
    if t.size < 50 or (t.max() - t.min()) < 2.0 / fmin:
        fmin = 2.0 / max(t.max() - t.min(), 1e-3) if t.size else fmin
    if t.size < 50 or fmin >= fmax:
        return None, 0.0, 0.0
    v = v - v.mean()
    freqs = np.linspace(fmin, fmax, n)
    p = lombscargle(t, v, 2 * np.pi * freqs)
    i = int(np.argmax(p))
    if i == 0 or i == n - 1:
        return None, 0.0, 0.0
    prom = float(p[i] / (np.median(p) + 1e-12))
    w = 2 * np.pi * freqs[i]
    A = np.column_stack([np.sin(w * t), np.cos(w * t)])
    coef, *_ = np.linalg.lstsq(A, v, rcond=None)
    return float(freqs[i]), prom, float(np.hypot(*coef))


def _rhythm_penalty(f, tempo):
    """Le note cadono sulla griglia: una periodicità al tempo del brano (o suoi multipli)
    è spesso il fraseggio, non un LFO. Lì chiediamo un'evidenza 3 volte più forte."""
    if not tempo or f is None:
        return 1.0
    beat_hz = tempo / 60.0
    for mult in (0.25, 0.5, 1, 1.5, 2, 3, 4, 6, 8):
        if abs(f / (beat_hz * mult) - 1) < 0.03:
            return 3.0
    return 1.0


def analyze_modulation(y, sr, tempo=None):
    """Gli LFO (chorus, phaser, tremolo) girano in continuo: si raccolgono le misure di
    tutte le note tenute sull'asse dei tempi assoluto e si cerca una periodicità coerente
    in fase su tutto il brano. Il vibrato a mano, irregolare, non si somma in fase."""
    segs = _sustained_segments(y, sr, min_len=0.35, max_total=60.0)
    if len(segs) < 3:
        return [{"effect": "modulazione", "detected": None, "confidence": 0.2, "params": {},
                 "description": "Mancano note tenute abbastanza lunghe per misurare modulazioni."}]
    out = []
    hop = 256
    pt, pv, at, av = [], [], [], []
    n_amp_segs = 0
    amp_segs = []
    for a, b in segs:
        seg = y[a:b]
        f0, vflag, _ = librosa.pyin(seg, fmin=70, fmax=1200, sr=sr, hop_length=hop,
                                    frame_length=2048)
        tt = a / sr + np.arange(f0.size) * hop / sr
        ok = np.isfinite(f0) & (vflag if vflag is not None else True)
        if ok.sum() > 10:
            cents = 1200 * np.log2(f0[ok] / np.median(f0[ok]))
            keep = np.abs(cents) < 80                        # via salti d'ottava/bending
            cc = cents[keep] - np.median(cents[keep])
            pt.extend(tt[ok][keep]); pv.extend(cc * np.hanning(cc.size + 2)[1:-1])
        if (b - a) / sr < 0.8:          # tremolo: servono note lunghe (>= 2 cicli a 2.5 Hz)
            continue
        te = a / sr + np.arange(int((b - a) / HOP_ENV) + 1) * HOP_ENV / sr
        env = _envelope_db(seg)
        m = min(len(te), len(env))
        if m > 15:
            n_amp_segs += 1
            k = np.arange(m)
            # finestra di Hann per segmento: evita che i bordi delle note (che cadono sulla
            # griglia ritmica) creino una falsa periodicità al tempo del brano
            win = np.hanning(m + 2)[1:-1]
            resid = (env[:m] - np.polyval(np.polyfit(k, env[:m], 2), k)) * win
            at.extend(te[:m]); av.extend(resid)
            amp_segs.append((te[:m] - te[0], resid))

    # --- chorus / vibrato (pitch)
    f, prom, amp = _lomb(pt, pv, 0.2, 9.0)
    if f is not None and prom > 25 * _rhythm_penalty(f, tempo) and amp > 2.0:
        if f < 3.5:
            out.append({"effect": "chorus", "detected": True, "label": "chorus",
                        "confidence": round(_clip01(0.3 + prom / 150), 2),
                        "params": {"rate_hz": round(f, 2), "depth_cent": round(amp, 1)},
                        "description": f"Intonazione che ondeggia in modo regolare a {f:.1f} Hz su tutte le note: chorus."})
        else:
            out.append({"effect": "vibrato", "detected": True, "label": "vibrato (pedale)",
                        "confidence": round(_clip01(0.3 + prom / 150), 2),
                        "params": {"rate_hz": round(f, 2), "depth_cent": round(amp, 1)},
                        "description": f"Vibrato regolare a {f:.1f} Hz, costante su tutto il brano: pedale vibrato/Uni-Vibe."})
    else:
        out.append({"effect": "chorus", "detected": False, "confidence": 0.5,
                    "params": {"prominenza": round(prom, 1)},
                    "description": "Nessuna modulazione di intonazione regolare."})

    # --- tremolo (ampiezza)
    f, prom, amp = _lomb(at, av, 2.5, 15.0)
    def not_an_lfo(freq, global_amp):
        """Un tremolo vero modula TUTTE le note con fase libera rispetto all'attacco.
        Scarta: fase sempre uguale dall'attacco (eco, fraseggio) oppure modulazione
        presente solo in poche note (es. ripetizioni del delay di un solista sopra la ritmica)."""
        ph, amps = [], []
        w = 2 * np.pi * freq
        for tl, v in amp_segs:
            co, *_ = np.linalg.lstsq(np.column_stack([np.sin(w * tl), np.cos(w * tl)]), v, rcond=None)
            ph.append(np.arctan2(co[1], co[0]))
            amps.append(np.hypot(*co))
        if len(ph) < 4:
            return True
        locked = float(np.abs(np.mean(np.exp(1j * np.asarray(ph))))) > 0.75
        spread = float(np.mean(np.asarray(amps) > 0.5 * global_amp)) < 0.6
        return locked or spread

    if (n_amp_segs >= 4 and f is not None and prom > 60 * _rhythm_penalty(f, tempo) and amp > 1.0
            and not not_an_lfo(f, amp)):
        out.append({"effect": "tremolo", "detected": True, "label": "tremolo",
                    "confidence": round(_clip01(0.3 + prom / 150), 2),
                    "params": {"rate_hz": round(f, 2), "profondita_db": round(2 * amp, 1)},
                    "description": f"Volume che pulsa a {f:.1f} Hz sulle note tenute: tremolo."})
    # phaser, flanger e wah NON sono stimati: con misure sul centroide spettrale il test
    # sintetico dava sia falsi positivi sia velocità sbagliate. Serve un classificatore
    # addestrato (vedi README, dataset IDMT-SMT-Audio-Effects).
    out.append({"effect": "phaser/flanger/wah", "detected": None, "confidence": 0.0, "params": {},
                "description": "Non stimati in questa versione (misura non affidabile)."})
    return out


def analyze_stereo(stereo, sr):
    l, r = stereo[0], stereo[1]
    mid, side = 0.5 * (l + r), 0.5 * (l - r)
    width = float(np.sum(side ** 2) / (np.sum(mid ** 2) + 1e-12))
    corr = float(np.corrcoef(l, r)[0, 1]) if np.std(l) > 0 and np.std(r) > 0 else 0.0
    Sl = np.abs(librosa.stft(librosa.resample(l, orig_sr=sr, target_sr=SR_A), n_fft=2048)).mean(axis=1)
    Sr = np.abs(librosa.stft(librosa.resample(r, orig_sr=sr, target_sr=SR_A), n_fft=2048)).mean(axis=1)
    spec_corr = (float(np.corrcoef(_db(Sl), _db(Sr))[0, 1])
                 if np.std(Sl) > 0 and np.std(Sr) > 0 else 0.0)
    bal = float(10 * np.log10((np.sum(r ** 2) + 1e-12) / (np.sum(l ** 2) + 1e-12)))
    double = corr < 0.4 and spec_corr > 0.9 and abs(bal) < 4
    if width < 0.02:
        img = "mono / centrata"
    elif double:
        img = "doppia ripresa aperta L/R (double tracking)"
    elif abs(bal) > 6:
        img = "spostata a " + ("destra" if bal > 0 else "sinistra")
    else:
        img = "stereo (effetti stereo o microfoni multipli)"
    return {"effect": "immagine stereo", "detected": True, "label": img,
            "confidence": 0.7,
            "params": {"larghezza": round(width, 3), "correlazione_LR": round(corr, 2),
                       "bilanciamento_db": round(bal, 1)},
            "description": ("Due take diverse panpottate: per suonarci sopra togli una delle due "
                            "(split chitarre SX/DX)." if double else f"Immagine: {img}.")}


BANDS = {"bassi": (80, 250), "medio-bassi": (250, 500), "medi": (500, 1500),
         "medio-alti": (1500, 4000), "presenza": (4000, 8000)}


def analyze_tone(y, sr):
    S = np.abs(librosa.stft(y, n_fft=4096, hop_length=1024)) ** 2
    f = librosa.fft_frequencies(sr=sr, n_fft=4096)
    tot = S.sum()
    lv = {k: float(10 * np.log10(S[(f >= a) & (f < b)].sum() / tot + 1e-12)) for k, (a, b) in BANDS.items()}
    centroid = float(np.median(librosa.feature.spectral_centroid(S=np.sqrt(S), sr=sr)[0]))
    scoop = lv["medi"] < (lv["medio-bassi"] + lv["medio-alti"]) / 2 - 3
    bright = "scuro" if centroid < 1200 else ("brillante" if centroid > 2600 else "bilanciato")
    # punto di partenza per l'EQ dell'ampli (0-10), da rifinire a orecchio
    ref = {"bassi": -6.0, "medi": -3.0, "medio-alti": -6.5, "presenza": -14.0}
    amp_eq = {
        "bass": round(float(np.clip(5 + (lv["bassi"] - ref["bassi"]) / 2, 0, 10)), 1),
        "middle": round(float(np.clip(5 + (lv["medi"] - ref["medi"]) / 2, 0, 10)), 1),
        "treble": round(float(np.clip(5 + (lv["medio-alti"] - ref["medio-alti"]) / 2, 0, 10)), 1),
        "presence": round(float(np.clip(5 + (lv["presenza"] - ref["presenza"]) / 2, 0, 10)), 1),
    }
    desc = f"Timbro {bright}" + (", medi scavati (mid scoop)" if scoop else "") + "."
    return {"effect": "EQ / timbro", "detected": True, "label": bright + (" + mid scoop" if scoop else ""),
            "confidence": 0.6,
            "params": {"centroide_hz": round(centroid), "bande_db": {k: round(v, 1) for k, v in lv.items()},
                       "eq_ampli_suggerito": amp_eq},
            "description": desc}


def tuning_reference(y, sr):
    off = float(librosa.estimate_tuning(y=y, sr=sr))  # frazione di semitono
    cents = off * 100
    return {"a4_hz": round(440 * 2 ** (cents / 1200), 1), "offset_cent": round(cents, 1)}


# ------------------------------------------------------------------ pipeline
def suggested_chain(results: list[dict]) -> list[dict]:
    by = {r["effect"]: r for r in results if r.get("detected")}
    chain = []
    if "compressore" in by:
        chain.append({"blocco": "Compressore", "impostazioni": "sustain medio, attacco lento"})
    d = by.get("distorsione")
    if d:
        g = d["params"]["gain_0_10"]
        chain.append({"blocco": "Drive / Ampli", "impostazioni": f"{d['label']}, gain ~{g}/10"})
    else:
        chain.append({"blocco": "Ampli", "impostazioni": "clean"})
    t = by.get("EQ / timbro")
    if t:
        eq = t["params"]["eq_ampli_suggerito"]
        chain.append({"blocco": "EQ ampli", "impostazioni":
                      f"Bass {eq['bass']} · Mid {eq['middle']} · Treble {eq['treble']} · Presence {eq['presence']}"})
    if "noise gate" in by:
        chain.append({"blocco": "Noise gate", "impostazioni": "soglia medio-alta"})
    for k in ("chorus", "tremolo", "vibrato"):
        if k in by:
            p = by[k]["params"]
            chain.append({"blocco": k.capitalize(), "impostazioni": f"rate {p.get('rate_hz')} Hz"})
    if "delay" in by:
        p = by["delay"]["params"]
        chain.append({"blocco": "Delay", "impostazioni":
                      f"{p['tempo_ms']} ms" + (f" ({p['suddivisione']})" if p.get("suddivisione") else "")
                      + f", feedback {p['feedback_percent']}%, mix {p['mix_percent_stimato']}%"})
    if "riverbero" in by:
        p = by["riverbero"]["params"]
        chain.append({"blocco": "Riverbero", "impostazioni":
                      f"{by['riverbero']['label']}, decay {p['rt60_s']} s, mix {p['mix_percent_stimato']}%"})
    return chain


def _clean(x):
    """JSON-safe: NaN/inf -> None, tipi numpy -> Python."""
    if isinstance(x, dict):
        return {k: _clean(v) for k, v in x.items()}
    if isinstance(x, (list, tuple)):
        return [_clean(v) for v in x]
    if isinstance(x, (np.floating, float)):
        return float(x) if np.isfinite(x) else None
    if isinstance(x, np.integer):
        return int(x)
    if isinstance(x, np.bool_):
        return bool(x)
    return x


def analyze(stereo: np.ndarray, sr: int, tempo: float | None = None, is_part: bool = False) -> dict:
    """is_part=True per gli stem SX/centro/DX: l'immagine stereo è data dallo split, non va stimata."""
    return _clean(_analyze(stereo, sr, tempo, is_part))


def _analyze(stereo: np.ndarray, sr: int, tempo: float | None, is_part: bool) -> dict:
    """stereo: array [2, n] float. Ritorna dizionario con effetti, catena suggerita e riferimento A4."""
    y = librosa.resample(stereo.mean(axis=0), orig_sr=sr, target_sr=SR_A)
    st = np.vstack([librosa.resample(stereo[0], orig_sr=sr, target_sr=SR_A),
                    librosa.resample(stereo[1], orig_sr=sr, target_sr=SR_A)])
    if np.sqrt(np.mean(y ** 2)) < 1e-4:
        return {"effects": [], "chain": [], "silent": True}
    y = y / (np.max(np.abs(y)) + 1e-9)

    drive = analyze_drive(y, SR_A)
    results = [drive]
    results += analyze_dynamics(y, SR_A, drive["params"]["gain_0_10"] / 10,
                                drive["params"]["range_dinamico_db"])
    rev = analyze_reverb(y, st, SR_A)
    dly = analyze_delay(y, SR_A, tempo)
    if dly.get("detected") and rev.get("detected"):
        rev["confidence"] = round(rev["confidence"] * 0.7, 2)
        rev["description"] += " La coda misurata include anche le ripetizioni del delay: il decay reale è probabilmente più corto."
    results += [rev, dly]
    mods = analyze_modulation(y, SR_A, tempo)
    dly.pop("_ceps", None)
    if dly.get("detected"):
        rep = 1000.0 / dly["params"]["tempo_ms"]
        mods = [m for m in mods if not (m["effect"] == "tremolo" and m["detected"]
                and min(abs(m["params"]["rate_hz"] / (rep * k) - 1) for k in (1, 2, 3)) < 0.08)]
    results += mods
    if not is_part:
        results.append(analyze_stereo(stereo, sr))
    results.append(analyze_tone(y, SR_A))
    return {"effects": results, "chain": suggested_chain(results),
            "tuning_reference": tuning_reference(y, SR_A), "silent": False}
