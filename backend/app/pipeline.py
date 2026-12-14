"""Orchestrazione di un job: sorgente -> WAV -> stem -> split chitarre -> analisi."""
from __future__ import annotations

import json
import os
import threading
import time
import traceback
import uuid
from concurrent.futures import ThreadPoolExecutor
from dataclasses import asdict, dataclass, field
from pathlib import Path

import librosa
import numpy as np

from . import audio_io, effects, guitar_split, separation, transcribe

DATA_DIR = Path(os.environ.get("RIFFLAB_DATA", "./data")).resolve()
DEVICE = os.environ.get("RIFFLAB_DEVICE", "auto")      # auto | cpu | cuda
SHIFTS = int(os.environ.get("RIFFLAB_SHIFTS", "1"))    # >1 = qualità migliore, più lento
MIN_SPLIT_WIDTH = 0.04                                 # sotto questa larghezza la chitarra è mono

LABELS = {
    "drums": "Batteria", "bass": "Basso", "vocals": "Voce", "guitar": "Chitarre (tutte)",
    "piano": "Piano / tastiere", "other": "Altro",
    "guitar_left": "Chitarra SX", "guitar_center": "Chitarra centro", "guitar_right": "Chitarra DX",
}


@dataclass
class Stem:
    name: str
    label: str
    file: str
    group: str               # "guitar" | "guitar_part" | "other"
    energy_share: float | None = None


@dataclass
class Job:
    id: str
    title: str
    status: str = "queued"   # queued | running | done | error
    stage: str = "In coda"
    progress: float = 0.0
    created: float = field(default_factory=time.time)
    duration_s: float = 0.0
    tempo: float | None = None
    key: str | None = None
    guitar_split: bool = False
    stems: list[Stem] = field(default_factory=list)
    effects: dict = field(default_factory=dict)
    transcriptions: dict = field(default_factory=dict)   # stem -> {"status", ...}
    error: str | None = None

    @property
    def dir(self) -> Path:
        return DATA_DIR / "jobs" / self.id

    def save(self) -> None:
        self.dir.mkdir(parents=True, exist_ok=True)
        tmp = self.dir / "job.json.tmp"
        tmp.write_text(json.dumps(asdict(self), ensure_ascii=False, indent=1))
        tmp.replace(self.dir / "job.json")


class JobStore:
    def __init__(self) -> None:
        self.jobs: dict[str, Job] = {}
        self.lock = threading.Lock()
        self.sep_pool = ThreadPoolExecutor(max_workers=1)   # Demucs: un brano alla volta
        self.tr_pool = ThreadPoolExecutor(max_workers=2)
        self._load()

    def _load(self) -> None:
        root = DATA_DIR / "jobs"
        for f in root.glob("*/job.json") if root.exists() else []:
            try:
                d = json.loads(f.read_text())
                d["stems"] = [Stem(**s) for s in d.get("stems", [])]
                job = Job(**d)
                if job.status in ("queued", "running"):
                    job.status, job.error = "error", "Server riavviato durante l'elaborazione"
                self.jobs[job.id] = job
            except Exception:
                continue

    def create(self, title: str) -> Job:
        job = Job(id=uuid.uuid4().hex[:12], title=title)
        with self.lock:
            self.jobs[job.id] = job
        job.save()
        return job

    def get(self, job_id: str) -> Job | None:
        return self.jobs.get(job_id)


STORE = JobStore()


def _set(job: Job, stage: str, progress: float) -> None:
    job.stage, job.progress = stage, progress
    job.save()


