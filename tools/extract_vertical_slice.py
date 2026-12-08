"""
Extractor ampliado v0.4.0 de Red Alert 2 / Mental Omega para el port nativo de Android.

Extrae en modo SOLO LECTURA desde C:\\Users\\Hogar\\Downloads\\Ra2 MentalOmega330Mod:
- Edificios (.shp con selección automática del primer frame opaco) + cameos (.pcx)
- Infantería animada (.shp -> spritesheet 8 direcciones x 4 frames: idle + 3 de caminata)
- Vehículos 3D voxel (.vxl -> spritesheet de 16 direcciones para giros suaves)
- Menú principal y game_data.json
"""

import json
import os
import shutil
import struct
from typing import Dict, Any, Optional

from PIL import Image

from mix_reader import MixFileSystem
from asset_decoders import load_palette, decode_shp_frame, decode_pcx, render_vxl_directions


SOURCE_DIR = r"C:\Users\Hogar\Downloads\Ra2 MentalOmega330Mod"
PROJECT_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS_OUT = os.path.join(PROJECT_ROOT, "app", "src", "main", "assets", "ra2")

FACTION_COLORS = {
    "allies": (50, 120, 255),
    "soviet": (235, 45, 45),
}

BUILDINGS_SPEC = [
    # (id_rules, rol, faccion, shp_file, cameo_pcx, footprint_cells, weapon_damage, weapon_range)
    ("GAAIRC",   "hq",       "allies", "GGAIRF.shp",   "heliicon.pcx", 3, 0,   0.0),
    ("GAROD",    "power",    "allies", "GGPOWR_B.shp", "lrodicon.pcx", 2, 0,   0.0),
    ("FABARR",   "barracks", "allies", "FGBARR.shp",   "fbaricon.pcx", 2, 0,   0.0),
    ("FAREFN",   "refinery", "allies", "FGREFN.shp",   "freficon.pcx", 3, 0,   0.0),
    ("FAWEAP",   "factory",  "allies", "FGWEAP.shp",   "fwepicon.pcx", 3, 0,   0.0),
    ("GAGUN",    "defense",  "allies", "FGSONI.shp",   "gunticon.pcx", 1, 35,  5.5),
    ("GASONIC",  "defense",  "allies", "GGSONIC.shp",  "skyricon.pcx", 2, 65,  6.5),

    ("NARADR",   "hq",       "soviet", "NGPRIS.shp",   "npriicon.pcx", 3, 0,   0.0),
    ("NANRCT",   "power",    "soviet", "NGNRCT.shp",   "nrcticon.pcx", 2, 0,   0.0),
    ("YARIREFN", "refinery", "soviet", "YGRIREFN.shp", "yreficon.pcx", 3, 0,   0.0),
    ("NAFIST",   "factory",  "soviet", "NGFIST.shp",   "sfsticon.pcx", 3, 0,   0.0),
    ("NALASR",   "defense",  "soviet", "NgSNTY.shp",   "plticon.pcx",  1, 28,  5.0),
    ("TESLA",    "defense",  "soviet", "NGTSLA.shp",   "tslaicon.pcx", 1, 80,  6.0),
]

INFANTRY_SPEC = [
    # (id_rules, faccion, shp_file, cameo_pcx, damage, range, cooldown_s)
    ("E1",      "allies", "GI.shp",     "giicon.pcx",   14, 3.8, 0.70),
    ("GGI",     "allies", "GGI2.shp",   "gdgiicon.pcx", 26, 4.5, 1.00),
    ("ADOG",    "allies", "ADOG.shp",   "adogicon.pcx", 36, 1.4, 0.55),
    ("JUMPJET", "allies", "ROCK.shp",   "jjeticon.pcx", 22, 5.0, 0.85),
    ("SNIPE",   "allies", "SNIPED.shp", "snipicon.pcx", 65, 7.0, 1.80),
    ("CLEG",    "allies", "CLEG.shp",   "clegicon.pcx", 50, 5.2, 1.30),

    ("E2",      "soviet", "CONS.shp",   "e2icon.pcx",   12, 3.5, 0.75),
    ("DOG",     "soviet", "DOG.shp",    "dogicon.pcx",  36, 1.4, 0.55),
    ("FLAKT",   "soviet", "FLAKT.shp",  "flkticon.pcx", 22, 4.3, 0.90),
    ("SHK",     "soviet", "SHK.shp",    "shkicon.pcx",  42, 4.2, 1.20),
]

