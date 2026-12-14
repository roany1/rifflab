"""Da note MIDI a tablatura: scelta corda/tasto con programmazione dinamica (Viterbi),
quantizzazione sulla griglia dei beat, esportazione alphaTex (spartito + TAB) e TAB ASCII.
"""
from __future__ import annotations

import itertools
from dataclasses import dataclass, field

# Accordature: corda 1 = la più acuta (convenzione TAB e alphaTex)
TUNINGS = {
    "guitar": [64, 59, 55, 50, 45, 40],          # E4 B3 G3 D3 A2 E2
    "guitar_drop_d": [64, 59, 55, 50, 45, 38],
    "guitar_7": [64, 59, 55, 50, 45, 40, 35],
    "bass": [43, 38, 33, 28],                     # G2 D2 A1 E1
}
NOTE_NAMES = ["C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"]
MAX_FRET = 22
MAX_SPAN = 4  # estensione massima della mano (tasti), corde a vuoto escluse


@dataclass
class Note:
    pitch: int        # MIDI
    start: float      # secondi
    end: float
    velocity: float = 0.8


@dataclass
class Event:
    slot: int                     # posizione in sedicesimi dall'inizio
    pitches: list[int]
    length: int = 1               # durata in sedicesimi
    frets: list[tuple[int, int]] = field(default_factory=list)  # (corda, tasto)


def midi_name(p: int) -> str:
    return f"{NOTE_NAMES[p % 12]}{p // 12 - 1}"


# ---------------------------------------------------------------- quantizzazione
def quantize(notes: list[Note], beat_times: list[float], tempo: float,
             subdiv: int = 4, max_poly: int = 6) -> list[Event]:
    """Porta le note su una griglia a sedicesimi agganciata ai beat rilevati."""
    if not notes:
        return []
    import numpy as np
    beat = 60.0 / max(tempo, 1e-3)
    if len(beat_times) >= 2:
        bt = np.asarray(beat_times, dtype=float)
        # estende la griglia prima/dopo i beat rilevati
        pre = np.arange(bt[0] - beat, -beat, -beat)[::-1]
        post = np.arange(bt[-1] + beat, max(n.end for n in notes) + 2 * beat, beat)
        bt = np.concatenate([pre, bt, post])
    else:
        bt = np.arange(0.0, max(n.end for n in notes) + 2 * beat, beat)
    grid = []
    for a, b in zip(bt[:-1], bt[1:]):
        grid.extend(a + (b - a) * k / subdiv for k in range(subdiv))
    grid = np.asarray(grid)
    first = int(np.searchsorted(grid, 0.0))  # primo slot >= 0 s
    first -= first % (subdiv * 4)             # allinea all'inizio battuta

    def to_slot(t: float) -> int:
        i = int(np.argmin(np.abs(grid - t)))
        return max(i - first, 0)

    by_slot: dict[int, dict[int, int]] = {}
    for n in notes:
        s = to_slot(n.start)
        e = max(to_slot(n.end), s + 1)
        slot = by_slot.setdefault(s, {})
        slot[n.pitch] = max(slot.get(n.pitch, 0), e - s)

    events = []
    slots = sorted(by_slot)
    for i, s in enumerate(slots):
        pitches = sorted(by_slot[s], reverse=True)[:max_poly]
        nxt = slots[i + 1] if i + 1 < len(slots) else s + max(by_slot[s].values())
        length = max(1, min(nxt - s, max(by_slot[s].values())))
        events.append(Event(slot=s, pitches=sorted(pitches), length=length))
    return events


# ---------------------------------------------------------------- diteggiatura
def _candidates(pitches: list[int], tuning: list[int], limit: int = 40):
    """Tutte le assegnazioni corda/tasto suonabili per un accordo."""
    options = []
    for p in pitches:
        opts = [(s, p - open_) for s, open_ in enumerate(tuning, start=1)
                if 0 <= p - open_ <= MAX_FRET]
        if not opts:
            return []
        options.append(opts)
    result = []
    for combo in itertools.product(*options):
        strings = [c[0] for c in combo]
        if len(set(strings)) != len(strings):
            continue
        fretted = [f for _, f in combo if f > 0]
        if fretted and max(fretted) - min(fretted) > MAX_SPAN - 1:
            continue
        result.append(list(combo))
    result.sort(key=lambda c: _static_cost(c))
    return result[:limit]


def _position(combo) -> float:
    fretted = [f for _, f in combo if f > 0]
    return sum(fretted) / len(fretted) if fretted else 0.0


def _static_cost(combo) -> float:
    fretted = [f for _, f in combo if f > 0]
    span = (max(fretted) - min(fretted)) if fretted else 0
    high = sum(max(f - 12, 0) for f in fretted) * 0.15   # tasti acuti meno comodi
    return span * 0.5 + high + 0.05 * _position(combo)


