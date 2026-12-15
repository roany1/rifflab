"""Esporta Demucs htdemucs_6s in ONNX per l'app Android "standalone".

ONNX non gestisce bene STFT/iSTFT complesse, quindi le teniamo FUORI dal modello
(le rifà il telefono in Kotlin, con le stesse identiche convenzioni di demucs):

    ingressi:  mix  [1, 2, 343980]          audio 44.1 kHz, segmento di 7.8 s
               mag  [1, 4, 2048, 336]       STFT del mix (reale/immaginario per canale)
    uscite:    spec [1, 6, 4, 2048, 336]    spettrogrammi complessi delle 6 sorgenti
               wave [1, 6, 2, 343980]       ramo temporale delle 6 sorgenti
    sorgente_k = wave_k + iSTFT(spec_k)

Uso:
    python export_demucs_onnx.py --out htdemucs_6s.onnx            # pesi veri (scarica ~80 MB)
    python export_demucs_onnx.py --random --out test.onnx          # pesi casuali, solo per test
"""
from __future__ import annotations

import argparse
import json
import math
from fractions import Fraction

import numpy as np
import torch
from torch.nn import functional as F


class Core(torch.nn.Module):
    """HTDemucs.forward senza _spec/_magnitude all'inizio e senza _mask/_ispec alla fine."""

    def __init__(self, m):
        super().__init__()
        self.m = m

    def forward(self, mix, mag):
        m = self.m
        x = mag
        B, C, Fq, T = x.shape
        mean = x.mean(dim=(1, 2, 3), keepdim=True)
        std = x.std(dim=(1, 2, 3), keepdim=True)
        x = (x - mean) / (1e-5 + std)
        xt = mix
        meant = xt.mean(dim=(1, 2), keepdim=True)
        stdt = xt.std(dim=(1, 2), keepdim=True)
        xt = (xt - meant) / (1e-5 + stdt)

        saved, saved_t, lengths, lengths_t = [], [], [], []
        for idx, encode in enumerate(m.encoder):
            lengths.append(x.shape[-1])
            inject = None
            if idx < len(m.tencoder):
                lengths_t.append(xt.shape[-1])
                tenc = m.tencoder[idx]
                xt = tenc(xt)
                if not tenc.empty:
                    saved_t.append(xt)
                else:
                    inject = xt
            x = encode(x, inject)
            if idx == 0 and m.freq_emb is not None:
                frs = torch.arange(x.shape[-2], device=x.device)
                emb = m.freq_emb(frs).t()[None, :, :, None].expand_as(x)
                x = x + m.freq_emb_scale * emb
            saved.append(x)
        if m.crosstransformer:
            if m.bottom_channels:
                b, c, f, t = x.shape
                x = x.reshape(b, c, f * t)
                x = m.channel_upsampler(x)
                x = x.reshape(b, -1, f, t)
                xt = m.channel_upsampler_t(xt)
            x, xt = m.crosstransformer(x, xt)
            if m.bottom_channels:
                b, c, f, t = x.shape
                x = x.reshape(b, c, f * t)
                x = m.channel_downsampler(x)
                x = x.reshape(b, -1, f, t)
                xt = m.channel_downsampler_t(xt)
        for idx, decode in enumerate(m.decoder):
            skip = saved.pop(-1)
            x, pre = decode(x, skip, lengths.pop(-1))
            offset = m.depth - len(m.tdecoder)
            if idx >= offset:
                tdec = m.tdecoder[idx - offset]
                length_t = lengths_t.pop(-1)
                if tdec.empty:
                    pre = pre[:, :, 0]
                    xt, _ = tdec(pre, None, length_t)
                else:
                    skip = saved_t.pop(-1)
                    xt, _ = tdec(xt, skip, length_t)
        S = len(m.sources)
        x = x.view(B, S, -1, Fq, T)
        x = x * std[:, None] + mean[:, None]
        xt = xt.view(B, S, -1, mix.shape[-1])
        xt = xt * stdt[:, None] + meant[:, None]
        return x, xt


def load(random: bool):
    if random:
        from demucs.htdemucs import HTDemucs
        m = HTDemucs(sources=["drums", "bass", "other", "vocals", "guitar", "piano"],
                     segment=Fraction(39, 5))
    else:
        from demucs.pretrained import get_model
        bag = get_model("htdemucs_6s")
        m = bag.models[0] if hasattr(bag, "models") else bag
    m.eval()
    return m


def full_reference(m, mix):
    """Uscita completa di demucs per confronto (stesso segmento)."""
    with torch.no_grad():
        return m(mix)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="htdemucs_6s.onnx")
    ap.add_argument("--random", action="store_true")
    ap.add_argument("--opset", type=int, default=17)
    args = ap.parse_args()
    torch.manual_seed(0)

    m = load(args.random)
    L = int(m.segment * m.samplerate)
    print("sorgenti:", m.sources, "segmento:", L, "campioni,", m.samplerate, "Hz")
    mix = torch.randn(1, 2, L) * 0.1
    z = m._spec(mix)
    mag = m._magnitude(z)
    print("mag:", tuple(mag.shape))

    core = Core(m).eval()
    with torch.no_grad():
        spec, wave = core(mix, mag)
        # ricostruzione come farà il telefono
        zout = m._mask(z, spec)
        rec = wave + m._ispec(zout, L)
        ref = full_reference(m, mix)
    err = (rec - ref).abs().max().item()
    print("wrapper vs demucs, errore max:", err)
    assert err < 1e-4, err

    torch.onnx.export(core, (mix, mag), args.out, opset_version=args.opset,
                      input_names=["mix", "mag"], output_names=["spec", "wave"],
                      do_constant_folding=True, dynamo=False)

    import onnxruntime as ort
    sess = ort.InferenceSession(args.out, providers=["CPUExecutionProvider"])
    o_spec, o_wave = sess.run(None, {"mix": mix.numpy(), "mag": mag.numpy()})
    e1 = float(np.abs(o_spec - spec.numpy()).max())
    e2 = float(np.abs(o_wave - wave.numpy()).max())
    print("ONNX vs torch, errore max spec/wave:", e1, e2)
    assert e1 < 1e-2 and e2 < 1e-3, (e1, e2)

    meta = {"sources": list(m.sources), "samplerate": m.samplerate, "segment_samples": L,
            "nfft": m.nfft, "hop": m.hop_length, "frames": int(mag.shape[-1]),
            "bins": int(mag.shape[-2]), "random_weights": args.random}
    with open(args.out.replace(".onnx", ".json"), "w") as fh:
        json.dump(meta, fh, indent=1)
    print(json.dumps(meta))

    # file di riferimento per i test Kotlin della STFT (stessa convenzione di demucs)
    np.savez(args.out.replace(".onnx", "_stft_ref.npz"),
             mix=mix.numpy()[0], mag=mag.numpy()[0],
             spec0=spec.numpy()[0, 0], ispec0=m._ispec(m._mask(z, spec), L).numpy()[0, 0])


if __name__ == "__main__":
    main()
