import base64
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools/release"))
import verify_practice_pack  # noqa: E402


def card(**overrides):
    base = {"id": "general", "grades": [1, 2], "texts": {"en": {}, "am": {}}}
    base.update(overrides)
    return base


class PracticePackVerifierTests(unittest.TestCase):
    def build(self, cards, tamper=False):
        tmp = Path(tempfile.mkdtemp())
        (tmp / "pilot").mkdir()
        run = lambda *a: subprocess.run(a, check=True, capture_output=True)
        run("openssl", "ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", str(tmp / "k.pem"))
        run("openssl", "pkey", "-in", str(tmp / "k.pem"), "-pubout", "-outform", "DER", "-out", str(tmp / "pilot/practice-key.der"))
        payload = json.dumps({"schema": 1, "scope": "echo-december-primary", "version": 3, "cards": cards}).encode()
        (tmp / "p").write_bytes(payload)
        sig = run("openssl", "dgst", "-sha256", "-sign", str(tmp / "k.pem"), str(tmp / "p")).stdout
        if tamper:
            payload = payload.replace(b'"version": 3', b'"version": 4')
        envelope = {"payload": base64.b64encode(payload).decode(), "signature": base64.b64encode(sig).decode()}
        (tmp / "pilot/practice-pack.json").write_text(json.dumps(envelope))
        return tmp

    def test_accepts_valid_pack(self):
        self.assertEqual(verify_practice_pack.verify(self.build([card()])), {"version": 3, "cards": 1})

    def test_rejects_tampered_payload(self):
        with self.assertRaisesRegex(ValueError, "signature"):
            verify_practice_pack.verify(self.build([card()], tamper=True))

    def test_rejects_missing_translation_and_secondary_grade(self):
        with self.assertRaises(ValueError):
            verify_practice_pack.verify(self.build([card(texts={"en": {}})]))
        with self.assertRaises(ValueError):
            verify_practice_pack.verify(self.build([card(grades=[11])]))

    def test_rejects_empty_pack(self):
        with self.assertRaisesRegex(ValueError, "no cards"):
            verify_practice_pack.verify(self.build([]))


if __name__ == "__main__":
    unittest.main()
