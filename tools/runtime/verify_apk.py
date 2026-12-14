"""Compare the assembled APK to the pinned runtime payload and inspect its ELF load segments."""

import argparse
import hashlib
import struct
import zipfile
from pathlib import Path

from prepare import ASSETS, ANDROID_LIBS, AGY_LIBRARY


def inspect_elf(file):
    header = file.read(64)
    if header[:6] != b"\x7fELF\x02\x01" or struct.unpack_from("<H", header, 18)[0] != 183:
        raise ValueError("Expected a little-endian ARM64 ELF")
    offset = struct.unpack_from("<Q", header, 32)[0]
    entry_size, count = struct.unpack_from("<HH", header, 54)
    load_alignments = []
    interpreter = None
    for index in range(count):
        file.seek(offset + index * entry_size)
        segment_type, _, start, _, _, size, _, alignment = struct.unpack("<IIQQQQQQ", file.read(56))
        if segment_type == 1:
            load_alignments.append(alignment)
        if segment_type == 3:
            file.seek(start)
            interpreter = file.read(size).rstrip(b"\0").decode()
    if not load_alignments or min(load_alignments) < 16384:
        raise ValueError("ELF has unsupported PT_LOAD alignment for 16 KiB pages")
    return interpreter, min(load_alignments)


def verify_apk(path, project_dex=None):
    with zipfile.ZipFile(path) as apk:
        manifest = (ASSETS / "manifest.txt").read_bytes()
        if apk.read("assets/runtime/manifest.txt") != manifest:
            raise ValueError("APK manifest differs from the prepared payload")
        verified = set()
        for line in manifest.decode().splitlines():
            kind, name, size, digest = line.split()
            member = ("lib/arm64-v8a/" if kind == "elf" else "assets/runtime/base/") + name
            with apk.open(member) as file:
                h = hashlib.sha256()
                for block in iter(lambda: file.read(1024 * 1024), b""):
                    h.update(block)
                if h.hexdigest() != digest or apk.getinfo(member).file_size != int(size):
                    raise ValueError("APK payload mismatch: " + member)
            if kind == "elf":
                with apk.open(member) as file:
                    interpreter, alignment = inspect_elf(file)
                    print(f"{name}: PT_LOAD alignment={alignment}, PT_INTERP={interpreter}")
                    if name in ("libopencode_android_proot.so", AGY_LIBRARY) and interpreter != "/system/bin/linker64":
                        raise ValueError("Unexpected Android linker")
                    if name == "libguest_busybox.so" and interpreter != "/lib/ld-musl-aarch64.so.1":
                        raise ValueError("Unexpected Alpine loader")
                    if name.startswith("libguest_codex") and interpreter:
                        raise ValueError("Expected a statically linked Linux Codex")
                verified.add(name)
        required = set(ANDROID_LIBS) | {AGY_LIBRARY, "libguest_musl.so", "libguest_busybox.so",
                                        "libguest_codex.so", "libguest_codex_host.so"}
        if verified != required:
            raise ValueError("Incomplete runtime ELF set")
        print(f"Verified {len(manifest.decode().splitlines())} packaged files in {path}")
        if project_dex is not None:
            sources = list(project_dex.rglob("*.dex"))
            if not sources:
                raise ValueError(f"No project dex files found in {project_dex}")
            packaged = {
                hashlib.sha256(apk.read(name)).digest() for name in apk.namelist()
                if "/" not in name and name.endswith(".dex")
            }
            for source in sources:
                if hashlib.sha256(source.read_bytes()).digest() not in packaged:
                    raise ValueError(f"APK is missing current project bytecode: {source}")
            print(f"Verified {len(sources)} current project dex files inside APK")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--project-dex", type=Path, help="Gradle mergeProjectDexDebug output")
    args = parser.parse_args()
    verify_apk(args.apk, args.project_dex)
