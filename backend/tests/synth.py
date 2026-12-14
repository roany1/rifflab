"""Chitarra sintetica (Karplus-Strong) + catene effetti note, per testare/tarare effects.py."""
import numpy as np
from scipy.signal import fftconvolve

SR = 44100


def ks(freq, dur, sr=SR, decay=0.996, seed=0):
    rng = np.random.default_rng(seed)
    n = int(dur * sr); p = int(sr / freq)
    buf = rng.uniform(-1, 1, p)
    for _ in range(2): buf = 0.5 * (buf + np.roll(buf, 1))   # plettrata più morbida
    out = np.zeros(n)
    for i in range(n):
        out[i] = buf[i % p]
        buf[i % p] = decay * 0.5 * (buf[i % p] + buf[(i + 1) % p])
    return out


def riff(seconds=24.0, tempo=120.0, sr=SR, sustain=False, seed=0):
    """Note e accordi su griglia di ottavi; ogni nota viene stoppata (mute) prima della successiva."""
    beat = 60 / tempo
    pattern = [(82.4, 2), (110.0, 1), (146.8, 1), (98.0, 2), (123.5, 2), (196.0, 4), (164.8, 4)]
    y = np.zeros(int(seconds * sr)); t = 0.0; k = 0; notes = []
    while t < seconds - 2:
        f, eighths = pattern[k % len(pattern)]
        if seed: f *= 2 ** (np.random.default_rng(seed * 13 + k).normal(4, 3) / 1200)   # take reale: qualche cent di scarto
        dur = eighths * beat / 2
        if sustain: dur = 1.0 + 1.3 * ((k * 0.618) % 1.0)   # durate irregolari, come in un brano vero
        note = ks(f, dur, sr, decay=0.999 if sustain else 0.997, seed=k + 1000 * seed)
        fade = int(0.02 * sr); note[-fade:] *= np.linspace(1, 0, fade)   # stop netto
        jit = np.random.default_rng(seed * 7 + k).normal(0, 0.012) if seed else 0.0   # take diversa: timing umano
        a = max(int((t + jit) * sr), 0); y[a:a + len(note)] += note[: len(y) - a]
        notes.append((t, t + dur, f)); t += dur; k += 1
        if not sustain and k % 4 == 0: t += beat   # pause per far emergere le code
    return y / np.max(np.abs(y)), notes


def dist(y, gain=25): return np.tanh(gain * y) / np.tanh(gain)
def delay(y, ms=375, fb=0.4, mix=0.35, sr=SR):
    d = int(ms / 1000 * sr)
    out = np.zeros_like(y)
    for r in range(1, 8):
        g = mix * fb ** (r - 1)
        if r * d >= len(y): break
        out[r * d:] += g * y[: len(y) - r * d]
    return y + out
def reverb(y, rt60=2.0, mix=0.4, sr=SR, seed=1):
    rng = np.random.default_rng(seed); n = int(rt60 * 1.2 * sr)
    t = np.arange(n) / sr; ir = rng.standard_normal(n) * 10 ** (-3 * t / rt60)
    ir /= np.sqrt(np.sum(ir ** 2))
    l = fftconvolve(y, ir)[: len(y)]; r = fftconvolve(y, np.roll(ir, 37) * rng.choice([-1, 1], n))[: len(y)]
    return np.vstack([y + mix * l, y + mix * r])
def chorus(y, rate=0.8, depth_ms=3.0, base_ms=12, mix=0.5, sr=SR):
    n = np.arange(len(y)); d = (base_ms + depth_ms * np.sin(2 * np.pi * rate * n / sr)) / 1000 * sr
    idx = np.clip(n - d, 0, len(y) - 1); wet = np.interp(idx, n, y)
    return (1 - mix) * y + mix * wet
def tremolo(y, rate=6.0, depth=0.6, sr=SR):
    return y * (1 - depth / 2 + depth / 2 * np.sin(2 * np.pi * rate * np.arange(len(y)) / sr))
def st(y): return np.vstack([y, y]) if y.ndim == 1 else y


def cab(y, sr=SR):
    """Simulazione grezza di cassa 4x12: passa-alto 90 Hz, passa-basso 5 kHz, picco a 2.5 kHz."""
    from scipy.signal import butter, sosfilt
    y = sosfilt(butter(2, 90, "high", fs=sr, output="sos"), y)
    y = sosfilt(butter(4, 5000, "low", fs=sr, output="sos"), y)
    pk = sosfilt(butter(2, [2000, 3200], "band", fs=sr, output="sos"), y)
    return y + 0.6 * pk


def phaser(y, rate=0.5, sr=SR, stages=4):
    """Catena di all-pass del primo ordine con frequenza modulata (phaser classico)."""
    n = np.arange(len(y)); fc = 300 * 2 ** (2.5 * (0.5 + 0.5 * np.sin(2 * np.pi * rate * n / sr)))
    t = np.tan(np.pi * fc / sr); a = (t - 1) / (t + 1); x = y.copy()
    for _ in range(stages):
        out = np.zeros_like(x); xp = yp = 0.0
        for i in range(len(x)):
            out[i] = a[i] * x[i] + xp - a[i] * yp; xp, yp = x[i], out[i]
        x = out
    return 0.5 * (y + x)
