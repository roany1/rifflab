# RiffLab — by Roany Romano

Due app Android con la stessa interfaccia, installabili anche insieme:

| | **RiffLab** (standalone) | **RiffLab Server** |
|---|---|---|
| Dove gira la separazione | sul telefono (Demucs + Basic Pitch con ONNX Runtime) | sul tuo computer (server Python) |
| Serve un server | no | sì, sulla stessa rete o via Tailscale |
| Primo avvio | scarica una volta il modello (115 MB) | imposti l'indirizzo del server |
| Tempo per un brano di 4 min | qualche minuto, app aperta | da meno di un minuto (GPU) a qualche minuto (CPU) |
| Export | WAV | WAV e MP3 |

Entrambe: separano gli strumenti, **dividono le chitarre** (ritmica SX / solista al centro / ritmica DX),
**trascrivono spartito + TAB**, **stimano gli effetti** della chitarra e **salvano una base** con le tracce scelte.

```
 RiffLab standalone (tutto sul telefono)          RiffLab Server
 ───────────────────────────────────────          ─────────────────────────────────────
 MP3/link → MediaCodec/NewPipe → WAV 44.1k         telefono ──upload──▶ server Python
 → Demucs htdemucs_6s (ONNX, STFT in Kotlin)       ffmpeg → Demucs → split → effetti
 → split chitarre → tempo → effetti (Kotlin)       ◀── stem WAV, JSON, TAB
 → Basic Pitch (ONNX) → TAB / alphaTex / MIDI
                 mixer, loop A-B, spartito alphaTab, export: in comune
```

Il codice di calcolo è nel modulo `android/core` (Kotlin puro), lo stesso algoritmo del server
riscritto e verificato sugli stessi test (vedi sotto).

## Scarica le app

Ogni commit su `main` compila le due app con GitHub Actions e le pubblica nella
[Release "latest"](../../releases/tag/latest): `RiffLab.apk` (standalone) e `RiffLab-Server.apk`.
Sul telefono: scarica, apri, consenti "Installa app sconosciute". Gli APK sono per processori arm64
(tutti i telefoni degli ultimi anni).

Il modello Demucs convertito per il telefono è nella [Release "model-v1"](../../releases/tag/model-v1)
(lo produce il workflow `model.yml` da `backend/tools/export_demucs_onnx.py`); l'app lo scarica e ne
verifica il checksum SHA-256.

## Server (solo per RiffLab Server)

### 1. Avvia il server

**Docker (consigliato, qualsiasi sistema)**
```bash
cd backend
docker build -t rifflab .
docker run -p 8000:8000 -v rifflab-data:/data rifflab
```

**Mac (a casa)** — Python 3.11, ffmpeg da Homebrew:
```bash
brew install ffmpeg python@3.11
cd backend && python3.11 -m venv .venv && source .venv/bin/activate
pip install torch torchaudio && pip install -r requirements.txt
uvicorn app.main:app --host 0.0.0.0 --port 8000
```

**Windows (fuori casa)** — Python 3.10 (con 3.11 Basic Pitch installa TensorFlow completo):
```powershell
winget install Gyan.FFmpeg Python.Python.3.10
cd backend; py -3.10 -m venv .venv; .venv\Scripts\activate
pip install torch torchaudio --index-url https://download.pytorch.org/whl/cpu   # o la build CUDA
pip install -r requirements.txt
uvicorn app.main:app --host 0.0.0.0 --port 8000
```

Variabili utili: `RIFFLAB_DEVICE=cuda|cpu`, `RIFFLAB_SHIFTS=2` (qualità migliore, più lento),
`RIFFLAB_API_KEY=...` (obbligatoria se esponi il server su internet), `RIFFLAB_ALLOW_URL=0` (disattiva i link).

### 2. Compila le app

Apri `android/` con Android Studio (Ladybug o più recente, JDK 17), scegli la variante `standaloneDebug` o
`serverDebug` → *Run*. Nella versione Server, al primo avvio si apre la richiesta dell'indirizzo del server,
es. `http://192.168.1.20:8000` → *Prova*.

Da riga di comando: `cd android && ./gradlew assembleStandaloneDebug assembleServerDebug`,
oppure lascia fare a GitHub Actions (vedi sopra).

## Come si usa

1. **Scegli un file** o incolla un link (oppure *Condividi → RiffLab* da YouTube o da un file manager).
2. **Mixer**: volume, Mute, Solo per ogni stem; interruttore *Chitarre insieme / SX · Centro · DX*;
   preset *Base senza chitarre*, *Senza solista*, *Senza ritmica SX*; loop A-B per studiare un passaggio.
3. **Salva**: WAV generato sul telefono (rispetta volumi/mute/solo, anche solo il loop) oppure MP3 dal server.
   Finisce in `Musica/RiffLab`.
4. **Spartito**: scegli lo strumento (chitarra SX/centro/DX/tutte, basso, voce, piano) e l'accordatura
   (auto, standard, Drop D, 7 corde) → *Trascrivi*. Vista spartito+TAB, vista TAB testuale, export MIDI e TAB .txt.
5. **Effetti**: per ogni chitarra, gli effetti rilevati con parametri e affidabilità, più la catena suggerita
   (drive/ampli con gain, EQ ampli, delay con tempo e suddivisione ritmica, riverbero con decay e mix…).