VEHICLES_SPEC = [
    # (id_rules, faccion, vxl_file, cameo_pcx, role, damage, range, cooldown_s)
    ("CMIN", "allies", "CMIN.vxl", "ahrvicon.pcx", "harvester", 0,   0.0, 1.00),
    ("ROBO", "allies", "ROBO.vxl", "roboicon.pcx", "combat",    22,  4.6, 0.75),
    ("FV",   "allies", "FV.vxl",   "strkicon.pcx", "combat",    24,  5.0, 0.80),
    ("MTNK", "allies", "GTNK.vxl", "gtnkicon.pcx", "combat",    42,  5.2, 1.30),
    ("MGTK", "allies", "MGTK.vxl", "rtnkicon.pcx", "combat",    62,  5.8, 1.50),
    ("SREF", "allies", "SREF.vxl", "sreficon.pcx", "combat",    80,  6.8, 2.00),
    ("BFRT", "allies", "BFRT.vxl", "bfrticon.pcx", "combat",    70,  5.6, 1.20),

    ("HARV", "soviet", "HARV.vxl", "harvicon.pcx", "harvester", 15,  3.5, 1.00),
    ("HTK",  "soviet", "HTK.vxl",  "htkicon.pcx",  "combat",    20,  4.8, 0.75),
    ("HTNK", "soviet", "HTNK.vxl", "htnkicon.pcx", "combat",    54,  5.2, 1.40),
    ("TNKD", "soviet", "TNKD.vxl", "rtnkicon.pcx", "combat",    68,  6.0, 1.60),
    ("APOC", "soviet", "CATA.vxl", "cataicon.pcx", "combat",    95,  6.0, 1.90),
    ("V3",   "soviet", "V3.vxl",   "v3icon.pcx",   "combat",   110,  8.0, 2.60),
]


def parse_ini(raw_bytes: bytes) -> Dict[str, Dict[str, str]]:
    sections: Dict[str, Dict[str, str]] = {}
    cur = None
    for line in raw_bytes.decode("latin1", errors="replace").splitlines():
        line = line.split(";", 1)[0].strip()
        if not line:
            continue
        if line.startswith("[") and "]" in line:
            cur = line[1:line.index("]")].strip()
            sections.setdefault(cur, {})
        elif "=" in line and cur is not None:
            k, v = line.split("=", 1)
            sections[cur][k.strip()] = v.strip()
    return sections


def trim_transparent(img: Image.Image, pad: int = 2) -> Image.Image:
    bbox = img.getbbox()
    if not bbox:
        return img
    x0 = max(0, bbox[0] - pad)
    y0 = max(0, bbox[1] - pad)
    x1 = min(img.width, bbox[2] + pad)
    y1 = min(img.height, bbox[3] + pad)
    return img.crop((x0, y0, x1, y1))


def first_opaque_shp_frame(shp_bytes: bytes, palette) -> Optional[Image.Image]:
    if len(shp_bytes) < 8:
        return None
    _, _, _, num_frames = struct.unpack_from("<HHHH", shp_bytes, 0)
    for i in range(min(num_frames, 30)):
        fr = decode_shp_frame(shp_bytes, i, palette)
        if fr is not None and fr.getbbox() is not None:
            return trim_transparent(fr, pad=2)
    return None


