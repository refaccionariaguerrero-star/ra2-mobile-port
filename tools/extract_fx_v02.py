"""
Extractor de efectos visuales (.shp de explosiones) y efectos de sonido reales
(decodificando IMA ADPCM desde el banco audio .bag/.idx de expandmo96.mix)
para la versión v0.2.0 del port Android.
"""

import os
import struct
import wave
from typing import List

from PIL import Image

from mix_reader import MixArchive, MixFileSystem
from asset_decoders import load_palette, decode_shp_frame

SOURCE_DIR = r"C:\Users\Hogar\Downloads\Ra2 MentalOmega330Mod"
PROJECT_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS_OUT = os.path.join(PROJECT_ROOT, "app", "src", "main", "assets", "ra2")

# Tablas estándar de decodificación IMA ADPCM
IMA_INDEX_TABLE = [
    -1, -1, -1, -1, 2, 4, 6, 8,
    -1, -1, -1, -1, 2, 4, 6, 8,
]
IMA_STEP_TABLE = [
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
    19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
    50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
    130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
    337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
    876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
    2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
    5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
    15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
]


def decode_ima_adpcm_mono(data: bytes, chunk_size: int = 512) -> bytes:
    """Decodifica audio mono IMA ADPCM en bloques de `chunk_size` a PCM 16-bit signed."""
    out = bytearray()
    pos = 0
    total = len(data)
    while pos + 4 <= total:
        block = data[pos : min(total, pos + chunk_size)]
        pos += chunk_size
        predictor, step_idx, _ = struct.unpack_from("<hBB", block, 0)
        step_idx = max(0, min(88, step_idx))
        out.extend(struct.pack("<h", predictor))

        for b in block[4:]:
            for nibble in (b & 0x0F, (b >> 4) & 0x0F):
                step = IMA_STEP_TABLE[step_idx]
                diff = step >> 3
                if nibble & 1:
                    diff += step >> 2
                if nibble & 2:
                    diff += step >> 1
                if nibble & 4:
                    diff += step
                if nibble & 8:
                    predictor -= diff
                else:
                    predictor += diff
                predictor = max(-32768, min(32767, predictor))
                step_idx = max(0, min(88, step_idx + IMA_INDEX_TABLE[nibble]))
                out.extend(struct.pack("<h", predictor))
    return bytes(out)


def extract_explosion_sheet(fs: MixFileSystem, shp_name: str, palette, out_path: str, frame_size: int = 64, max_frames: int = 12) -> None:
    shp_bytes = fs.read(shp_name)
    if not shp_bytes:
        print(f"  AVISO: no se encontró {shp_name}")
        return
    _, w, h, total_frames = struct.unpack_from("<HHHH", shp_bytes, 0)
    step = max(1, total_frames // max_frames)
    indices = list(range(0, total_frames, step))[:max_frames]

    sheet = Image.new("RGBA", (frame_size * len(indices), frame_size), (0, 0, 0, 0))
    for i, fidx in enumerate(indices):
        fr = decode_shp_frame(shp_bytes, fidx, palette)
        if fr is not None:
            fr_resized = fr.resize((frame_size, frame_size), Image.Resampling.BILINEAR)
            sheet.paste(fr_resized, (i * frame_size, 0))
    sheet.save(out_path)
    print(f"  + {os.path.basename(out_path)} ({len(indices)} frames de {shp_name})")


def main() -> None:
    fx_dir = os.path.join(ASSETS_OUT, "sprites", "fx")
    audio_dir = os.path.join(ASSETS_OUT, "audio")
    os.makedirs(fx_dir, exist_ok=True)
    os.makedirs(audio_dir, exist_ok=True)

    fs = MixFileSystem([
        os.path.join(SOURCE_DIR, "expandmo99.mix"),
        os.path.join(SOURCE_DIR, "expandmo96.mix"),
        os.path.join(SOURCE_DIR, "expandmo95.mix"),
    ])

    # 1. Explosiones reales (.shp -> spritesheet horizontal)
    print("[1/2] Extrayendo spritesheets de explosiones reales...")
    pal_raw = fs.read("unittem.pal")
    pal = load_palette(pal_raw)

    extract_explosion_sheet(fs, "EXP5.shp", pal, os.path.join(fx_dir, "exp_small.png"), frame_size=64, max_frames=10)
    extract_explosion_sheet(fs, "EXP04.shp", pal, os.path.join(fx_dir, "exp_large.png"), frame_size=96, max_frames=12)
    extract_explosion_sheet(fs, "BLUEXP.shp", pal, os.path.join(fx_dir, "exp_blue.png"), frame_size=64, max_frames=10)

    # 2. Sonidos de combate reales desde IDX + BAG en expandmo96.mix
    print("\n[2/2] Extrayendo efectos de sonido reales (.wav)...")
    arch96 = MixArchive(os.path.join(SOURCE_DIR, "expandmo96.mix"))
    idx_raw = arch96.read_id(0xAF77DA23)
    bag_off, _bag_sz = arch96.entries[0xB3E79157]

    wanted = {
        "iggigun": "sfx_gun.wav",
        "bguntwea": "sfx_cannon.wav",
        "itanylasr": "sfx_laser.wav",
        "gexplbigg": "sfx_explode.wav",
        "umoplace": "sfx_place.wav",
    }

    _, cnt = struct.unpack_from("<II", idx_raw, 4)
    with open(arch96.path, "rb") as bag_f:
        for i in range(cnt):
            nm = idx_raw[12 + i * 36 : 12 + i * 36 + 16].split(b"\x00", 1)[0].decode("latin1", errors="replace").lower()
            if nm not in wanted:
                continue
            off, sz, rate, flags, chunk = struct.unpack_from("<IIIII", idx_raw, 12 + i * 36 + 16)
            bag_f.seek(bag_off + off)
            raw_audio = bag_f.read(sz)
            pcm = decode_ima_adpcm_mono(raw_audio, chunk_size=chunk if chunk > 0 else 512)
            out_wav = os.path.join(audio_dir, wanted[nm])
            with wave.open(out_wav, "wb") as wf:
                wf.setnchannels(1)
                wf.setsampwidth(2)
                wf.setframerate(rate)
                wf.writeframes(pcm)
            print(f"  + {wanted[nm]} (desde {nm}, {rate} Hz, {len(pcm):,} bytes PCM)")

    print("\n¡Efectos v0.2.0 extraídos correctamente!")


if __name__ == "__main__":
    main()