def assign_frets(events: list[Event], tuning: list[int]) -> list[Event]:
    """Viterbi: minimizza spostamenti della mano + scomodità statica."""
    playable: list[Event] = []
    cands: list[list] = []
    for ev in events:
        # trasporta di ottava le note fuori estensione, poi scarta se ancora impossibile
        lo, hi = min(tuning), max(tuning) + MAX_FRET
        ev.pitches = sorted({p + 12 * ((lo - p + 11) // 12) if p < lo else
                             p - 12 * ((p - hi + 11) // 12) if p > hi else p
                             for p in ev.pitches})
        c = _candidates(ev.pitches, tuning)
        while not c and len(ev.pitches) > 1:          # accordo impossibile: togli la nota centrale
            ev.pitches.pop(len(ev.pitches) // 2)
            c = _candidates(ev.pitches, tuning)
        if c:
            playable.append(ev)
            cands.append(c)
    if not playable:
        return []

    INF = float("inf")
    cost = [[_static_cost(c) for c in cands[0]]]
    back: list[list[int]] = [[-1] * len(cands[0])]
    for i in range(1, len(playable)):
        row, brow = [], []
        for c in cands[i]:
            pos = _position(c)
            best, arg = INF, 0
            for j, pc in enumerate(cands[i - 1]):
                ppos = _position(pc)
                move = abs(pos - ppos) if pos and ppos else 0.0
                total = cost[-1][j] + move
                if total < best:
                    best, arg = total, j
            row.append(best + _static_cost(c))
            brow.append(arg)
        cost.append(row)
        back.append(brow)
    k = min(range(len(cost[-1])), key=lambda j: cost[-1][j])
    for i in range(len(playable) - 1, -1, -1):
        playable[i].frets = sorted(cands[i][k])
        k = back[i][k]
    return playable


# ---------------------------------------------------------------- esportazione
_DUR = [(16, "1", False), (12, "2", True), (8, "2", False), (6, "4", True),
        (4, "4", False), (3, "8", True), (2, "8", False), (1, "16", False)]


def _split_len(n: int):
    """Scompone n sedicesimi in durate rappresentabili (la prima è la nota, le altre pause)."""
    out = []
    while n > 0:
        for slots, d, dotted in _DUR:
            if slots <= n:
                out.append((slots, d, dotted))
                n -= slots
                break
    return out


def _bars(events: list[Event], bar_len: int = 16):
    """Distribuisce eventi e pause nelle battute: lista di battute di (tipo, evento, slots, dur, dotted)."""
    bars: list[list] = []
    cursor = 0
    timeline = []
    for ev in events:
        if ev.slot > cursor:
            timeline.append(("r", None, ev.slot - cursor))
        timeline.append(("n", ev, ev.length))
        cursor = ev.slot + ev.length
    cur: list = []
    pos = 0
    for kind, ev, length in timeline:
        first = True
        while length > 0:
            take = min(length, bar_len - pos)
            for i, (slots, d, dotted) in enumerate(_split_len(take)):
                # solo il primo frammento è la nota; il resto (sustain spezzato) diventa pausa
                k = "n" if (kind == "n" and first and i == 0) else "r"
                cur.append((k, ev if k == "n" else None, slots, d, dotted))
            first = False
            length -= take
            pos += take
            if pos == bar_len:
                bars.append(cur)
                cur, pos = [], 0
    if cur:
        for slots, d, dotted in _split_len(bar_len - pos):
            cur.append(("r", None, slots, d, dotted))
        bars.append(cur)
    return bars


def to_alphatex(events: list[Event], tuning: list[int], tempo: float,
                title: str = "RiffLab", track: str = "Chitarra", tabs: bool = True) -> str:
    tun = " ".join(midi_name(p) for p in tuning)
    staff = "{score tabs}" if tabs else "{score}"
    lines = [f'\\title "{title}"', f"\\tempo {int(round(tempo))}", ".",
             f'\\track "{track}"', f"\\staff {staff}"]
    if tabs:
        lines.append(f"\\tuning {tun}")
    body = []
    for bar in _bars(events):
        beats = []
        for kind, ev, _, d, dotted in bar:
            eff = "{d}" if dotted else ""
            if kind == "r" or ev is None:
                beats.append(f"r.{d}{eff}")
            else:
                # TAB: "tasto.corda"; solo pentagramma: nome nota (es. C4)
                notes = ([f"{f}.{s}" for s, f in ev.frets] if tabs
                         else [midi_name(p) for p in ev.pitches])
                if len(notes) == 1:
                    beats.append(f"{notes[0]}.{d}{eff}")
                else:
                    beats.append(f"({' '.join(notes)}).{d}{eff}")
        body.append(" ".join(beats))
    # ":4" esplicito: senza, un accordo "(...)" in apertura verrebbe letto come
    # continuazione di \tuning (verificato con alphaTab 1.9)
    lines.append(":4 " + " |\n".join(body) + " |")
    return "\n".join(lines)


def to_ascii(events: list[Event], tuning: list[int], bars_per_line: int = 4,
             cell: int = 3) -> str:
    names = [NOTE_NAMES[p % 12].lower() if i == 0 else NOTE_NAMES[p % 12]
             for i, p in enumerate(tuning)]
    n_str = len(tuning)
    if not events:
        return ""
    total = max(e.slot + e.length for e in events)
    total += (-total) % 16
    cols = [["-" * cell for _ in range(n_str)] for _ in range(total)]
    for ev in events:
        for s, f in ev.frets:
            cols[ev.slot][s - 1] = str(f).ljust(cell, "-")
    out = []
    step = 16 * bars_per_line
    for start in range(0, total, step):
        rows = []
        for s in range(n_str):
            row = names[s].ljust(2) + "|"
            for b in range(start, min(start + step, total), 16):
                row += "".join(cols[c][s] for c in range(b, b + 16)) + "|"
            rows.append(row)
        out.append("\n".join(rows))
    return "\n\n".join(out)
