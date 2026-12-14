"""Scaricamento audio da link (YouTube e altri siti supportati da yt-dlp).

Nota legale: i Termini di servizio di YouTube vietano di scaricare contenuti senza
autorizzazione. Usare solo con brani di cui si hanno i diritti (proprie registrazioni,
licenze Creative Commons, materiale autorizzato). La funzione si può disattivare
con RIFFLAB_ALLOW_URL=0.
"""
from __future__ import annotations

import os
from pathlib import Path

MAX_SECONDS = int(os.environ.get("RIFFLAB_MAX_SECONDS", "900"))


def download_audio(url: str, out_dir: Path) -> tuple[Path, str]:
    import yt_dlp

    out_dir.mkdir(parents=True, exist_ok=True)
    opts = {
        "format": "bestaudio/best",
        "outtmpl": str(out_dir / "source.%(ext)s"),
        "noplaylist": True,
        "quiet": True,
        "no_warnings": True,
        "match_filter": yt_dlp.utils.match_filter_func(f"duration <= {MAX_SECONDS}"),
    }
    with yt_dlp.YoutubeDL(opts) as ydl:
        info = ydl.extract_info(url, download=True)
        if info is None:
            raise ValueError("Link non valido o brano troppo lungo")
        path = Path(ydl.prepare_filename(info))
    return path, info.get("title") or "Brano"
