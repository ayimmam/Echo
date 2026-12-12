# Security policy

## Reporting a vulnerability

Do **not** open a public issue. Use GitHub's private advisory form (Security → Report a vulnerability) or contact the project lead directly. Include the affected path, a reproduction, and the impact. We acknowledge within 3 working days during the pilot.

Report immediately (same day) anything that could expose classroom audio, teacher notes, roster aliases, enrollment tokens, or the content-signing key.

## What we protect

| Asset | Where it lives | Control |
|---|---|---|
| Lesson audio, notes, model output | Teacher phone only | AES-GCM, per-file Android Keystore keys, app-private, backup-excluded, 30-day expiry |
| Practice ("feedback") cards | Signed pack bundled in the APK, refreshed from `/api/v1/pilot/practices` | P-256 ECDSA signature verified on the phone; withdrawal by newer signed pack |
| Weekly numeric summaries | Django + PostgreSQL | Scoped bearer grants, idempotent ingest, enrollment-level withdrawal, expiry purge |
| Content-signing private key | Publishing host only (`ECHO_CONTENT_SIGNING_KEY` path) | Never in git, CI, the APK, or chat |
| APK signing keystore | Release owner's machine / password manager | Never in git or CI logs |

Design detail: [docs/security/ARCHITECTURE.md](docs/security/ARCHITECTURE.md), ADR-019 and ADR-020.

## Rules for contributors

- No secrets, keystores, `.env`, real audio or real roster data in commits. CI's `secret-guard` job fails the PR if it finds private keys or key/keystore files.
- If a secret is committed: treat it as leaked. Rotate it first, then remove it from history. Deleting it in a later commit is not enough — the repository is public.
- Network origins are compile-time and HTTPS-only for `live` builds; offline and synthetic builds have none.
- Dependencies are pinned; Dependabot proposes updates weekly. Review changelogs before merging security-sensitive bumps (Django, psycopg, ONNX Runtime, AGP).

## Supported versions

Only the build recorded in the current pilot release manifest (`tools/release/create_pilot_manifest.py`) is supported. Older APKs must be uninstalled at the next support visit.
