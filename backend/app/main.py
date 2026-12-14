"""API REST di RiffLab.

POST /jobs                       multipart: file=<audio>  oppure  form: url=<link>
GET  /jobs/{id}                  stato, stem, tempo, tonalità, effetti
GET  /jobs/{id}/files/{nome}     scarica uno stem (WAV PCM16) o un file di trascrizione
POST /jobs/{id}/transcribe       json: {"stem": "guitar_left", "tuning": "auto"}
GET  /jobs/{id}/transcriptions/{stem}
POST /jobs/{id}/mix              json: {"gains": {"drums": 1, "bass": 1}, "format": "mp3"}
"""
from __future__ import annotations

import os
import re
import shutil

from fastapi import Depends, FastAPI, File, Form, Header, HTTPException, UploadFile
from fastapi.responses import FileResponse
from pydantic import BaseModel

from . import pipeline
from .pipeline import STORE

API_KEY = os.environ.get("RIFFLAB_API_KEY", "")
ALLOW_URL = os.environ.get("RIFFLAB_ALLOW_URL", "1") == "1"
MAX_UPLOAD_MB = int(os.environ.get("RIFFLAB_MAX_UPLOAD_MB", "80"))
SAFE_NAME = re.compile(r"^[A-Za-z0-9_.\-]+$")

app = FastAPI(title="RiffLab", version="1.0")


def auth(x_api_key: str = Header(default="")) -> None:
    if API_KEY and x_api_key != API_KEY:
        raise HTTPException(401, "API key non valida")


def _job(job_id: str) -> pipeline.Job:
    job = STORE.get(job_id)
    if not job:
        raise HTTPException(404, "Job inesistente")
    return job


@app.get("/health")
def health():
    return {"ok": True, "url_enabled": ALLOW_URL}


@app.post("/jobs", dependencies=[Depends(auth)])
async def create_job(file: UploadFile | None = File(default=None), url: str | None = Form(default=None)):
    if not file and not url:
        raise HTTPException(400, "Serve un file audio o un link")
    if url and not ALLOW_URL:
        raise HTTPException(403, "Import da link disattivato su questo server")
    if url and not re.match(r"^https?://", url):
        raise HTTPException(400, "Link non valido")
    title = (file.filename.rsplit(".", 1)[0] if file and file.filename else "Brano")
    job = STORE.create(title)
    src = None
    if file:
        ext = (file.filename or "audio.mp3").rsplit(".", 1)[-1].lower()[:5]
        src = job.dir / f"source.{ext if SAFE_NAME.match(ext) else 'bin'}"
        size = 0
        with src.open("wb") as fh:
            while chunk := await file.read(1 << 20):
                size += len(chunk)
                if size > MAX_UPLOAD_MB << 20:
                    fh.close()
                    shutil.rmtree(job.dir, ignore_errors=True)
                    raise HTTPException(413, f"File oltre {MAX_UPLOAD_MB} MB")
                fh.write(chunk)
    STORE.sep_pool.submit(pipeline.process, job, src, url if not file else None)
    return {"job_id": job.id}


@app.get("/jobs/{job_id}", dependencies=[Depends(auth)])
def get_job(job_id: str):
    from dataclasses import asdict
    d = asdict(_job(job_id))
    # le trascrizioni complete si leggono dal loro endpoint: qui solo lo stato
    d["transcriptions"] = {k: {"status": v.get("status")} for k, v in d["transcriptions"].items()}
    return d


@app.get("/jobs/{job_id}/files/{name}", dependencies=[Depends(auth)])
def get_file(job_id: str, name: str):
    job = _job(job_id)
    if not SAFE_NAME.match(name):
        raise HTTPException(400, "Nome file non valido")
    for p in (job.dir / name, job.dir / "transcriptions" / name):
        if p.is_file():
            return FileResponse(p, filename=name)
    raise HTTPException(404, "File inesistente")


class TranscribeReq(BaseModel):
    stem: str = "guitar"
    tuning: str | None = "auto"     # auto | guitar | guitar_drop_d | guitar_7 | bass


@app.post("/jobs/{job_id}/transcribe", dependencies=[Depends(auth)])
def start_transcription(job_id: str, req: TranscribeReq):
    job = _job(job_id)
    if job.status != "done":
        raise HTTPException(409, "Separazione non ancora completata")
    if not any(s.name == req.stem for s in job.stems):
        raise HTTPException(404, "Stem inesistente")
    cur = job.transcriptions.get(req.stem)
    if cur and cur.get("status") == "running":
        return {"status": "running"}
    job.transcriptions[req.stem] = {"status": "running"}
    job.save()
    STORE.tr_pool.submit(pipeline.run_transcription, job, req.stem, req.tuning)
    return {"status": "running"}


@app.get("/jobs/{job_id}/transcriptions/{stem}", dependencies=[Depends(auth)])
def get_transcription(job_id: str, stem: str):
    job = _job(job_id)
    t = job.transcriptions.get(stem)
    if not t:
        raise HTTPException(404, "Trascrizione non richiesta")
    return t


class MixReq(BaseModel):
    gains: dict[str, float]
    format: str = "wav"


@app.post("/jobs/{job_id}/mix", dependencies=[Depends(auth)])
def mix(job_id: str, req: MixReq):
    job = _job(job_id)
    if job.status != "done":
        raise HTTPException(409, "Separazione non ancora completata")
    try:
        path = pipeline.mixdown(job, req.gains, "mp3" if req.format == "mp3" else "wav")
    except ValueError as e:
        raise HTTPException(400, str(e)) from e
    return {"file": path.name}
