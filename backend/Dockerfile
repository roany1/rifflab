FROM python:3.10-slim

RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg libsndfile1 \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /srv
# torch CPU (per GPU: usare l'immagine pytorch/pytorch con CUDA e togliere questa riga)
RUN pip install --no-cache-dir torch torchaudio --index-url https://download.pytorch.org/whl/cpu
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
# scarica in anticipo i pesi di htdemucs_6s (~80 MB) per non attendere al primo brano
RUN python -c "from demucs.pretrained import get_model; get_model('htdemucs_6s')"

COPY app ./app
ENV RIFFLAB_DATA=/data
VOLUME /data
EXPOSE 8000
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000"]
