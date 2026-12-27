#!/usr/bin/env python3
"""Pack a Lua watchface directory (main.lua + *.bin + preview.png) into a
Xiaomi v2 watchface .bin (magic 5A A5 34 12, protocol word 0x0800).

Facetory's package_lua_watchface is not publicly available, so this is an
independent implementation of the documented container layout:
  168B header (ID at 0x28, name at 0x68, preview offset at 0x20)
  88B face descriptor (preview offset + 10 {count, indexOffset} kind pairs)
  index tables (16B entries: id, reserved, payload offset, payload size)
  payloads, 4B-aligned: one layout element (kind 0) referencing the entry
  .lua file resource (kind 5) -- this is what makes the firmware renderer
  start Lua -- plus one kind-5 file resource per source file
  (20B header: (nameLen<<24)|fileLen, 16 zero bytes, name, raw bytes)
  preview image last (12B header: 0, width, height, byte length; BGRA8888)

Usage mirrors Facetory:
  package_lua_watchface.py <src_dir> --name N --package-id 12digits \
      --width 336 --height 480 -o out.bin
preview.png must be an 8-bit RGB/RGBA PNG of exactly width x height.
"""
import argparse
import struct
import sys
import zlib
from pathlib import Path


def read_png_rgba(path):
    data = path.read_bytes()
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError(f"{path}: not a PNG")
    pos, idat, w, h, depth, ctype = 8, b"", 0, 0, 0, 0
    while pos < len(data):
        (length,) = struct.unpack_from(">I", data, pos)
        kind = data[pos + 4:pos + 8]
        body = data[pos + 8:pos + 8 + length]
        if kind == b"IHDR":
            w, h, depth, ctype = struct.unpack(">IIBB", body[:10])
        elif kind == b"IDAT":
            idat += body
        pos += 12 + length
    if depth != 8 or ctype not in (2, 6):
        raise ValueError(f"{path}: need 8-bit RGB/RGBA PNG, got depth={depth} type={ctype}")
    bpp = 3 if ctype == 2 else 4
    raw = zlib.decompress(idat)
    stride = w * bpp
    out = bytearray()
    prev = bytearray(stride)
    p = 0
    for _ in range(h):
        filt = raw[p]; p += 1
        line = bytearray(raw[p:p + stride]); p += stride
        for i in range(stride):
            a = line[i - bpp] if i >= bpp else 0
            b = prev[i]
            c = prev[i - bpp] if i >= bpp else 0
            if filt == 1:
                line[i] = (line[i] + a) & 0xFF
            elif filt == 2:
                line[i] = (line[i] + b) & 0xFF
            elif filt == 3:
                line[i] = (line[i] + (a + b) // 2) & 0xFF
            elif filt == 4:
                pa, pb, pc = abs(b - c), abs(a - c), abs(a + b - 2 * c)
                pr = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
                line[i] = (line[i] + pr) & 0xFF
            elif filt != 0:
                raise ValueError(f"{path}: bad PNG filter {filt}")
        out += line
        prev = line
    if bpp == 3:  # expand to RGBA
        rgba = bytearray(w * h * 4)
        for i in range(w * h):
            rgba[i * 4:i * 4 + 3] = out[i * 3:i * 3 + 3]
            rgba[i * 4 + 3] = 0xFF
        out = rgba
    return w, h, bytes(out)


def align4(x):
    return x + (-x % 4)


def pack(src, name, package_id, width, height):
    files = sorted(
        [(p.name, p.read_bytes()) for p in src.iterdir()
         if p.is_file() and (p.name == "main.lua" or p.suffix == ".bin")],
        key=lambda item: item[0])
    names = [n for n, _ in files]
    if "main.lua" not in names:
        raise ValueError("src dir has no main.lua entry")
    lua_index = names.index("main.lua")
    preview_path = src / "preview.png"
    if not preview_path.is_file():
        raise ValueError("src dir has no preview.png (watchface may not be selectable)")
    pw, ph, rgba = read_png_rgba(preview_path)
    if (pw, ph) != (width, height):
        raise ValueError(f"preview.png is {pw}x{ph}, expected {width}x{height}")
    bgra = bytearray(rgba)
    for i in range(0, len(bgra), 4):
        bgra[i], bgra[i + 2] = bgra[i + 2], bgra[i]

    n = len(files)
    header_len, descriptor_len = 168, 88
    element_table = header_len + descriptor_len          # 256
    file_table = element_table + 16                       # 272
    payload_start = file_table + n * 16
    element_payload = payload_start                       # 16B, already aligned
    cur = element_payload + 16
    layout = []
    for fname, data in files:
        nb = fname.encode("ascii")
        size = 20 + len(nb) + len(data)
        layout.append((nb, data, cur, size))
        cur = align4(cur + size)
    preview_offset = cur

    out = bytearray()
    # Header (168B)
    out += b"\x5a\xa5\x34\x12"                            # magic
    out += bytes([0, len(package_id)]) + bytes(10)        # [5] = ID length
    out += struct.pack("<I", 0x800)                       # protocol/version
    out += bytes(8)
    out += bytes([1, 0, 0, 0])                            # face count=1, flags=0
    out += struct.pack("<I", preview_offset)              # 0x20 preview offset
    out += bytes(4)
    out += package_id.encode("ascii").ljust(64, b"\0")    # 0x28 ID
    out += name.encode("utf-8")[:63].ljust(64, b"\0")     # 0x68 name
    assert len(out) == header_len
    # Face descriptor (88B): reserved, preview, 10 kind {count, offset} pairs
    pairs = [(1, element_table), (0, file_table), (0, file_table),
             (0, file_table), (0, file_table), (n, file_table),
             (0, payload_start), (0, payload_start), (0, payload_start),
             (0, payload_start)]
    out += struct.pack("<II", 0, preview_offset)
    for count, offset in pairs:
        out += struct.pack("<II", count, offset)
    assert len(out) == element_table
    # Index tables: element entry, then file entries
    out += struct.pack("<IIII", 0x00000000, 0, element_payload, 16)
    for i, (nb, data, off, size) in enumerate(layout):
        out += struct.pack("<IIII", 0x05000000 | i, 0, off, size)
    assert len(out) == payload_start
    # Layout element referencing the entry .lua file resource (kind 5)
    out += struct.pack("<IhhII", 0x05000000 | lua_index, 0, 0, 0, 0)
    # File resources
    for nb, data, off, size in layout:
        assert len(out) == off
        out += struct.pack("<I", (len(nb) << 24) | len(data)) + bytes(16) + nb + data
        out += bytes(align4(off + size) - (off + size))
    assert len(out) == preview_offset
    # Preview image
    out += struct.pack("<IHHI", 0, width, height, len(bgra)) + bgra
    return bytes(out), names


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("src", type=Path)
    ap.add_argument("--name", required=True)
    ap.add_argument("--package-id", required=True)
    ap.add_argument("--width", type=int, required=True)
    ap.add_argument("--height", type=int, required=True)
    ap.add_argument("-o", "--output", type=Path, required=True)
    args = ap.parse_args()
    if not (args.package_id.isdigit() and len(args.package_id) == 12):
        ap.error("--package-id must be 12 digits")
    blob, names = pack(args.src, args.name, args.package_id, args.width, args.height)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_bytes(blob)
    print(f"{args.output}: {len(blob)} bytes, {len(names)} file resources: {', '.join(names)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
