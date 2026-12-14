# RiffLab — server

API usata dall'app Android. Vedi il README principale per installazione e limiti.

```bash
uvicorn app.main:app --host 0.0.0.0 --port 8000
```

Test (non richiedono Demucs/Basic Pitch, usano chitarre sintetiche):

```bash
python tests/test_effects.py   # rilevamento effetti su catene note
python tests/test_tab.py       # diteggiatura e alphaTex
python tests/test_api.py       # flusso completo dell'API con modelli simulati
```
