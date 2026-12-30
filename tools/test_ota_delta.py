"""Run with detools==0.53.1 for the binary round-trip test."""
import hashlib
import importlib.util
import tempfile
import unittest
from pathlib import Path

import ota_delta


def image(seed):
    body = bytearray(b"0123456789abcdef" * 2048)
    body[0] = 0xE9
    body[12:14] = b"\x09\x00"
    body[23] = 1
    body[80:87] = b"keypet\0"
    body[2048:2052] = seed
    return bytes(body) + hashlib.sha256(body).digest()


class DeltaTest(unittest.TestCase):
    def test_asset_matches_embedded_source_and_full_target(self):
        a, b = image(b"next"), image(b"prev")
        ota_delta.validate(a)
        self.assertEqual(ota_delta.asset(a, b),
                         f"pip-{a[-32:].hex()}-{hashlib.sha256(b).hexdigest()}.delta")
        self.assertNotEqual(ota_delta.asset(a, b), ota_delta.asset(b, a))

    def test_wrong_project_chip_or_hash(self):
        valid = image(b"test")
        for pos in [0, 12, 23, 80]:
            body = bytearray(valid[:-32])
            body[pos] ^= 1
            with self.assertRaises(ValueError):
                ota_delta.validate(bytes(body) + hashlib.sha256(body).digest())
        with self.assertRaises(ValueError):
            ota_delta.validate(valid[:-1])

    @unittest.skipUnless(importlib.util.find_spec("detools"), "install detools for round trip")
    def test_release_and_rollback(self):
        import detools
        a, b = image(b"next"), image(b"prev")
        with tempfile.TemporaryDirectory() as tmp:
            src, patch, dst = [Path(tmp) / s for s in ("a", "patch", "b")]
            for old, new in ((a, b), (b, a)):
                raw = ota_delta.make_patch(old, new)
                self.assertEqual((0xFCCDDE10, old[-32:], len(new), len(old)),
                                 ota_delta.HEADER.unpack(raw[:64]))
                self.assertLess(len(raw), len(new))
                src.write_bytes(old)
                patch.write_bytes(raw[64:])
                detools.apply_patch_filenames(str(src), str(patch), str(dst))
                self.assertEqual(new, dst.read_bytes())
