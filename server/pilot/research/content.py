"""Signed December pilot practice packs. Only the publication action signs content."""
import base64
import json
import os
import re
import subprocess

from django.conf import settings
from django.core.exceptions import ValidationError

SUBJECTS = ("Reading", "Mathematics", "Other")
LANGUAGES = ("en", "am")
SCOPE = "echo-december-primary"


def validate_card(card):
    required = {"id", "grades", "subjects", "goals", "source", "texts"}
    if not isinstance(card, dict) or set(card) - {"lesson_languages"} != required:
        raise ValidationError("Supply the required card fields.")
    if not isinstance(card["id"], str) or not re.fullmatch(r"[a-z0-9_-]{1,48}", card["id"]):
        raise ValidationError("Invalid card ID.")
    for field, allowed in (("grades", range(1, 5)), ("subjects", SUBJECTS)):
        values = card[field]
        if not isinstance(values, list) or not values or any(
            type(value) is not type(allowed[0]) or value not in allowed for value in values
        ):
            raise ValidationError(f"Invalid {field}.")
    lesson_languages = card.get("lesson_languages", ["all"])
    if not isinstance(lesson_languages, list) or not lesson_languages or any(
        not isinstance(language, str) or language not in {"all", "am", "en", "both", "other", "unsure"}
        for language in lesson_languages
    ):
        raise ValidationError("Invalid spoken-language applicability.")
    goals = card["goals"]
    if not isinstance(goals, list) or not goals or any(
        not isinstance(goal, str) or not re.fullmatch(r"[a-z0-9_-]{1,48}", goal) for goal in goals
    ):
        raise ValidationError("Supply goal IDs or all for a general practice.")
    if not isinstance(card["source"], str) or not card["source"].startswith("https://") or len(card["source"]) > 500:
        raise ValidationError("Supply an HTTPS source.")
    if not isinstance(card["texts"], dict) or set(card["texts"]) != set(LANGUAGES):
        raise ValidationError("Both English and Amharic are required.")
    for language, fields in card["texts"].items():
        if not isinstance(fields, dict) or set(fields) != {"title", "instruction", "unsuitable"} or any(
            not isinstance(value, str) or not value.strip() or len(value) > 500 for value in fields.values()
        ):
            raise ValidationError(f"Complete the {language} title, instructions and unsuitable conditions.")


def sign_pack(version, cards, *, require_coverage=True):
    for card in cards:
        validate_card({key: value for key, value in card.items() if key != "revision"})
    if require_coverage and any(
        not any(grade in card["grades"] and subject in card["subjects"] and "all" in card["goals"]
                and "all" in card.get("lesson_languages", ["all"]) for card in cards)
        for grade in range(1, 5) for subject in SUBJECTS
    ):
        raise ValidationError("The pack needs a general practice for every grade and subject.")
    payload = json.dumps(
        {"schema": 1, "scope": SCOPE, "version": version, "cards": cards},
        ensure_ascii=False, separators=(",", ":"), sort_keys=True,
    ).encode()
    if len(payload) > 190_000:
        raise ValidationError("The pack exceeds the Android size limit.")
    signature = sign_payload(payload)
    return {
        "payload": base64.b64encode(payload).decode("ascii"),
        "signature": base64.b64encode(signature).decode("ascii"),
    }


def sign_payload(payload):
    if settings.VERCEL_STAGING:
        from cryptography.exceptions import UnsupportedAlgorithm
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import ec

        try:
            pem = base64.b64decode(os.environ.get("ECHO_VERCEL_SIGNING_KEY", ""), validate=True)
            key = serialization.load_pem_private_key(pem, password=None)
            if not isinstance(key, ec.EllipticCurvePrivateKey) or not isinstance(key.curve, ec.SECP256R1):
                raise ValueError("Use a P-256 key.")
            return key.sign(payload, ec.ECDSA(hashes.SHA256()))
        except (TypeError, ValueError, UnsupportedAlgorithm) as error:
            raise ValidationError("Configure a valid synthetic-only P-256 signing key.") from error

    key_path = os.environ.get("ECHO_CONTENT_SIGNING_KEY")
    if not key_path:
        raise ValidationError("Configure the pilot ECDSA signing key before publishing.")
    try:
        return subprocess.run(
            ["openssl", "dgst", "-sha256", "-sign", key_path, "-passin", "pass:"],
            input=payload, capture_output=True, timeout=5, check=True,
        ).stdout
    except (OSError, subprocess.SubprocessError) as error:
        raise ValidationError("Content pack signing failed.") from error
