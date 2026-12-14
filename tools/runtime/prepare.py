"""Build the ARM64 APK payload with Python 3.9+, from byte-pinned upstream releases."""

import argparse
import hashlib
import io
import shutil
import tarfile
import urllib.request
import zipfile
from pathlib import Path


PROJECT = Path(__file__).resolve().parents[2]
MAIN = PROJECT / "app/src/main"
ASSETS = MAIN / "assets/runtime"
NATIVE = MAIN / "jniLibs/arm64-v8a"
CODEX_VERSION = "0.172.0"
CODEX = f"https://raw.githubusercontent.com/openai/codex/rust-v{CODEX_VERSION}/"
CODEX_ARCHIVE = f"codex-{CODEX_VERSION}-arm64.tgz"
AGY_VERSION = "1.5.20"
AGY_ARCHIVE = f"agy-{AGY_VERSION}-android-arm64.tar.gz"
AGY_LIBRARY = "libantigravity_cli.so"
INPUTS = {
    AGY_ARCHIVE: ("https://storage.googleapis.com/antigravity-public/antigravity-cli/"
                  f"{AGY_VERSION}-6722198040346624/android-arm/cli_android_arm64.tar.gz",
                  "e3f157717cf178aee512c6a995302be72ab75feecc664e85bcad945db8113c8359d49a59b3a26e830752f5e72b4310505a1ac307a2022fae4642b53e0a0a864f"),
    "andcode.apk": ("https://github.com/yuga-hashimoto/and-code/releases/download/v1.2.31/and-code-v1.2.31-fdroid-release.apk",
                    "2c9f16d0a2cf9b429a98e7c6d88c73c0dcc03332833bd6a22b9f6be1d640ebca"),
    "alpine.tar.gz": ("https://dl-cdn.alpinelinux.org/alpine/v3.22/releases/aarch64/alpine-minirootfs-3.22.2-aarch64.tar.gz",
                      "6bf491907b705caa5fc65773fbbc1d0954530b6c455d4446f670a4c1fdcea489"),
    CODEX_ARCHIVE: (f"https://registry.npmjs.org/@openai/codex/-/codex-{CODEX_VERSION}-linux-arm64.tgz",
                    "a8b1f955d79390f9649d680a914d7522518ccb2c4a5e9f6f723eb99626d3dd9a783f72adee011b2b86035e50c1a96b40d3df9f1a7214a56111b3a05a368f3a0c"),
    "CODEX-LICENSE": (CODEX + "LICENSE", "d17f227e4df5da1600391338865ce0f3055211760a36688f816941d58232d8dc"),
    "CODEX-NOTICE": (CODEX + "NOTICE", "9d71575ecfd9a843fc1677b0efb08053c6ba9fd686a0de1a6f5382fd3c220915"),
    "ratatui.crate": ("https://static.crates.io/crates/ratatui/ratatui-0.30.2.crate",
                      "3274ba0a2c5e1bcad2a2005d20f4dc59dad26b2eb0940fb094500dba4099d57d"),
    "MUSL-COPYRIGHT": ("https://raw.githubusercontent.com/ifduyue/musl/v1.2.5/COPYRIGHT",
                       "f9bc4423732350eb0b3f7ed7e91d530298476f8fec0c6c427a1c04ade22655af"),
    "MPL-2.0": ("https://raw.githubusercontent.com/spdx/license-list-data/v3.27.0/text/MPL-2.0.txt",
                "66a3107d5ad6a058aab753eaac2047ccb2ed0e39465dd0fe5844da3e300d5172"),
}
ANDROID_LIBS = ("libopencode_android_proot.so", "libopencode_android_proot_loader.so",
                "libandroid-shmem.so", "libtalloc.so")


def digest(path, algorithm="sha256"):
    h = hashlib.new(algorithm)
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def source(cache, name):
    url, expected = INPUTS[name]
    path = cache / name
    algorithm = "sha512" if len(expected) == 128 else "sha256"
    if path.is_file() and digest(path, algorithm) == expected:
        return path
    partial = cache / (name + ".part")
    try:
        with urllib.request.urlopen(url, timeout=90) as response, partial.open("wb") as out:
            shutil.copyfileobj(response, out)
        if digest(partial, algorithm) != expected:
            raise ValueError("Upstream digest mismatch for " + name)
        partial.replace(path)
    finally:
        partial.unlink(missing_ok=True)
    return path


def prepare(cache):
    files = {name: source(cache, name) for name in INPUTS}
    manifest = []

    def put(stream, path, kind=None, key=None):
        path.parent.mkdir(parents=True, exist_ok=True)
        pending = path.with_name(path.name + ".part")
        try:
            with stream, pending.open("wb") as out:
                shutil.copyfileobj(stream, out, 1024 * 1024)
            pending.replace(path)
        finally:
            pending.unlink(missing_ok=True)
        if kind:
            manifest.append(f"{kind} {key or path.name} {path.stat().st_size} {digest(path)}")

    with zipfile.ZipFile(files["andcode.apk"]) as apk:
        for name in ANDROID_LIBS:
            put(apk.open("lib/arm64-v8a/" + name), NATIVE / name, "elf")
        for name in ("GPL-2.0.txt", "GPL-3.0.txt", "LGPL-3.0.txt", "BSD-3-Clause-libandroid-shmem.txt"):
            put(apk.open("assets/legal/licenses/" + name), ASSETS / "licenses" / name)
    with tarfile.open(files["alpine.tar.gz"]) as alpine:
        for src, name in (("bin/busybox", "libguest_busybox.so"), ("lib/ld-musl-aarch64.so.1", "libguest_musl.so")):
            put(alpine.extractfile("./" + src), NATIVE / name, "elf")
        for src in ("etc/alpine-release", "etc/passwd", "etc/group", "etc/services", "etc/ssl/certs/ca-certificates.crt"):
            put(alpine.extractfile("./" + src), ASSETS / "base" / src, "data", src)
    with tarfile.open(files[CODEX_ARCHIVE]) as codex:
        for src, name in (("codex", "libguest_codex.so"), ("codex-code-mode-host", "libguest_codex_host.so")):
            put(codex.extractfile("package/vendor/aarch64-unknown-linux-musl/bin/" + src), NATIVE / name, "elf")
    with tarfile.open(files[AGY_ARCHIVE]) as agy:
        put(agy.extractfile("antigravity"), NATIVE / AGY_LIBRARY, "elf")
    for name in ("CODEX-LICENSE", "CODEX-NOTICE", "MUSL-COPYRIGHT", "MPL-2.0"):
        put(files[name].open("rb"), ASSETS / "licenses" / (name + ".txt"))
    with tarfile.open(files["ratatui.crate"]) as ratatui:
        put(ratatui.extractfile("ratatui-0.30.2/LICENSE"), ASSETS / "licenses/RATATUI-MIT.txt")
    payload = ("\n".join(sorted(manifest)) + "\n").encode("ascii")
    put(io.BytesIO(payload), ASSETS / "manifest.txt")
    versions = f"abi={NATIVE.name}\ncodex={CODEX_VERSION}\nantigravity={AGY_VERSION}\n"
    put(io.BytesIO(versions.encode("ascii")), ASSETS / "versions.properties")
    print(f"Verified {len(files)} upstream files. Staged {len(manifest)} runtime files.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, default=Path.home() / ".cache/prism-android-runtime")
    cache_dir = parser.parse_args().cache
    cache_dir.mkdir(parents=True, exist_ok=True)
    prepare(cache_dir)
