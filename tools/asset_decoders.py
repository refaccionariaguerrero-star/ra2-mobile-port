"""
Decodificadores de formatos gráficos de Red Alert 2 / Mental Omega:
- .PAL: Paletas de 256 colores (6-bit VGA -> 8-bit RGB) + remapeo de facción.
- .SHP: Sprites 2D TS/RA2 (comprimidos RLE0 y sin comprimir).
- .PCX: Cameos / íconos de barra lateral.
- .VXL: Modelos voxel 3D de vehículos renderizados en 8 direcciones isométricas.
"""

import io
import math
import struct
from typing import List, Optional, Tuple

import numpy as np
from PIL import Image


def load_palette(pal_bytes: bytes, remap_rgb: Optional[Tuple[int, int, int]] = None) -> List[Tuple[int, int, int, int]]:
    """
    Convierte una paleta Westwood (.pal de 768 bytes, valores 0..63) a una lista
    de 256 tuplas RGBA (0..255).
    El índice 0 es transparente. Si se indica `remap_rgb`, los índices 16..31
    (rango de color de equipo en RA2) se recolorean con el color de la facción.
    """
    if len(pal_bytes) < 768:
        raise ValueError("Paleta .pal inválida (menor a 768 bytes)")

    palette: List[Tuple[int, int, int, int]] = []
    for i in range(256):
        r = min(255, pal_bytes[i * 3] * 4)
        g = min(255, pal_bytes[i * 3 + 1] * 4)
        b = min(255, pal_bytes[i * 3 + 2] * 4)
        a = 0 if i == 0 else 255
        palette.append((r, g, b, a))

    # Recoloreado de facción (índices 16..31: de más brillante a más oscuro)
    if remap_rgb is not None:
        tr, tg, tb = remap_rgb
        for idx in range(16, 32):
            # Factor de brillo descendente de 1.0 a ~0.22
            t = 1.0 - (idx - 16) / 18.0
            r = int(max(0, min(255, tr * t)))
            g = int(max(0, min(255, tg * t)))
            b = int(max(0, min(255, tb * t)))
            palette[idx] = (r, g, b, 255)

    return palette


def decode_shp_frame(shp_bytes: bytes, frame_index: int, palette: List[Tuple[int, int, int, int]]) -> Optional[Image.Image]:
    """
    Decodifica un frame específico de un archivo .SHP (formato TS/RA2) a una imagen PIL RGBA.
    """
    if len(shp_bytes) < 8:
        return None
    zero, canvas_w, canvas_h, num_frames = struct.unpack_from("<HHHH", shp_bytes, 0)
    if zero != 0 or frame_index >= num_frames or canvas_w == 0 or canvas_h == 0:
        return None

    fh_offset = 8 + frame_index * 24
    if fh_offset + 24 > len(shp_bytes):
        return None

    x, y, cx, cy, flags, _radar, _zero2, data_offset = struct.unpack_from("<HHHHIIQI", shp_bytes, fh_offset) if False else (
        *struct.unpack_from("<HHHH", shp_bytes, fh_offset),
        struct.unpack_from("<I", shp_bytes, fh_offset + 8)[0],
        struct.unpack_from("<I", shp_bytes, fh_offset + 12)[0],
        struct.unpack_from("<I", shp_bytes, fh_offset + 16)[0],
        struct.unpack_from("<I", shp_bytes, fh_offset + 20)[0],
    )

    img = Image.new("RGBA", (canvas_w, canvas_h), (0, 0, 0, 0))
    if data_offset == 0 or cx == 0 or cy == 0 or data_offset >= len(shp_bytes):
        return img

    pixels = np.zeros((canvas_h, canvas_w, 4), dtype=np.uint8)
    pal_arr = np.array(palette, dtype=np.uint8)
    is_compressed = (flags & 0x02) != 0

    pos = data_offset
    if not is_compressed:
        # Sin compresión: cx * cy bytes directos
        end = min(len(shp_bytes), pos + cx * cy)
        raw = np.frombuffer(shp_bytes[pos:end], dtype=np.uint8)
        if len(raw) == cx * cy:
            idx_grid = raw.reshape((cy, cx))
            y_end = min(canvas_h, y + cy)
            x_end = min(canvas_w, x + cx)
            pixels[y:y_end, x:x_end] = pal_arr[idx_grid[: y_end - y, : x_end - x]]
    else:
        # Compresión RLE0 línea por línea
        for row in range(cy):
            if pos + 2 > len(shp_bytes):
                break
            line_len = struct.unpack_from("<H", shp_bytes, pos)[0]
            line_end = min(len(shp_bytes), pos + line_len)
            pos += 2
            col = 0
            dst_y = y + row
            while pos < line_end and col < cx:
                b = shp_bytes[pos]
                pos += 1
                if b == 0:
                    if pos >= line_end:
                        break
                    run = shp_bytes[pos]
                    pos += 1
                    col += run  # Transparente (índice 0)
                else:
                    dst_x = x + col
                    if 0 <= dst_y < canvas_h and 0 <= dst_x < canvas_w:
                        pixels[dst_y, dst_x] = pal_arr[b]
                    col += 1
            pos = line_end

    return Image.fromarray(pixels, mode="RGBA")


