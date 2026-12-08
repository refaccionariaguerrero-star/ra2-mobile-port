"""
Lector de archivos contenedores .mix de Command & Conquer: Red Alert 2 / Mental Omega.
Soporta archivos sin encriptar e ignora entradas señuelo (anti-XCC) de forma segura.
"""

import os
import struct
import zlib
from typing import Dict, Optional, Tuple, List


def ts_ra2_hash(filename: str) -> int:
    """
    Calcula el ID hash de 32 bits usado por Tiberian Sun / Red Alert 2
    para indexar archivos dentro de contenedores .mix.
    """
    name = filename.upper()
    length = len(name)
    a = length >> 2
    if length & 3:
        name += chr(length - (a << 2))
        i = 3 - (length & 3)
        while i:
            name += name[a << 2]
            i -= 1
    return zlib.crc32(name.encode("latin1")) & 0xFFFFFFFF


class MixArchive:
    """Representa un archivo .mix individual en modo solo lectura."""

    def __init__(self, path: str):
        self.path = path
        self.file_size = os.path.getsize(path)
        self.entries: Dict[int, Tuple[int, int]] = {}  # id -> (abs_offset, size)
        self._load_index()

    def _load_index(self) -> None:
        with open(self.path, "rb") as f:
            header = f.read(10)
            if len(header) < 10:
                return
            first_u16 = struct.unpack_from("<H", header, 0)[0]
            if first_u16 != 0:
                # Formato clásico sin flags
                count, _body_size = struct.unpack_from("<HI", header, 0)
                index_start = 6
            else:
                flags, count, _body_size = struct.unpack_from("<IHI", header, 0)
                if flags & 0x00020000:
                    raise ValueError(f"Archivo .mix encriptado no soportado: {self.path}")
                index_start = 10

            body_start = index_start + count * 12
            f.seek(index_start)
            raw_index = f.read(count * 12)

            for i in range(count):
                eid, rel_off, esize = struct.unpack_from("<III", raw_index, i * 12)
                abs_off = body_start + rel_off
                # Filtrar entradas señuelo o corruptas
                if esize < 0xF0000000 and abs_off + esize <= self.file_size:
                    self.entries[eid] = (abs_off, esize)

    def has_id(self, file_id: int) -> bool:
        return file_id in self.entries

    def has_file(self, filename: str) -> bool:
        return ts_ra2_hash(filename) in self.entries

    def read_id(self, file_id: int) -> Optional[bytes]:
        entry = self.entries.get(file_id)
        if not entry:
            return None
        abs_off, esize = entry
        with open(self.path, "rb") as f:
            f.seek(abs_off)
            return f.read(esize)

    def read_file(self, filename: str) -> Optional[bytes]:
        return self.read_id(ts_ra2_hash(filename))


class MixFileSystem:
    """
    Combina múltiples archivos .mix en orden de prioridad (igual que el motor de RA2).
    El primero en la lista tiene mayor prioridad.
    """

    def __init__(self, mix_paths: List[str]):
        self.archives: List[MixArchive] = []
        for p in mix_paths:
            if os.path.isfile(p):
                self.archives.append(MixArchive(p))

    def exists(self, filename: str) -> bool:
        fid = ts_ra2_hash(filename)
        return any(arch.has_id(fid) for arch in self.archives)

    def read(self, filename: str) -> Optional[bytes]:
        fid = ts_ra2_hash(filename)
        for arch in self.archives:
            data = arch.read_id(fid)
            if data is not None:
                return data
        return None

