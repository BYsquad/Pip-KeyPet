"""Build forward and rollback BLE patches from exact public ESP32-S3 images."""
import argparse
import base64
import hashlib
import json
from pathlib import Path
import struct
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
HEADER = struct.Struct("<I32sII20x")
MAGIC = 0xFCCDDE10
LIMIT = 1024 * 1024


def digest(blob):
    return hashlib.sha256(blob).digest()


def validate(blob):
    if not (1024 <= len(blob) <= 4 * LIMIT and blob[0] == 0xE9 and
            blob[12:14] == b"\x09\x00" and blob[23] == 1 and
            blob[80:87] == b"keypet\0" and digest(blob[:-32]) == blob[-32:]):
        raise ValueError("Нужен проверенный образ keypet для ESP32-S3 со встроенным SHA-256")


def tagged(tag):
    data = subprocess.check_output(["git", "show", f"{tag}:docs/firmware/firmware.js"], cwd=ROOT)
    fw = json.loads(data[data.index(b"{"):data.rindex(b"}") + 1])
    if fw["version"] != tag.removeprefix("v"):
        raise ValueError(f"{tag}: версия встроенного образа не совпала")
    return base64.b64decode(next(p["data"] for p in fw["parts"] if p["address"] == 0x20000), validate=True)


def make_patch(base, target):
    import detools  # Pinned by release.sh, not needed by USB-only packaging.
    validate(base)
    validate(target)
    with tempfile.TemporaryDirectory() as tmp:
        a, b, d, result = [str(Path(tmp) / s) for s in ("base", "target", "patch", "result")]
        Path(a).write_bytes(base)
        Path(b).write_bytes(target)
        detools.create_patch_filenames(a, b, d, compression="heatshrink")
        detools.apply_patch_filenames(a, d, result)
        if Path(result).read_bytes() != target:
            raise ValueError("Проверка дельты не прошла")
        # Espressif header. Two reserved fields bound the output and source reads.
        header = HEADER.pack(MAGIC, base[-32:], len(target), len(base))
        return header + Path(d).read_bytes()


def asset(base, target):
    return f"pip-{base[-32:].hex()}-{digest(target).hex()}.delta"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("image", type=Path)
    parser.add_argument("--base", type=Path, action="append", default=[])
    parser.add_argument("--tag", action="append", default=[])
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    current = args.image.read_bytes()
    validate(current)
    tags = args.tag
    if not (tags or args.base):
        tags = subprocess.check_output(
            ["git", "tag", "--merged", "HEAD", "--sort=-version:refname", "--list", "v[0-9]*"],
            cwd=ROOT, text=True).splitlines()[:5]
    bases = [f.read_bytes() for f in args.base] + [tagged(t) for t in tags]
    args.output.mkdir(parents=True, exist_ok=True)
    if any(args.output.glob("*.delta")):
        parser.error("Укажите пустой каталог для дельт этого релиза")
    for previous in bases:
        if previous == current:
            continue
        for src, dst in [(previous, current), (current, previous)]:
            data = make_patch(src, dst)
            if len(data) > LIMIT or len(data) >= len(dst):
                print("Полный образ предпочтительнее", asset(src, dst))
                continue
            path = args.output / asset(src, dst)
            path.write_bytes(data)
            print(path, len(data))
    if not bases:
        print("Нет предыдущих тегов. Доступен только полный образ.")


if __name__ == "__main__":
    main()
