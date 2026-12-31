#!/usr/bin/env python3
"""
Fetches bundled TinyASR models into the patch build staging directory.
Supports two profiles:
  - full (default): silero_vad.onnx.gz + tinypar.tpar.gz + fa.tzf.gz (Persian v2)
  - slim: silero_vad.onnx.gz + tinypar.tpar.gz only (user downloads language models in-app)

Downloads gzipped files with pinned GitHub primary + HuggingFace (/models/) fallback,
verifies gzip integrity and file headers, and emits manifest.json with SHA-256 digests.
"""

import argparse
import gzip
import hashlib
import json
import os
import sys
import tempfile
import urllib.error
import urllib.request
from pathlib import Path

TINYASR_COMMIT = "c2e03f26442ab2e4b9e14c3919a85eede2f86d84"
MANIFEST_VERSION = 2

SUPPORT_FILES = [
    {
        "name": "silero_vad.onnx.gz",
        "unpacked_name": "silero_vad.onnx",
        "role": "vad",
        "magic": None,
        "min_bytes": 500_000,
    },
    {
        "name": "tinypar.tpar.gz",
        "unpacked_name": "tinypar.tpar",
        "role": "para",
        "magic": b"TPAR",
        "min_bytes": 100_000,
    },
]

FULL_ONLY_FILES = [
    {
        "name": "fa.tzf.gz",
        "unpacked_name": "fa.tzf",
        "role": "asr",
        "languages": ["fa"],
        "display_name": "Persian",
        "magic": b"TZF",
        "min_bytes": 10_000_000,
    },
]


def candidate_urls(filename: str) -> list[str]:
    urls = []
    mirror = os.environ.get("TINYASR_MODEL_MIRROR_URL", "").strip().rstrip("/")
    if mirror:
        urls.append(f"{mirror}/{filename}")
    urls.append(f"https://raw.githubusercontent.com/dkaraush/tinyasr/{TINYASR_COMMIT}/models/{filename}")
    urls.append(f"https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/{filename}")
    urls.append(f"https://media.githubusercontent.com/media/dkaraush/tinyasr/{TINYASR_COMMIT}/models/{filename}")
    return urls


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verify_gzip_asset(path: Path, expected_magic: bytes | None, min_bytes: int) -> int:
    size = path.stat().st_size
    if size < min_bytes:
        raise ValueError(f"{path.name} is too small ({size} bytes < {min_bytes})")
    with path.open("rb") as raw:
        header = raw.read(2)
        if header != b"\x1f\x8b":
            raise ValueError(f"{path.name} is not a valid gzip archive")
    unpacked_size = 0
    first_bytes = b""
    with gzip.open(path, "rb") as gz:
        while True:
            chunk = gz.read(1024 * 1024)
            if not chunk:
                break
            if not first_bytes:
                first_bytes = chunk[:16]
            unpacked_size += len(chunk)
    if expected_magic is not None and not first_bytes.startswith(expected_magic):
        raise ValueError(
            f"{path.name} unpacked header {first_bytes[:8]!r} does not start with {expected_magic!r}"
        )
    if unpacked_size <= 0:
        raise ValueError(f"{path.name} unpacked to 0 bytes")
    return unpacked_size


def download_file(filename: str, destination: Path) -> None:
    last_error: Exception | None = None
    for url in candidate_urls(filename):
        print(f"Downloading {filename} from {url} ...", flush=True)
        tmp_path = None
        try:
            req = urllib.request.Request(
                url,
                headers={"User-Agent": "PixelBoard-TinyASR-Build/2.0"},
            )
            with urllib.request.urlopen(req, timeout=120) as resp:
                if getattr(resp, "status", 200) >= 400:
                    raise urllib.error.HTTPError(url, resp.status, "HTTP error", resp.headers, None)
                fd, tmp_name = tempfile.mkstemp(prefix=f".{filename}.", dir=str(destination.parent))
                tmp_path = Path(tmp_name)
                with os.fdopen(fd, "wb") as out:
                    total = 0
                    while True:
                        chunk = resp.read(256 * 1024)
                        if not chunk:
                            break
                        out.write(chunk)
                        total += len(chunk)
                os.replace(tmp_path, destination)
                tmp_path = None
                print(f"Downloaded {filename} ({total / (1024 * 1024):.2f} MiB)", flush=True)
                return
        except Exception as err:
            last_error = err
            print(f"Warning: failed from {url}: {err}", file=sys.stderr, flush=True)
            if tmp_path is not None and tmp_path.exists():
                tmp_path.unlink(missing_ok=True)
    raise SystemExit(f"Failed to download {filename}: {last_error}")


def main() -> None:
    parser = argparse.ArgumentParser(description="Fetch bundled TinyASR models (full or slim profile).")
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=Path("pixelboard-patches/patches/src/main/resources/tinyasr/models"),
    )
    parser.add_argument(
        "--profile",
        choices=("full", "slim"),
        default="full",
        help="full = VAD + tinypar + Persian v2 (fa.tzf.gz); slim = VAD + tinypar only.",
    )
    parser.add_argument("--force", action="store_true", help="Re-download even if valid files exist.")
    args = parser.parse_args()

    out_dir: Path = args.output_dir
    out_dir.mkdir(parents=True, exist_ok=True)

    selected_files = list(SUPPORT_FILES)
    if args.profile == "full":
        selected_files.extend(FULL_ONLY_FILES)
    else:
        for spec in FULL_ONLY_FILES:
            extra = out_dir / spec["name"]
            if extra.exists():
                extra.unlink()
                print(f"Removed {extra.name} for slim profile.")

    manifest_entries = []
    for spec in selected_files:
        target = out_dir / spec["name"]
        need_download = args.force or not target.is_file()
        if not need_download:
            try:
                unpacked_size = verify_gzip_asset(target, spec["magic"], spec["min_bytes"])
                print(f"Cached {target.name} verified ({target.stat().st_size / (1024 * 1024):.2f} MiB).")
            except Exception as err:
                print(f"Cached {target.name} invalid ({err}); re-downloading...", flush=True)
                need_download = True
        if need_download:
            download_file(spec["name"], target)
            unpacked_size = verify_gzip_asset(target, spec["magic"], spec["min_bytes"])

        entry = {
            "name": spec["name"],
            "unpacked_name": spec["unpacked_name"],
            "role": spec["role"],
            "compressed_bytes": target.stat().st_size,
            "unpacked_bytes": unpacked_size,
            "sha256": sha256_file(target),
        }
        if "languages" in spec:
            entry["languages"] = spec["languages"]
        if "display_name" in spec:
            entry["display_name"] = spec["display_name"]
        manifest_entries.append(entry)

    manifest = {
        "manifest_version": MANIFEST_VERSION,
        "profile": args.profile,
        "upstream_commit": TINYASR_COMMIT,
        "files": manifest_entries,
    }
    manifest_path = out_dir / "manifest.json"
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"Wrote {manifest_path} (profile={args.profile})")


if __name__ == "__main__":
    main()
