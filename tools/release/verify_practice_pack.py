#!/usr/bin/env python3
"""Verify a signed practice pack before it is bundled into a field APK.

Mirrors PracticePack.verify on Android (signature, schema, scope, grades, en+am
texts) so a bad pack is caught on the release machine, not on a teacher's phone.
Stdlib + the openssl CLI only.

  python3 tools/release/verify_practice_pack.py ASSETS_DIR
ASSETS_DIR must contain pilot/practice-pack.json and pilot/practice-key.der.
"""
import argparse
import base64
import json
import subprocess
import sys
import tempfile
from pathlib import Path


def verify(assets: Path) -> dict:
    envelope = json.loads((assets / "pilot/practice-pack.json").read_text(encoding="utf-8"))
    payload = base64.b64decode(envelope["payload"], validate=True)
    signature = base64.b64decode(envelope["signature"], validate=True)
    if len(payload) > 190_000:
        raise ValueError("payload exceeds the 190 000-byte limit enforced on the phone")
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        (tmp / "payload").write_bytes(payload)
        (tmp / "sig").write_bytes(signature)
        subprocess.run(["openssl", "pkey", "-pubin", "-inform", "DER", "-in", str(assets / "pilot/practice-key.der"),
                        "-out", str(tmp / "key.pem")], check=True, capture_output=True)
        result = subprocess.run(["openssl", "dgst", "-sha256", "-verify", str(tmp / "key.pem"), "-signature",
                                 str(tmp / "sig"), str(tmp / "payload")], capture_output=True, text=True)
        if result.returncode != 0:
            raise ValueError("signature does not verify against practice-key.der")
    manifest = json.loads(payload.decode("utf-8"))
    if manifest.get("schema") != 1 or manifest.get("scope") != "echo-december-primary":
        raise ValueError("unexpected schema or scope")
    if int(manifest.get("version", 0)) <= 0:
        raise ValueError("version must be positive")
    cards = manifest.get("cards", [])
    for card in cards:
        grades = card.get("grades") or []
        if not grades or not all(1 <= g <= 4 for g in grades):
            raise ValueError(f"card {card.get('id')}: grades must be within 1-4")
        if set(card.get("texts", {})) != {"en", "am"}:
            raise ValueError(f"card {card.get('id')}: needs exactly en and am texts")
    if not cards:
        raise ValueError("pack has no cards; teachers would receive no feedback")
    return {"version": manifest["version"], "cards": len(cards)}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("assets", type=Path)
    args = parser.parse_args()
    try:
        info = verify(args.assets)
    except (OSError, KeyError, ValueError, subprocess.CalledProcessError) as error:
        print(f"practice pack REJECTED: {error}", file=sys.stderr)
        return 1
    print(f"practice pack OK: version {info['version']}, {info['cards']} cards")
    return 0


if __name__ == "__main__":
    sys.exit(main())