## Cosa è stato verificato e con quali limiti

**App standalone (Kotlin + ONNX Runtime)** — test in `android/core/devtest/` e
`android/app/src/androidTestStandalone/`:

| Parte | Verifica | Risultato |
|---|---|---|
| Conversione Demucs → ONNX | ONNX contro PyTorch, pesi veri (workflow `model.yml`) | stessa uscita (errore ~1e-4 sugli spettri) |
| STFT/iSTFT in Kotlin | contro demucs (`_spec`/`_ispec`) | errore 4e-8 |
| Separatore Kotlin (segmenti 7,8 s, overlap 25%) | contro `demucs.apply.apply_model` | errore 9e-5 (≈3 LSB del WAV a 16 bit) |
| Post-elaborazione Basic Pitch | contro `basic_pitch.predict` sulle stesse uscite della rete | 51/51 note identiche |
| Effetti in Kotlin | gli stessi 10 casi di test del server | stessi risultati del server |
| Split chitarre in Kotlin | contro la versione Python | correlazione 0,999 |
| Tempo | contro librosa | stessa stima |
| TAB / alphaTex / MIDI | alphaTab 1.9 e pretty_midi | validi |
| **Pipeline completa su emulatore Android** | MP3 → download modello → Demucs → split → effetti → TAB | OK: 12 s di audio in 26 s, picco ~160 MB Java + ~160 MB nativi |

**Server Python** — test in `backend/tests/`:

| Parte | Test | Risultato |
|---|---|---|
| Delay | eco 375 ms, feedback 40% | 375 ms rilevati, "1/8 puntato" a 120 BPM |
| Riverbero | RT60 reali 2,0 / 1,0 / 1,5 s | stimati 1,79 / 0,97 / 1,51 s |
| Chorus | LFO 0,8 Hz e 1,5 Hz (anche con distorsione) | 0,80 e 1,51 Hz |
| Tremolo | 6 Hz | 6,01 Hz |
| Gain | clean / crunch / high-gain | classificati correttamente |
| Falsi positivi | suono secco, eco di un solista sopra la ritmica | nessuno |
| Split chitarre | due take L/R + solista al centro | ~85% del solista al centro, ~82% di ogni ritmica nel suo lato |
| API | upload → stem → split → effetti → trascrizione → MIDI → mix MP3 | OK (Demucs e Basic Pitch simulati) |

Limiti onesti:
- **Non provato su un telefono vero**, solo su emulatore x86_64. Sui telefoni ARM i tempi saranno diversi:
  l'emulatore impiegava ~3 s per segmento di 7,8 s.
- **Test fatti con audio sintetico.** Con il modello vero, il basso sintetico viene separato molto bene
  (SDR 18 dB); chitarra e batteria sintetiche finiscono in parte in "other", come prevedibile. La qualità
  su brani reali va giudicata a orecchio.
- **Link YouTube nell'app standalone** (NewPipeExtractor): non testato, perché scaricare da YouTube in CI
  non è affidabile né opportuno. YouTube cambia spesso: se smette di funzionare va aggiornata la versione
  di NewPipeExtractor. NewPipeExtractor è GPL-3.0: chi distribuisce l'APK standalone deve rispettarne la
  licenza. I Termini di YouTube vietano di scaricare contenuti senza autorizzazione: va usato solo per brani
  di cui hai i diritti.
- **Soglie degli effetti** tarate su chitarre sintetiche: vanno rifinite con brani di catena nota.
- **Phaser, flanger e wah non stimati**: la misura dava risultati sbagliati nei test.
- **Trascrizione** automatica: ottima base, ma va controllata a orecchio; bending e slide non sono in TAB.
- **Standalone**: export solo WAV (l'MP3 c'è solo nella versione Server); l'app va tenuta aperta durante
  l'elaborazione.

## Struttura

```
backend/app/separation.py    Demucs htdemucs_6s (drums, bass, vocals, guitar, piano, other)
backend/app/guitar_split.py  chitarre SX / centro / DX (coerenza di fase + panning)
backend/app/transcribe.py    Basic Pitch, tempo, tonalità, MIDI
backend/app/tab.py           quantizzazione, diteggiatura (Viterbi), alphaTex, TAB ASCII
backend/app/effects.py       stima effetti + catena suggerita
backend/app/main.py          API REST (FastAPI)
backend/tools/export_demucs_onnx.py   conversione Demucs → ONNX (STFT esclusa)
android/core/                Kotlin puro: STFT Demucs, separatore, effetti, split, Basic Pitch, TAB, MIDI
android/app/src/main/        UI Compose comune, mixer AudioTrack, export MediaStore, spartito alphaTab
android/app/src/standalone/  motore locale: MediaCodec, ONNX Runtime, download modello, NewPipeExtractor
android/app/src/server/      motore server: client REST
```

Librerie di terze parti: Demucs (MIT), Basic Pitch (Apache-2.0, modello in `app/src/standalone/assets`),
ONNX Runtime (MIT), NewPipeExtractor (GPL-3.0, solo standalone), alphaTab (MPL-2.0), font Bravura (SIL OFL),
yt-dlp (Unlicense, solo server).

Prossimi passi possibili: rallentare senza cambiare intonazione (time-stretch) nel mixer, bending/slide nella TAB,
classificatore per phaser/flanger/wah, export Guitar Pro.
