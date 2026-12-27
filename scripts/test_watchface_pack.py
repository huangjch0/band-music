#!/usr/bin/env python3
"""Verify Lua watchface sources and packaged .bin structure.

1. Lua sanity: bracket balance + block-keyword balance (function/if/for/
   while vs end, repeat vs until) after stripping strings and -- comments.
   No Lua interpreter is assumed; this is a heuristic, not a full parse.
2. Probe bin: parse release/bandmusic-probe.bin header/descriptor/index,
   check magic, package-id, preview dims, and that the embedded main.lua
   resource is byte-identical to watchface/probe/main.lua.
3. Carrier template: fill CONFIG with one fake song in a temp dir, pack
   with package_lua_watchface.py, and verify the same structure plus the
   song0.bin resource round-trip.

Usage: python3 scripts/test_watchface_pack.py
"""
import json
import re
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
FAILURES = []


def check(cond, msg):
    print(("PASS " if cond else "FAIL ") + msg)
    if not cond:
        FAILURES.append(msg)


# ---------- Lua balance ----------
def strip_lua(src):
    out, i, n = [], 0, len(src)
    while i < n:
        if src.startswith("--", i):
            j = src.find("\n", i)
            i = n if j < 0 else j
        elif src[i] in "\"'":
            quote, i = src[i], i + 1
            while i < n and src[i] != quote:
                i += 2 if src[i] == "\\" else 1
            i += 1
            out.append('""')
        else:
            out.append(src[i])
            i += 1
    return "".join(out)


def lua_balance(path):
    code = strip_lua(path.read_text(encoding="utf-8"))
    pairs = {")": "(", "}": "{", "]": "["}
    stack = []
    for ch in code:
        if ch in "({[":
            stack.append(ch)
        elif ch in pairs:
            if not stack or stack.pop() != pairs[ch]:
                return f"unbalanced {ch!r}"
    if stack:
        return f"unclosed {stack}"
    words = re.findall(r"[A-Za-z_][A-Za-z0-9_]*", code)
    opens = sum(words.count(k) for k in ("function", "if", "for", "while"))
    ends, repeats, untils = words.count("end"), words.count("repeat"), words.count("until")
    # standalone do..end would add one end without an opener above; the
    # watchface sources avoid it, so equality is the expected invariant.
    if opens != ends:
        return f"block mismatch: function/if/for/while={opens} end={ends}"
    if repeats != untils:
        return f"repeat={repeats} until={untils}"
    return None


# ---------- .bin structure ----------
def parse_bin(path):
    data = path.read_bytes()
    assert data[:4] == b"\x5a\xa5\x34\x12", f"bad magic {data[:4].hex()}"
    id_len = data[5]
    (protocol,) = struct.unpack_from("<I", data, 16)
    (preview_off,) = struct.unpack_from("<I", data, 0x20)
    package_id = data[0x28:0x28 + 64].split(b"\0")[0].decode("ascii")
    name = data[0x68:0x68 + 64].split(b"\0")[0].decode("utf-8")
    pairs = [struct.unpack_from("<II", data, 168 + 8 + 8 * i) for i in range(10)]
    element_count, element_table = pairs[0]
    file_count, file_table = pairs[5]
    resources = {}
    for i in range(file_count):
        rid, _res, off, size = struct.unpack_from("<IIII", data, file_table + 16 * i)
        assert rid == 0x05000000 | i, f"resource id {rid:#x}"
        (word,) = struct.unpack_from("<I", data, off)
        name_len, file_len = word >> 24, word & 0xFFFFFF
        assert size == 20 + name_len + file_len, "resource size field"
        fname = data[off + 20:off + 20 + name_len].decode("ascii")
        resources[fname] = data[off + 20 + name_len:off + size]
    _zero, pw, ph, plen = struct.unpack_from("<IHHI", data, preview_off)
    return {
        "size": len(data), "id_len": id_len, "protocol": protocol,
        "package_id": package_id, "name": name,
        "element_count": element_count, "element_table": element_table,
        "resources": resources, "preview": (pw, ph, plen),
        "preview_off": preview_off,
    }


