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

Verificato in questo ambiente (test in `backend/tests/`):

| Parte | Test | Risultato |
|---|---|---|
| Delay | eco 375 ms, feedback 40% | 375 ms rilevati, "1/8 puntato" a 120 BPM |
| Riverbero | RT60 reali 2,0 / 1,0 / 1,5 s | stimati 1,79 / 0,97 / 1,51 s |
| Chorus | LFO 0,8 Hz e 1,5 Hz (anche con distorsione) | 0,80 e 1,51 Hz |
| Tremolo | 6 Hz | 6,01 Hz |
| Gain | clean / crunch / high-gain | classificati correttamente |
| Falsi positivi | suono secco, eco di un solista sopra la ritmica | nessuno |
| Split chitarre | due take reali L/R + solista al centro | ~85% del solista al centro, ~82% di ogni ritmica nel suo lato, ricostruzione esatta |
| Spartito | 6 corde, Drop D, 7 corde, basso, solo pentagramma | letti da alphaTab 1.9 senza errori, battute tutte complete; rendering controllato in Chrome |
| API | upload → stem → split → effetti → trascrizione → MIDI → mix MP3 | end-to-end OK (Demucs e Basic Pitch simulati) |

Limiti onesti:
- **Demucs e Basic Pitch non sono stati eseguiti qui** (torch non installabile in questo ambiente): i test
  usano stem sintetici. Le chiamate sono state controllate sul codice sorgente di demucs 4.0.1 e basic-pitch 0.4.0.
- **L'app Android non è stata compilata qui** (Maven Central non raggiungibile da questo ambiente): il codice è
  stato rivisto a mano; al primo build in Android Studio potrebbe servire qualche ritocco minore.
- **Le soglie degli effetti** sono tarate su chitarre sintetiche: vanno rifinite con brani veri di cui conosci la
  catena (`python tests/test_effects.py` è la base per farlo).
- **Phaser, flanger e wah non vengono stimati**: la misura sul centroide spettrale dava risultati sbagliati nei
  test, quindi è stata tolta invece di mostrare numeri inventati. Il passo successivo è un classificatore addestrato
  (es. dataset IDMT-SMT-Audio-Effects).
- **Lo split SX/centro/DX** funziona quando le ritmiche sono aperte ai lati (caso tipico rock/metal); con una sola
  chitarra mono al centro lo split non viene proposto. Le basse frequenze di due take molto simili restano in parte
  al centro.
- **La trascrizione** è automatica: ottima base, ma ritmi e diteggiature vanno controllati a orecchio.
  Bending, slide e hammer-on non sono ancora scritti in TAB.
- **Link YouTube**: i Termini di servizio di YouTube vietano di scaricare contenuti senza autorizzazione.
  Usa la funzione solo per brani di cui hai i diritti; si può disattivare con `RIFFLAB_ALLOW_URL=0`.

## Struttura

```
backend/app/separation.py    Demucs htdemucs_6s (drums, bass, vocals, guitar, piano, other)
backend/app/guitar_split.py  chitarre SX / centro / DX (coerenza di fase + panning)
backend/app/transcribe.py    Basic Pitch, tempo, tonalità, MIDI
backend/app/tab.py           quantizzazione, diteggiatura (Viterbi), alphaTex, TAB ASCII
backend/app/effects.py       stima effetti + catena suggerita
backend/app/main.py          API REST (FastAPI)
android/…/audio/             lettore WAV in streaming, mixer AudioTrack, export MediaStore
android/…/ui/                Compose: home, elaborazione, mixer, spartito (alphaTab), effetti
```

Librerie di terze parti: Demucs (MIT), Basic Pitch (Apache-2.0), alphaTab (MPL-2.0, inclusa in
`android/app/src/main/assets/alphatab`), font Bravura (SIL OFL), yt-dlp (Unlicense).

Prossimi passi possibili: rallentare senza cambiare intonazione (time-stretch) nel mixer, bending/slide nella TAB,
classificatore per phaser/flanger/wah, export Guitar Pro.
