import sys, time
sys.path.insert(0, "."); sys.path.insert(0, "tests")
import numpy as np
from synth import *
from app.effects import analyze

base, _ = riff(); base = cab(base)
sus, _ = riff(sustain=True); sus = cab(sus)
cases = {
  "clean dry": st(base),
  "high gain": st(cab(dist(riff()[0], 40))),
  "crunch": st(cab(dist(riff()[0], 5))),
  "hi-gain+delay+rev": reverb(delay(cab(dist(riff()[0], 40)), 450, 0.3, 0.3), 1.5, 0.3),
  "delay 375ms fb40": st(delay(base)),
  "reverb 2s": reverb(base),
  "chorus 0.8Hz": st(chorus(sus)),
  "tremolo 6Hz": st(tremolo(sus)),
  "chorus 1.5Hz hi-gain": st(chorus(cab(dist(riff(sustain=True)[0],30)),1.5)),
  "phaser-like 0.5Hz": st(phaser(sus)),
}
for name, a in cases.items():
    t=time.time(); r = analyze(a.astype(np.float32)*0.7, SR, tempo=120)
    det = [f"{e['effect']}({e.get('label')}) c={e['confidence']} {e['params'] if e['effect'] in ('delay','riverbero','chorus','tremolo','phaser/flanger','vibrato') else ''}" for e in r["effects"] if e.get("detected") and e["effect"] not in ("immagine stereo","EQ / timbro")]
    d = next(e for e in r["effects"] if e["effect"]=="distorsione")
    print(f"== {name} [{time.time()-t:.1f}s] gain={d['params']}")
    for x in det: print("   ", x)