def verify_bin(path, package_id, expect_resources):
    info = parse_bin(path)
    tag = path.name
    check(info["id_len"] == 12 and info["package_id"] == package_id,
          f"{tag}: package-id {info['package_id']}")
    check(info["protocol"] == 0x800, f"{tag}: protocol {info['protocol']:#x}")
    check(info["element_count"] == 1, f"{tag}: one layout element")
    check(sorted(info["resources"]) == sorted(expect_resources),
          f"{tag}: resources {sorted(info['resources'])}")
    for fname, blob in expect_resources.items():
        check(info["resources"].get(fname) == blob,
              f"{tag}: {fname} round-trip ({len(blob)} B)")
    pw, ph, plen = info["preview"]
    check((pw, ph) == (336, 480) and plen == 336 * 480 * 4,
          f"{tag}: preview {pw}x{ph} {plen} B")
    check(info["preview_off"] + 12 + plen == info["size"],
          f"{tag}: total size {info['size']} B ends at preview end")
    return info


def main():
    for rel in ("watchface/probe/main.lua", "watchface/carrier/main.lua"):
        err = lua_balance(ROOT / rel)
        check(err is None, f"{rel}: lua balance" + (f" ({err})" if err else ""))

    probe_bin = ROOT / "release/bandmusic-probe.bin"
    if probe_bin.is_file():
        verify_bin(probe_bin, "000000000041",
                   {"main.lua": (ROOT / "watchface/probe/main.lua").read_bytes()})
    else:
        check(False, "release/bandmusic-probe.bin missing (pack it first)")

    # Carrier template + one fake song, packed in a temp dir.
    fake = b"ID3\x03\x00\x00\x00\x00\x00\x00" + bytes(
        (i * 37 + 11) % 256 for i in range(150_000))  # >64KB: crosses chunks
    song = {"id": "test001", "title": "Fake Song", "artist": "Tester",
            "album": "", "file": "test001.mp3", "size": len(fake),
            "durationMs": 1000, "ext": "mp3"}
    config = (
        "-- BM-CONFIG-BEGIN (test-filled)\n"
        "local SONGS = {\n"
        f'  {{ id = "test001", file = "test001.mp3", res = "song0.bin", '
        f'size = {len(fake)}, title = "Fake Song" }},\n'
        "}\n"
        f"local IMPORT_JSON = {json.dumps(json.dumps([song]))}\n"
        "-- BM-CONFIG-END"
    )
    template = (ROOT / "watchface/carrier/main.lua").read_text(encoding="utf-8")
    filled, n = re.subn(r"-- BM-CONFIG-BEGIN.*?-- BM-CONFIG-END",
                        config, template, flags=re.S)
    check(n == 1, "carrier: CONFIG markers found exactly once")
    err = lua_balance_text(filled)
    check(err is None, "carrier filled: lua balance" + (f" ({err})" if err else ""))

    with tempfile.TemporaryDirectory(prefix="bm-carrier-test-") as td:
        src = Path(td) / "src"
        src.mkdir()
        (src / "main.lua").write_text(filled, encoding="utf-8")
        (src / "song0.bin").write_bytes(fake)
        (src / "preview.png").write_bytes(
            (ROOT / "watchface/carrier/preview.png").read_bytes())
        out = Path(td) / "bandmusic-carrier-test.bin"
        proc = subprocess.run(
            [sys.executable, str(ROOT / "scripts/package_lua_watchface.py"),
             str(src), "--name", "BandMusic Songs",
             "--package-id", "000000000042",
             "--width", "336", "--height", "480", "-o", str(out)],
            capture_output=True, text=True)
        check(proc.returncode == 0,
              f"carrier: packer exit {proc.returncode} {proc.stdout.strip()} {proc.stderr.strip()}")
        if proc.returncode == 0:
            verify_bin(out, "000000000042",
                       {"main.lua": filled.encode("utf-8"), "song0.bin": fake})

    print("FAILURES:", len(FAILURES))
    return 1 if FAILURES else 0


def lua_balance_text(text):
    with tempfile.NamedTemporaryFile("w", suffix=".lua", delete=False,
                                     encoding="utf-8") as fh:
        fh.write(text)
        name = fh.name
    try:
        return lua_balance(Path(name))
    finally:
        Path(name).unlink(missing_ok=True)


if __name__ == "__main__":
    sys.exit(main())