def build_infantry_sheet(shp_bytes: bytes, palette, cell_size: int = 48) -> Optional[Image.Image]:
    """
    Construye un spritesheet animado de infantería (8 columnas = 8 direcciones,
    4 filas = 1 idle + 3 frames de caminata).
    En RA2 los SHP de infantería suelen tener:
      - Frames 0..7: idle (8 direcciones)
      - Frames 16..63: walk (6 frames por cada una de las 8 direcciones)
    Si un SHP tiene menos frames, hace fallback seguro a los frames disponibles.
    """
    if len(shp_bytes) < 8:
        return None
    _, _, _, num_frames = struct.unpack_from("<HHHH", shp_bytes, 0)
    if num_frames == 0:
        return None

    sheet = Image.new("RGBA", (cell_size * 8, cell_size * 4), (0, 0, 0, 0))
    fallback = first_opaque_shp_frame(shp_bytes, palette)
    if fallback is None:
        return None

    def paste_centered(img: Image.Image, col: int, row: int) -> None:
        trimmed = trim_transparent(img, pad=1)
        # Escalar proporcionalmente para encajar en cell_size manteniendo nitidez
        scale = min((cell_size - 4) / max(1, trimmed.width), (cell_size - 4) / max(1, trimmed.height))
        nw = max(1, int(trimmed.width * scale))
        nh = max(1, int(trimmed.height * scale))
        resized = trimmed.resize((nw, nh), Image.Resampling.NEAREST)
        ox = col * cell_size + (cell_size - nw) // 2
        oy = row * cell_size + (cell_size - nh)
        sheet.paste(resized, (ox, oy))

    for d in range(8):
        # Fila 0: Idle en dirección d
        idle_idx = d if d < num_frames else 0
        fr_idle = decode_shp_frame(shp_bytes, idle_idx, palette)
        if fr_idle is None or fr_idle.getbbox() is None:
            fr_idle = fallback
        paste_centered(fr_idle, d, 0)

        # Filas 1..3: Ciclo de caminata en dirección d
        for step_i, walk_off in enumerate((0, 2, 4), start=1):
            w_idx = 16 + d * 6 + walk_off
            if w_idx < num_frames:
                fr_w = decode_shp_frame(shp_bytes, w_idx, palette)
                if fr_w is None or fr_w.getbbox() is None:
                    fr_w = fr_idle
            else:
                fr_w = fr_idle
            paste_centered(fr_w, d, step_i)

    return sheet


def safe_int(val: str, default: int) -> int:
    try:
        return int(float(val))
    except Exception:
        return default


