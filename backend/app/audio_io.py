"""Utility audio: caricamento/salvataggio WAV coerenti (44.1 kHz, stereo, PCM16)."""
from __future__ import annotations

import subprocess
from pathlib import Path

import numpy as np
import soundfile as sf

SR = 44100


def to_wav(src: Path, dst: Path, sr: int = SR) -> Path:
    """Converte qualsiasi formato (mp3, m4a, webm, ...) in WAV stereo 44.1 kHz con ffmpeg."""
    dst.parent.mkdir(parents=True, exist_ok=True)
    cmd = ["ffmpeg", "-y", "-loglevel", "error", "-i", str(src),
           "-ac", "2", "-ar", str(sr), "-c:a", "pcm_s16le", str(dst)]
    subprocess.run(cmd, check=True)
    return dst


def load(path: Path) -> tuple[np.ndarray, int]:
    """Ritorna (audio[channels, samples] float32, sr). Sempre 2 canali."""
    data, sr = sf.read(str(path), always_2d=True, dtype="float32")
    data = data.T
    if data.shape[0] == 1:
        data = np.vstack([data, data])
    return data[:2], sr


def save(path: Path, audio: np.ndarray, sr: int = SR) -> Path:
    """Salva audio[channels, samples] come WAV PCM16 (formato letto dal mixer Android)."""
    path.parent.mkdir(parents=True, exist_ok=True)
    peak = float(np.max(np.abs(audio))) if audio.size else 0.0
    if peak > 1.0:
        audio = audio / peak
    sf.write(str(path), audio.T, sr, subtype="PCM_16")
    return path


def mono(audio: np.ndarray) -> np.ndarray:
    return audio.mean(axis=0) if audio.ndim == 2 else audio
