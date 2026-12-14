"""Trascrizione: Basic Pitch (Spotify, polifonico) -> note -> griglia di beat -> TAB/spartito/MIDI."""
from __future__ import annotations

from pathlib import Path

import librosa
import numpy as np

from . import tab as T

# range in Hz per strumento (limita gli errori d'ottava di Basic Pitch)
RANGES = {
    "guitar": (70.0, 1400.0),
    "bass": (30.0, 400.0),
    "piano": (27.5, 4200.0),
    "vocals": (80.0, 1100.0),
    "other": (40.0, 4000.0),
}

KRUMHANSL_MAJ = np.array([6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88])
KRUMHANSL_MIN = np.array([6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17])


def instrument_of(stem: str) -> str:
    return "guitar" if stem.startswith("guitar") else stem


def tempo_and_beats(y: np.ndarray, sr: int) -> tuple[float, list[float]]:
    tempo, beats = librosa.beat.beat_track(y=y, sr=sr, units="time")
    tempo = float(np.atleast_1d(tempo)[0])
    return (tempo if tempo > 0 else 120.0), [float(b) for b in beats]


def detect_key(y: np.ndarray, sr: int) -> str:
    chroma = librosa.feature.chroma_cqt(y=y, sr=sr).mean(axis=1)
    best, name = -2.0, "C"
    for i in range(12):
        for prof, mode in ((KRUMHANSL_MAJ, ""), (KRUMHANSL_MIN, "m")):
            r = float(np.corrcoef(np.roll(prof, i), chroma)[0, 1])
            if r > best:
                best, name = r, f"{T.NOTE_NAMES[i]}{mode}"
    return name


def run_basic_pitch(wav: Path, instrument: str) -> list[T.Note]:
    from basic_pitch.inference import predict  # import pesante: solo quando serve
    fmin, fmax = RANGES.get(instrument, RANGES["other"])
    _, _, note_events = predict(
        str(wav),
        onset_threshold=0.5,
        frame_threshold=0.3,
        minimum_note_length=70,   # ms: filtra i "ghost" brevissimi
        minimum_frequency=fmin,
        maximum_frequency=fmax,
        melodia_trick=True,
    )
    notes = [T.Note(pitch=int(p), start=float(s), end=float(e), velocity=float(a))
             for s, e, p, a, *_ in note_events]
    # scarta note molto deboli (spesso bleed di altri strumenti rimasto nello stem)
    if notes:
        thr = np.percentile([n.velocity for n in notes], 15)
        notes = [n for n in notes if n.velocity >= thr * 0.8]
    return sorted(notes, key=lambda n: (n.start, n.pitch))


def write_midi(notes: list[T.Note], tempo: float, path: Path, program: int = 29) -> Path:
    import pretty_midi
    pm = pretty_midi.PrettyMIDI(initial_tempo=tempo)
    inst = pretty_midi.Instrument(program=program)  # 29 = Overdriven Guitar (GM, base 0)
    for n in notes:
        inst.notes.append(pretty_midi.Note(velocity=int(np.clip(n.velocity * 127, 20, 127)),
                                           pitch=n.pitch, start=n.start, end=n.end))
    pm.instruments.append(inst)
    pm.write(str(path))
    return path


GM_PROGRAM = {"guitar": 29, "bass": 33, "piano": 0, "vocals": 52, "other": 48}


def transcribe(stem_wav: Path, stem: str, out_dir: Path, tuning: str | None = None,
               title: str = "RiffLab", tempo: float | None = None,
               beats: list[float] | None = None, notes: list[T.Note] | None = None) -> dict:
    instrument = instrument_of(stem)
    if notes is None:
        notes = run_basic_pitch(stem_wav, instrument)
    if tempo is None or beats is None:
        y, sr = librosa.load(str(stem_wav), sr=22050, mono=True)
        tempo, beats = tempo_and_beats(y, sr)

    midi_path = write_midi(notes, tempo, out_dir / f"{stem}.mid", GM_PROGRAM.get(instrument, 48))
    has_tab = instrument in ("guitar", "bass")
    tuning_key = tuning or ("bass" if instrument == "bass" else "guitar")
    tun = T.TUNINGS.get(tuning_key, T.TUNINGS["guitar"])

    events = T.quantize(notes, beats, tempo)
    if has_tab:
        events = T.assign_frets(events, tun)
        ascii_tab = T.to_ascii(events, tun)
    else:
        ascii_tab = ""
    label = {"guitar_left": "Chitarra SX", "guitar_center": "Chitarra centro",
             "guitar_right": "Chitarra DX", "guitar": "Chitarre"}.get(stem, stem.capitalize())
    alphatex = T.to_alphatex(events, tun, tempo, title=title, track=label, tabs=has_tab)

    (out_dir / f"{stem}.alphatex").write_text(alphatex)
    (out_dir / f"{stem}.tab.txt").write_text(ascii_tab)
    return {
        "stem": stem,
        "instrument": instrument,
        "tempo": round(tempo, 1),
        "tuning": [T.midi_name(p) for p in tun] if has_tab else None,
        "n_notes": len(notes),
        "alphatex": alphatex,
        "ascii_tab": ascii_tab,
        "midi_file": midi_path.name,
    }