def main() -> None:
    print(f"Origen:  {SOURCE_DIR}")
    print(f"Destino: {ASSETS_OUT}")

    for sub in ["sprites/buildings", "sprites/infantry", "sprites/vehicles", "cameos", "ui", "audio"]:
        os.makedirs(os.path.join(ASSETS_OUT, sub), exist_ok=True)

    fs = MixFileSystem([
        os.path.join(SOURCE_DIR, "expandmo99.mix"),
        os.path.join(SOURCE_DIR, "expandmo96.mix"),
        os.path.join(SOURCE_DIR, "expandmo95.mix"),
    ])

    rules = parse_ini(fs.read("rulesmo.ini"))
    pal_raw = fs.read("unittem.pal")
    palettes = {
        faction: load_palette(pal_raw, remap_rgb=rgb)
        for faction, rgb in FACTION_COLORS.items()
    }

    game_data: Dict[str, Any] = {
        "title": "Red Alert 2: Mental Omega Mobile",
        "starting_credits": 5000,
        "buildings": [],
        "infantry": [],
        "vehicles": [],
    }

    # 1. Edificios
    print("\n[1/4] Extrayendo edificios...")
    for cid, role, faction, shp_name, cameo_name, footprint, dmg, rng in BUILDINGS_SPEC:
        r = rules.get(cid, {})
        shp_bytes = fs.read(shp_name)
        if not shp_bytes:
            continue
        frame = first_opaque_shp_frame(shp_bytes, palettes[faction])
        if frame is None:
            continue
        sprite_rel = f"sprites/buildings/{cid.lower()}.png"
        frame.save(os.path.join(ASSETS_OUT, sprite_rel))

        cameo_rel = ""
        pcx_bytes = fs.read(cameo_name)
        if pcx_bytes:
            cameo_rel = f"cameos/{cid.lower()}.png"
            decode_pcx(pcx_bytes).save(os.path.join(ASSETS_OUT, cameo_rel))

        entry = {
            "id": cid,
            "name": r.get("Name", cid),
            "faction": faction,
            "role": role,
            "cost": max(100, safe_int(r.get("Cost", "800"), 800)),
            "hp": max(200, safe_int(r.get("Strength", "800"), 800)),
            "power": safe_int(r.get("Power", "0"), 0),
            "footprint": footprint,
            "damage": dmg,
            "range": rng,
            "sprite": sprite_rel,
            "cameo": cameo_rel,
        }
        game_data["buildings"].append(entry)
        print(f"  + {cid:8} ({entry['name']}) -> {frame.width}x{frame.height}")

    # 2. Infantería animada (8 dirs x 4 frames)
    print("\n[2/4] Extrayendo infantería animada (8 dirs x 4 frames)...")
    for cid, faction, shp_name, cameo_name, dmg, rng, cd in INFANTRY_SPEC:
        r = rules.get(cid, {})
        shp_bytes = fs.read(shp_name)
        if not shp_bytes:
            continue
        sheet = build_infantry_sheet(shp_bytes, palettes[faction], cell_size=48)
        if sheet is None:
            continue
        sprite_rel = f"sprites/infantry/{cid.lower()}_anim.png"
        sheet.save(os.path.join(ASSETS_OUT, sprite_rel))

        cameo_rel = ""
        pcx_bytes = fs.read(cameo_name)
        if pcx_bytes:
            cameo_rel = f"cameos/{cid.lower()}.png"
            decode_pcx(pcx_bytes).save(os.path.join(ASSETS_OUT, cameo_rel))

        speed = max(2, safe_int(r.get("Speed", "4"), 4))
        entry = {
            "id": cid,
            "name": r.get("Name", cid),
            "faction": faction,
            "cost": max(50, safe_int(r.get("Cost", "100"), 100)),
            "hp": max(60, safe_int(r.get("Strength", "120"), 120)),
            "speed": round(speed * 0.45, 2),
            "damage": dmg,
            "range": rng,
            "cooldown": cd,
            "sprite": sprite_rel,
            "frame_size": 48,
            "directions": 8,
            "anim_rows": 4,
            "cameo": cameo_rel,
        }
        game_data["infantry"].append(entry)
        print(f"  + {cid:8} ({entry['name']}) -> 384x192 (8x4)")

    # 3. Vehículos 3D voxel en 16 direcciones
    print("\n[3/4] Renderizando vehículos 3D voxel (.vxl) en 16 direcciones...")
    for cid, faction, vxl_name, cameo_name, role, dmg, rng, cd in VEHICLES_SPEC:
        r = rules.get(cid, {})
        vxl_bytes = fs.read(vxl_name)
        if not vxl_bytes:
            continue
        num_dirs = 16
        dirs = render_vxl_directions(vxl_bytes, palettes[faction], num_dirs=num_dirs, out_size=72)
        sheet = Image.new("RGBA", (72 * num_dirs, 72), (0, 0, 0, 0))
        for idx, dimg in enumerate(dirs):
            sheet.paste(dimg, (idx * 72, 0))
        sprite_rel = f"sprites/vehicles/{cid.lower()}_16dir.png"
        sheet.save(os.path.join(ASSETS_OUT, sprite_rel))

        cameo_rel = ""
        pcx_bytes = fs.read(cameo_name)
        if pcx_bytes:
            cameo_rel = f"cameos/{cid.lower()}.png"
            decode_pcx(pcx_bytes).save(os.path.join(ASSETS_OUT, cameo_rel))

        speed = max(3, safe_int(r.get("Speed", "6"), 6))
        entry = {
            "id": cid,
            "name": r.get("Name", cid),
            "faction": faction,
            "role": role,
            "cost": max(300, safe_int(r.get("Cost", "800"), 800)),
            "hp": max(150, safe_int(r.get("Strength", "400"), 400)),
            "speed": round(speed * 0.42, 2),
            "damage": dmg,
            "range": rng,
            "cooldown": cd,
            "sprite": sprite_rel,
            "frame_size": 72,
            "directions": num_dirs,
            "cameo": cameo_rel,
        }
        game_data["vehicles"].append(entry)
        print(f"  + {cid:8} ({entry['name']}) -> 16 dirs (1152x72)")

    # 4. Guardar game_data.json
    print("\n[4/4] Guardando game_data.json...")
    json_path = os.path.join(ASSETS_OUT, "game_data.json")
    with open(json_path, "w", encoding="utf-8") as jf:
        json.dump(game_data, jf, indent=2, ensure_ascii=False)

    print(f"\n¡Extracción v0.4.0 completada! Edificios: {len(game_data['buildings'])}, "
          f"Infantería: {len(game_data['infantry'])}, Vehículos: {len(game_data['vehicles'])}.")


if __name__ == "__main__":
    main()
