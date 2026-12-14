"""Separazione strumenti con Demucs htdemucs_6s (drums, bass, vocals, guitar, piano, other).

htdemucs_6s è l'unico modello Demucs ufficiale con uno stem 'guitar' dedicato.
Su CPU un brano di 4 minuti richiede qualche minuto; con GPU CUDA ~20-40 s.
"""
from __future__ import annotations

import shutil
import subprocess
import sys
from pathlib import Path

STEMS_6 = ["drums", "bass", "vocals", "guitar", "piano", "other"]
MODEL = "htdemucs_6s"


def separate(wav: Path, out_dir: Path, device: str = "auto", shifts: int = 1) -> dict[str, Path]:
    """Lancia Demucs come sottoprocesso (isola la memoria di torch dal server)."""
    tmp = out_dir / "_demucs"
    # niente --float32: gli stem devono essere PCM 16 bit (formato letto dal mixer Android)
    cmd = [sys.executable, "-m", "demucs", "-n", MODEL, "-o", str(tmp),
           "--shifts", str(shifts), "--clip-mode", "rescale"]
    if device != "auto":
        cmd += ["-d", device]
    cmd.append(str(wav))
    subprocess.run(cmd, check=True)

    produced = tmp / MODEL / wav.stem
    result: dict[str, Path] = {}
    for name in STEMS_6:
        src = produced / f"{name}.wav"
        if src.exists():
            dst = out_dir / f"{name}.wav"
            shutil.move(str(src), dst)
            result[name] = dst
    shutil.rmtree(tmp, ignore_errors=True)
    return result
