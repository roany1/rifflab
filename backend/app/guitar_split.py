"""Seconda separazione, solo per le chitarre: divisione per posizione stereo.

Nei mix rock/metal le ritmiche sono quasi sempre doppiate e aperte a sinistra e
a destra, mentre assoli e parti melodiche stanno al centro. Demucs mette tutte
le chitarre in un unico stem; qui le dividiamo usando coerenza di fase e
panning di ciascun bin tempo-frequenza.
"""
from __future__ import annotations

import numpy as np
from scipy.signal import istft, stft

N_FFT = 4096
HOP = 1024


def stereo_width(audio: np.ndarray) -> float:
    """Rapporto energia side/mid (0 = mono, ~1 = canali scorrelati)."""
    mid = 0.5 * (audio[0] + audio[1])
    side = 0.5 * (audio[0] - audio[1])
    em = float(np.sum(mid ** 2)) + 1e-12
    return float(np.sum(side ** 2)) / em


def pan_split(audio: np.ndarray, sr: int, smooth_frames: int = 16) -> dict[str, np.ndarray]:
    """Divide lo stem chitarra in centro / sinistra / destra.

    Centro = ciò che è COERENTE tra i due canali (stessa fase e ampiezza: solista,
    chitarra mono al centro). Due take doppiate e aperte L/R suonano le stesse note,
    quindi hanno moduli simili su entrambi i canali, ma fasi indipendenti: la coerenza
    mediata nel tempo (Avendano & Jot) è bassa e finiscono nei canali laterali.

    L'uscita ricostruisce esattamente lo stem: centro + sinistra + destra = originale.
    """
    from scipy.ndimage import uniform_filter1d

    n = audio.shape[1]
    _, _, L = stft(audio[0], sr, nperseg=N_FFT, noverlap=N_FFT - HOP)
    _, _, R = stft(audio[1], sr, nperseg=N_FFT, noverlap=N_FFT - HOP)

    def smooth(x):
        return uniform_filter1d(x, size=smooth_frames, axis=1, mode="nearest")

    cross = L * np.conj(R)
    cr = smooth(cross.real) + 1j * smooth(cross.imag)
    pl = np.maximum(smooth(np.abs(L) ** 2), 0.0)
    pr = np.maximum(smooth(np.abs(R) ** 2), 0.0)
    coherence = np.abs(cr) / np.sqrt(pl * pr + 1e-12)            # 0..1
    pan = (np.sqrt(pr) - np.sqrt(pl)) / (np.sqrt(pl) + np.sqrt(pr) + 1e-9)

    # peso "centro": coerente E non spostato lateralmente
    centered = 1.0 - np.clip((np.abs(pan) - 0.2) / 0.4, 0.0, 1.0)
    w_c = np.clip((coherence - 0.7) / 0.25, 0.0, 1.0) ** 2 * centered

    def inv(X):
        _, y = istft(X, sr, nperseg=N_FFT, noverlap=N_FFT - HOP)
        y = y[:n]
        return np.pad(y, (0, n - y.size)) if y.size < n else y

    lc, rc = inv(L * w_c), inv(R * w_c)
    zeros = np.zeros(n, dtype=np.float32)
    return {
        "guitar_center": np.vstack([lc, rc]).astype(np.float32),
        "guitar_left": np.vstack([audio[0] - lc, zeros]).astype(np.float32),
        "guitar_right": np.vstack([zeros, audio[1] - rc]).astype(np.float32),
    }


def describe_parts(parts: dict[str, np.ndarray], total: np.ndarray) -> dict[str, float]:
    """Quota di energia di ciascuna parte rispetto allo stem chitarra intero."""
    et = float(np.sum(total ** 2)) + 1e-12
    return {k: float(np.sum(v ** 2)) / et for k, v in parts.items()}
