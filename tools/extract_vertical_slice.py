"""
Extractor del paquete inicial ("Vertical Slice") de Red Alert 2 / Mental Omega
para el port nativo de Android.

Lee en modo SOLO LECTURA desde C:\\Users\\Hogar\\Downloads\\Ra2 MentalOmega330Mod
y genera assets listos para Android (PNG, WAV, JSON) en:
  app/src/main/assets/ra2/
"""

import json
import os
import shutil
import sys
from typing import Dict, Any, List, Tuple

from PIL import Image

from mix_reader import MixFileSystem
from asset_decoders import load_palette, decode_shp_frame, decode_pcx, render_vxl_directions


SOURCE_DIR = r"C:\Users\Hogar\Downloads\Ra2 MentalOmega330Mod"
PROJECT_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS_OUT = os.path.join(PROJECT_ROOT, "app", "src", "main", "assets", "ra2")

# Colores clásicos de facción (RGB)
FACTION_COLORS = {
    "allies": (50, 120, 255),   # Azul Aliados
    "soviet": (235, 45, 45),    # Rojo Soviéticos
}

# Catálogo seleccionado de entidades reales presentes en expandmo95/96/99.mix
BUILDINGS_SPEC = [
    # (id_rules, rol, faccion, shp_file, cameo_pcx, footprint_cells, weapon_damage, weapon_range)
    ("GAAIRC",   "hq",       "allies", "GGAIRF.shp",   "heliicon.pcx", 3, 0,   0.0),
    ("GAROD",    "power",    "allies", "GGROD.shp",    "lrodicon.pcx", 2, 0,   0.0),
    ("FABARR",   "barracks", "allies", "FGBARR.shp",   "fbaricon.pcx", 2, 0,   0.0),
    ("FAREFN",   "refinery", "allies", "FGREFN.shp",   "freficon.pcx", 3, 0,   0.0),
    ("FAWEAP",   "factory",  "allies", "FGWEAP.shp",   "fwepicon.pcx", 3, 0,   0.0),
    ("GAGUN",    "defense",  "allies", "GGGUN.shp",    "gunticon.pcx", 1, 35,  5.5),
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
    ("E1",    "allies", "GI.shp",     "giicon.pcx",   14, 3.8, 0.7),
    ("GGI",   "allies", "GGI2.shp",   "gdgiicon.pcx", 26, 4.5, 1.0),
    ("SNIPE", "allies", "SNIPED.shp", "snipicon.pcx", 60, 6.8, 1.8),

    ("E2",    "soviet", "CONS.shp",   "e2icon.pcx",   12, 3.5, 0.75),
    ("FLAKT", "soviet", "FLAKT.shp",  "flkticon.pcx", 20, 4.2, 0.9),
    ("SHK",   "soviet", "SHK.shp",    "shkicon.pcx",  38, 4.0, 1.2),
]