def decode_pcx(pcx_bytes: bytes) -> Image.Image:
    """Decodifica un archivo .PCX (cameo/ícono) a imagen PIL RGBA."""
    with Image.open(io.BytesIO(pcx_bytes)) as im:
        return im.convert("RGBA")


def render_vxl_directions(
    vxl_bytes: bytes,
    palette: List[Tuple[int, int, int, int]],
    num_dirs: int = 8,
    out_size: int = 72,
) -> List[Image.Image]:
    """
    Parsea un modelo 3D voxel (.VXL) de Red Alert 2 y lo prerenderiza en `num_dirs`
    direcciones isométricas (N, NE, E, SE, S, SW, W, NW) con sombreado direccional.
    Devuelve una lista de imágenes PIL RGBA de tamaño (out_size, out_size).
    """
    if len(vxl_bytes) < 802 or not vxl_bytes.startswith(b"Voxel Animation"):
        raise ValueError("Archivo .vxl inválido")

    # Cabecera VXL: 16 bytes firma + uint32 palette_count + uint32 limb_count + uint32 limb_count2
    # + uint32 body_size + uint16 unknown + 768 bytes paleta embebida = 802 bytes
    limb_count = struct.unpack_from("<I", vxl_bytes, 20)[0]
    body_size = struct.unpack_from("<I", vxl_bytes, 28)[0]

    header_end = 802
    limb_headers_size = limb_count * 28
    body_start = header_end + limb_headers_size
    tailers_start = body_start + body_size

    pal_arr = np.array(palette, dtype=np.uint8)

    # Recolectar todos los voxeles (x, y, z, color_idx, normal_idx) centrados
    voxels_x = []
    voxels_y = []
    voxels_z = []
    voxels_c = []
    voxels_n = []

    for i in range(limb_count):
        t_off = tailers_start + i * 92
        if t_off + 92 > len(vxl_bytes):
            break
        span_start_off, span_end_off, span_data_off = struct.unpack_from("<III", vxl_bytes, t_off)
        det = struct.unpack_from("<f", vxl_bytes, t_off + 12)[0]
        # Saltar matriz 3x4 (48 bytes) y bounds (24 bytes)
        min_x, min_y, min_z, max_x, max_y, max_z = struct.unpack_from("<6f", vxl_bytes, t_off + 64)
        sx, sy, sz, _norm_type = struct.unpack_from("<BBBB", vxl_bytes, t_off + 88)

        if sx == 0 or sy == 0 or sz == 0:
            continue

        cx_off = sx / 2.0
        cy_off = sy / 2.0
        cz_off = sz / 2.0

        num_cols = sx * sy
        s_start_base = body_start + span_start_off
        s_data_base = body_start + span_data_off

        if s_start_base + num_cols * 4 > len(vxl_bytes):
            continue

        for y in range(sy):
            for x in range(sx):
                col_idx = x + y * sx
                sp_off = struct.unpack_from("<i", vxl_bytes, s_start_base + col_idx * 4)[0]
                if sp_off < 0:
                    continue
                p = s_data_base + sp_off
                z = 0
                while z < sz and p < len(vxl_bytes):
                    skip = vxl_bytes[p]
                    p += 1
                    z += skip
                    if z >= sz or p >= len(vxl_bytes):
                        break
                    count = vxl_bytes[p]
                    p += 1
                    for _ in range(count):
                        if p + 2 > len(vxl_bytes):
                            break
                        c_idx = vxl_bytes[p]
                        n_idx = vxl_bytes[p + 1]
                        p += 2
                        if c_idx != 0:
                            voxels_x.append(x - cx_off)
                            voxels_y.append(y - cy_off)
                            voxels_z.append(z - cz_off)
                            voxels_c.append(c_idx)
                            voxels_n.append(n_idx)
                        z += 1
                    # Byte final de cierre del segmento (repite count)
                    p += 1

    if not voxels_x:
        return [Image.new("RGBA", (out_size, out_size), (0, 0, 0, 0)) for _ in range(num_dirs)]

    vx = np.array(voxels_x, dtype=np.float32)
    vy = np.array(voxels_y, dtype=np.float32)
    vz = np.array(voxels_z, dtype=np.float32)
    vc = np.array(voxels_c, dtype=np.int32)

    # Escala automática para encajar bien en out_size
    max_extent = max(np.max(np.abs(vx)), np.max(np.abs(vy)), np.max(np.abs(vz)), 1.0)
    scale = (out_size * 0.36) / max_extent

    # Iluminación suave basada en altura Z para dar volumen 3D
    z_norm = (vz - vz.min()) / max(1e-5, (vz.max() - vz.min()))
    shade = 0.72 + 0.35 * z_norm  # 0.72 en base, 1.07 en parte superior

    base_colors = pal_arr[vc].astype(np.float32)
    shaded_rgb = np.clip(base_colors[:, :3] * shade[:, None], 0, 255).astype(np.uint8)

    frames: List[Image.Image] = []
    cx_img = out_size // 2
    cy_img = int(out_size * 0.56)

    for d in range(num_dirs):
        # Ángulo de rotación (0 = Norte, sentido horario)
        angle = (d * 2.0 * math.pi / num_dirs) - math.pi / 4.0
        ca, sa = math.cos(angle), math.sin(angle)

        rx = vx * ca - vy * sa
        ry = vx * sa + vy * ca

        # Proyección isométrica clásica de RA2 (inclinación ~30°)
        px = np.round(cx_img + rx * scale).astype(np.int32)
        py = np.round(cy_img + (ry * 0.52 - vz * 0.85) * scale).astype(np.int32)
        depth = ry + vz * 0.15  # Mayor profundidad = más cerca de la cámara

        order = np.argsort(depth)
        canvas = np.zeros((out_size, out_size, 4), dtype=np.uint8)

        # Pintar con splat de 2x2 para evitar huecos al rotar
        px_s = px[order]
        py_s = py[order]
        rgb_s = shaded_rgb[order]

        valid = (px_s >= 0) & (px_s < out_size - 1) & (py_s >= 0) & (py_s < out_size - 1)
        px_s = px_s[valid]
        py_s = py_s[valid]
        rgb_s = rgb_s[valid]

        canvas[py_s, px_s, :3] = rgb_s
        canvas[py_s, px_s, 3] = 255
        canvas[py_s, px_s + 1, :3] = rgb_s
        canvas[py_s, px_s + 1, 3] = 255
        canvas[py_s + 1, px_s, :3] = rgb_s
        canvas[py_s + 1, px_s, 3] = 255

        frames.append(Image.fromarray(canvas, mode="RGBA"))

    return frames

