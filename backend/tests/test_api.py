"""Test end-to-end dell'API con Demucs e Basic Pitch simulati (stem sintetici)."""
import os, sys, time, tempfile
sys.path.insert(0, "."); sys.path.insert(0, "tests")
os.environ["RIFFLAB_DATA"] = tempfile.mkdtemp()
import numpy as np, soundfile as sf
from synth import riff, dist, cab, delay, ks, SR
from app import separation, transcribe, audio_io, tab as T

def fake_separate(wav, out_dir, device="auto", shifts=1):
    r1, notes = riff()
    rhythm_L = cab(dist(r1, 30)); rhythm_R = cab(dist(riff(seed=1)[0], 30)) * 0.95   # seconda take, suonata di nuovo
    lead = np.zeros_like(r1)
    for i, f in enumerate([330, 392, 440, 494, 587, 659]):
        n = ks(f, 1.2, seed=50 + i); a = int((4 + i * 1.5) * SR); lead[a:a + len(n)] += n
    lead = delay(cab(dist(lead / np.abs(lead).max(), 8)), 375, 0.35, 0.3)
    guitar = np.vstack([0.9 * rhythm_L + 0.4 * lead, 0.9 * rhythm_R + 0.4 * lead])
    out = {}
    for name, a in {"guitar": guitar, "drums": np.random.default_rng(0).standard_normal((2, len(r1))) * 0.05,
                    "bass": np.vstack([np.sin(2*np.pi*55*np.arange(len(r1))/SR)]*2)*0.3,
                    "vocals": np.zeros((2, len(r1))), "piano": np.zeros((2, len(r1))), "other": np.zeros((2, len(r1)))}.items():
        out[name] = audio_io.save(out_dir / f"{name}.wav", a.astype(np.float32) * 0.7)
    return out
separation.separate = fake_separate
def fake_bp(wav, instrument):
    _, notes = riff()
    return [T.Note(int(round(69 + 12 * np.log2(f / 440))), s, e) for s, e, f in notes]
transcribe.run_basic_pitch = fake_bp

from fastapi.testclient import TestClient
from app.main import app
c = TestClient(app)
src = os.path.join(os.environ["RIFFLAB_DATA"], "song.wav"); sf.write(src, np.zeros((SR * 2, 2)), SR)
r = c.post("/jobs", files={"file": ("Il mio brano.wav", open(src, "rb"), "audio/wav")}); print(r.json())
jid = r.json()["job_id"]
while True:
    j = c.get(f"/jobs/{jid}").json()
    if j["status"] in ("done", "error"): break
    time.sleep(0.5)
print("status", j["status"], j["error"], "tempo", j["tempo"], "key", j["key"], "split", j["guitar_split"])
for s in j["stems"]: print("  stem", s["name"], s["group"], s["energy_share"])
for name, e in j["effects"].items():
    print(" EFFETTI", name, [f"{x['effect']}:{x.get('label')}" for x in e["effects"] if x.get("detected")])
    print("   catena:", [f"{x['blocco']} ({x['impostazioni']})" for x in e["chain"]])
r = c.post(f"/jobs/{jid}/transcribe", json={"stem": "guitar_left", "tuning": "auto"}); print(r.json())
while (t := c.get(f"/jobs/{jid}/transcriptions/guitar_left").json())["status"] == "running": time.sleep(0.3)
print("trascrizione", t["status"], t.get("error"), t.get("tuning"), t.get("n_notes"), t.get("midi_file"))
print(t["ascii_tab"][:400])
r = c.get(f"/jobs/{jid}/files/{t['midi_file']}"); print("midi bytes", len(r.content))
r = c.post(f"/jobs/{jid}/mix", json={"gains": {"drums": 1, "bass": 1, "guitar_right": 1}, "format": "mp3"}); print(r.json())
print("mix bytes", len(c.get(f"/jobs/{jid}/files/{r.json()['file']}").content))
print("traversal", c.get(f"/jobs/{jid}/files/..%2Fjob.json").status_code)