VEHICLES_SPEC = [
    # (id_rules, faccion, vxl_file, cameo_pcx, role, damage, range, cooldown_s)
    ("CMIN", "allies", "CMIN.vxl", "ahrvicon.pcx", "harvester", 0,   0.0, 1.0),
    ("FV",   "allies", "FV.vxl",   "strkicon.pcx", "combat",    24,  5.0, 0.8),
    ("MTNK", "allies", "GTNK.vxl", "gtnkicon.pcx", "combat",    42,  5.2, 1.3),
    ("SREF", "allies", "SREF.vxl", "sreficon.pcx", "combat",    78,  6.8, 2.0),

    ("HARV", "soviet", "HARV.vxl", "harvicon.pcx", "harvester", 15,  3.5, 1.0),
    ("HTK",  "soviet", "HTK.vxl",  "htkicon.pcx",  "combat",    20,  4.8, 0.75),
    ("HTNK", "soviet", "HTNK.vxl", "htnkicon.pcx", "combat",    54,  5.2, 1.4),
    ("APOC", "soviet", "CATA.vxl", "cataicon.pcx", "combat",    95,  6.0, 1.9),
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
    if not pal_raw:
        raise RuntimeError("No se encontró unittem.pal en expandmo96.mix")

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

    # 1. Edificios (.shp + .pcx)
    print("\n[1/5] Extrayendo edificios...")
    for cid, role, faction, shp_name, cameo_name, footprint, dmg, rng in BUILDINGS_SPEC:
        r = rules.get(cid, {})
        shp_bytes = fs.read(shp_name)
        if not shp_bytes:
            print(f"  AVISO: falta {shp_name}, omitiendo {cid}")
            continue
        frame = decode_shp_frame(shp_bytes, 0, palettes[faction])
        if frame is None:
            print(f"  AVISO: error decodificando {shp_name}")
            continue
        frame = trim_transparent(frame, pad=2)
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

    # 2. Infantería (.shp -> frame idle + frame caminar)
    print("\n[2/5] Extrayendo infantería...")
    for cid, faction, shp_name, cameo_name, dmg, rng, cd in INFANTRY_SPEC:
        r = rules.get(cid, {})
        shp_bytes = fs.read(shp_name)
        if not shp_bytes:
            continue
        # En SHP de infantería RA2, el frame 0 suele ser idle mirando al sur/norte
        frame = decode_shp_frame(shp_bytes, 0, palettes[faction])
        if frame is None:
            continue
        frame = trim_transparent(frame, pad=2)
        sprite_rel = f"sprites/infantry/{cid.lower()}.png"
        frame.save(os.path.join(ASSETS_OUT, sprite_rel))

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
            "cameo": cameo_rel,
        }
        game_data["infantry"].append(entry)
        print(f"  + {cid:8} ({entry['name']}) -> {frame.width}x{frame.height}")

    # 3. Vehículos (.vxl -> tira horizontal de 8 direcciones)
    print("\n[3/5] Renderizando vehículos 3D voxel (.vxl) a spritesheets de 8 direcciones...")
    for cid, faction, vxl_name, cameo_name, role, dmg, rng, cd in VEHICLES_SPEC:
        r = rules.get(cid, {})
        vxl_bytes = fs.read(vxl_name)
        if not vxl_bytes:
            continue
        dirs = render_vxl_directions(vxl_bytes, palettes[faction], num_dirs=8, out_size=72)
        sheet = Image.new("RGBA", (72 * 8, 72), (0, 0, 0, 0))
        for idx, dimg in enumerate(dirs):
            sheet.paste(dimg, (idx * 72, 0))
        sprite_rel = f"sprites/vehicles/{cid.lower()}_8dir.png"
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
            "directions": 8,
            "cameo": cameo_rel,
        }
        game_data["vehicles"].append(entry)
        print(f"  + {cid:8} ({entry['name']}) -> 8 dirs (576x72)")

    # 4. UI del menú principal y sonido de botón
    print("\n[4/5] Copiando recursos de interfaz (MainMenu)...")
    mm_dir = os.path.join(SOURCE_DIR, "Resources", "MainMenu")
    for fname in ["mainmenubg.png", "skirmish.png", "skirmish_c.png", "options.png", "exitgame.png", "button.wav"]:
        src = os.path.join(mm_dir, fname)
        if os.path.isfile(src):
            dst_sub = "audio" if fname.endswith(".wav") else "ui"
            shutil.copy2(src, os.path.join(ASSETS_OUT, dst_sub, fname))
            print(f"  + {dst_sub}/{fname}")

    # 5. Guardar game_data.json
    print("\n[5/5] Guardando game_data.json...")
    json_path = os.path.join(ASSETS_OUT, "game_data.json")
    with open(json_path, "w", encoding="utf-8") as jf:
        json.dump(game_data, jf, indent=2, ensure_ascii=False)

    print(f"\n¡Extracción completada! Edificios: {len(game_data['buildings'])}, "
          f"Infantería: {len(game_data['infantry'])}, Vehículos: {len(game_data['vehicles'])}.")


if __name__ == "__main__":
    main()