def process(job: Job, source: Path | None = None, url: str | None = None) -> None:
    try:
        job.status = "running"
        if url:
            _set(job, "Scarico l'audio dal link", 0.02)
            from .youtube import download_audio
            source, title = download_audio(url, job.dir)
            job.title = title
        _set(job, "Converto l'audio", 0.05)
        wav = audio_io.to_wav(source, job.dir / "mix.wav")
        mix, sr = audio_io.load(wav)
        job.duration_s = round(mix.shape[1] / sr, 2)

        _set(job, "Separo gli strumenti (Demucs 6 stem)", 0.08)
        stems = separation.separate(wav, job.dir, device=DEVICE, shifts=SHIFTS)
        for name in separation.STEMS_6:
            if name in stems:
                job.stems.append(Stem(name, LABELS[name], stems[name].name,
                                      "guitar" if name == "guitar" else "other"))

        _set(job, "Divido le chitarre per posizione stereo", 0.62)
        g_audio, _ = audio_io.load(stems["guitar"])
        width = guitar_split.stereo_width(g_audio)
        parts = {}
        if width >= MIN_SPLIT_WIDTH:
            parts = guitar_split.pan_split(g_audio, sr)
            shares = guitar_split.describe_parts(parts, g_audio)
            for name, audio in parts.items():
                if shares[name] < 0.03:          # parte quasi vuota: non la mostriamo
                    continue
                audio_io.save(job.dir / f"{name}.wav", audio, sr)
                job.stems.append(Stem(name, LABELS[name], f"{name}.wav", "guitar_part",
                                      round(shares[name], 3)))
            job.guitar_split = any(s.group == "guitar_part" for s in job.stems)

        _set(job, "Rilevo tempo e tonalità", 0.68)
        y = librosa.resample(mix.mean(axis=0), orig_sr=sr, target_sr=22050)
        job.tempo, beats = transcribe.tempo_and_beats(y, 22050)
        job.tempo = round(job.tempo, 1)
        np.save(job.dir / "beats.npy", np.asarray(beats))
        h_audio, _ = audio_io.load(stems["bass"]) if "bass" in stems else (mix, sr)
        job.key = transcribe.detect_key(
            librosa.resample((g_audio.mean(0) + h_audio.mean(0)), orig_sr=sr, target_sr=22050), 22050)

        targets = [("guitar", g_audio)] + [(k, v) for k, v in parts.items()
                                          if any(s.name == k for s in job.stems)]
        for i, (name, audio) in enumerate(targets):
            _set(job, f"Analizzo gli effetti: {LABELS[name]}", 0.70 + 0.28 * i / len(targets))
            job.effects[name] = effects.analyze(audio, sr, tempo=job.tempo, is_part=(name != "guitar"))

        job.status, job.stage, job.progress = "done", "Completato", 1.0
        job.save()
    except Exception as exc:  # noqa: BLE001
        job.status, job.error = "error", f"{type(exc).__name__}: {exc}"
        job.stage = "Errore"
        (job.dir / "error.log").write_text(traceback.format_exc())
        job.save()


def _auto_tuning(notes) -> str:
    """Accordatura dalla nota più grave suonata con regolarità."""
    if not notes:
        return "guitar"
    low = np.percentile([n.pitch for n in notes], 2)
    if low >= 40:
        return "guitar"
    if low >= 38:
        return "guitar_drop_d"
    return "guitar_7"


def run_transcription(job: Job, stem: str, tuning: str | None) -> None:
    entry = job.transcriptions[stem]
    try:
        wav = job.dir / f"{stem}.wav"
        out = job.dir / "transcriptions"
        out.mkdir(exist_ok=True)
        beats_f = job.dir / "beats.npy"
        beats = np.load(beats_f).tolist() if beats_f.exists() else None
        instrument = transcribe.instrument_of(stem)
        notes = transcribe.run_basic_pitch(wav, instrument)
        if instrument == "guitar" and tuning in (None, "auto"):
            tuning = _auto_tuning(notes)
        res = transcribe.transcribe(wav, stem, out, tuning=tuning, title=job.title,
                                    tempo=job.tempo, beats=beats, notes=notes)
        entry.update(res)
        entry["status"] = "done"
    except Exception as exc:  # noqa: BLE001
        entry["status"], entry["error"] = "error", f"{type(exc).__name__}: {exc}"
        (job.dir / f"error_transcribe_{stem}.log").write_text(traceback.format_exc())
    job.save()


def mixdown(job: Job, gains: dict[str, float], fmt: str = "wav") -> Path:
    """Mix lato server delle tracce scelte (alternativa all'export sul telefono)."""
    acc = None
    sr = audio_io.SR
    for s in job.stems:
        g = float(gains.get(s.name, 0.0))
        if g <= 0:
            continue
        a, sr = audio_io.load(job.dir / s.file)
        acc = a * g if acc is None else acc[:, : a.shape[1]] + a[:, : acc.shape[1]] * g
    if acc is None:
        raise ValueError("Nessuna traccia selezionata")
    name = "mix_" + uuid.uuid4().hex[:6]
    wav = audio_io.save(job.dir / f"{name}.wav", acc, sr)
    if fmt == "mp3":
        import subprocess
        mp3 = job.dir / f"{name}.mp3"
        subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-i", str(wav), "-b:a", "256k",
                        str(mp3)], check=True)
        wav.unlink()
        return mp3
    return wav
