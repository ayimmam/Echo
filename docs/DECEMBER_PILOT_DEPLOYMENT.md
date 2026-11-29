# Echo December pilot deployment

Use this runbook to produce the signed Grades 1–4 pilot release, deploy its research service, and record the December 4, 2026 decision. Execute the steps in order. Record deployed versions and evidence in the [release record](DECEMBER_PILOT_RELEASE.md). The [implementation plan](DECEMBER_PILOT_IMPLEMENTATION_PLAN.md) defines acceptance and owners.

The inference-enabled debug APK passed 108 unit tests and lint. The Django 5.2 suite passed 40 tests on PostgreSQL. PostHog received one synthetic capture event, and all dashboard queries ran. The field release still requires approved models and bilingual content, an authorized host and retention arrangement, a signed APK, and physical-device acceptance.

## 1. Freeze and rehearse the candidate

- Select a repository revision that includes the December Android and Django changes. Run the checks below on that revision. Record the full Git SHA, toolchain versions, test results, and migration head. Keep staging credentials, signing material, and rehearsal data separate from the field environment.
- Use Python 3.12 for the Django service. Use JDK 25 and Android SDK platform 37 for Android, matching the repository CI. Use installed Android Build Tools 36 or newer for the signing commands below. Verify the actual phone and microphone inventory. The Android build targets arm64 devices running API level 29 or later.
- Rehearse with synthetic data on an isolated database and staging HTTPS origin. The repository’s Render blueprint is for this kind of rehearsal. For field data, use an approved Ethiopian PostgreSQL host and document the primary, replicas, logs, WAL, backups, deletion, and restore arrangements. Obtain school permissions, study consent arrangements, and the advisor’s decision about any annotation audio before collecting classroom recordings.

From the repository root, with the test environment pointed at a disposable PostgreSQL database:

```bash
python3.12 -m venv .venv
.venv/bin/python -m pip install -r server/pilot/requirements.txt
.venv/bin/python server/pilot/manage.py check
.venv/bin/python server/pilot/manage.py makemigrations --check --dry-run
.venv/bin/python server/pilot/manage.py test research
(cd edge/android && ./gradlew :app:testDebugUnitTest :app:lintDebug)
```

## 2. Deploy the research service

Follow the [in-country Django deployment templates](../infra/in-country/django/README.md). Install the candidate source and dependencies outside the public web root. Use `pilot_backend.wsgi:application` with Gunicorn or the provider’s managed WSGI gateway. Keep the upstream listener private and serve `/static/` from the collected static directory.

Load settings privately for the web service and maintenance jobs. Use an exact hostname in `ECHO_ALLOWED_HOSTS`, PostgreSQL with TLS hostname verification, and a private `ECHO_SECRET_KEY` of at least 50 characters. Set `ECHO_HOSTING_APPROVED=yes` and `ECHO_RETENTION_APPROVED=yes` after recording the evidence. Set `ECHO_TRUSTED_PROXY=yes` only when the gateway replaces incoming `X-Forwarded-Proto` and untrusted forwarded identity headers. Keep the P-256 signing PEM in a restricted service location and set `ECHO_CONTENT_SIGNING_KEY` to its path. See the [environment template](../infra/in-country/django/.env.example).

**Gateway adjustment for December.** Keep the 4 KiB request limit for the research JSON endpoints. The December practice editor needs up to 24 KiB for its bilingual form at `/team/practices/`. If using Nginx, give that exact location its own `client_max_body_size 24k;` and the same upstream, header, and log rules as the main proxy location. Map `/static/` to `ECHO_STATIC_ROOT`, including `research/practices.css`. Verify both routes through the external gateway.

Run these from the deployed checkout with the production environment loaded. Use the migration role for the schema change and the application role for normal operation.

```bash
venv/bin/python server/pilot/manage.py check --deploy
venv/bin/python server/pilot/manage.py migrate --plan
venv/bin/python server/pilot/manage.py migrate --noinput
venv/bin/python server/pilot/manage.py collectstatic --noinput
venv/bin/python server/pilot/manage.py purge_research
venv/bin/python server/pilot/manage.py research_status
venv/bin/python server/pilot/manage.py showmigrations research
```

Expect the December migration series through `0006_operationsday` for the current candidate. Start or reload the WSGI service through the host’s service manager. Schedule `purge_research` every 15 minutes and `research_status` hourly with an alert on failure. Probe both endpoints over HTTPS. `/healthz` checks the web service. `/readyz` also checks retention job freshness.

```bash
: "${ECHO_PUBLIC_ORIGIN:?Set the verified HTTPS service origin without a trailing slash}"
curl --fail --silent --show-error "$ECHO_PUBLIC_ORIGIN/healthz"
curl --fail --silent --show-error "$ECHO_PUBLIC_ORIGIN/readyz"
curl --fail --silent --show-error --output /dev/null "$ECHO_PUBLIC_ORIGIN/static/research/practices.css"
```

## 3. Publish approved practices and stage the Android assets

1. Provision individual Django accounts with the draft, educator review, Amharic review, publication, and operations permissions listed in the [release record](DECEMBER_PILOT_RELEASE.md). Assign each school administrator and observer to their own `School` row. Provision school-specific teacher aliases before issuing school-linked grants.
2. Run `venv/bin/python server/pilot/manage.py submit_december_drafts AUTHOR_USERNAME`. At `/team/practices/`, record the educator and fluent Amharic decisions, approve both translations, and publish the universal Grades 1–4 card before goal-specific revisions. Save the pack version and approvals.
3. Export only the signing public key to the build machine. With `ECHO_CONTENT_SIGNING_KEY` set on the publishing host, run `openssl pkey -in "$ECHO_CONTENT_SIGNING_KEY" -pubout -outform DER -out practice-key.der`. Transfer the DER public key via the approved internal channel. Retain the same public key for updates to that APK.
4. Place the six files below under `$ECHO_RELEASE_ASSETS/pilot/` on the build machine. Fetch the published envelope from the same origin that the APK will use.

```text
pilot/practice-key.der
pilot/practice-pack.json
pilot/language.json
pilot/language.onnx
pilot/sound.json
pilot/sound.onnx
```

```bash
: "${ECHO_RELEASE_ASSETS:?Set the absolute path to the approved Android asset directory}"
: "${ECHO_PUBLIC_ORIGIN:?Set the verified HTTPS service origin without a trailing slash}"
curl --fail --silent --show-error \
    "$ECHO_PUBLIC_ORIGIN/api/v1/pilot/practices" \
    --output "$ECHO_RELEASE_ASSETS/pilot/practice-pack.json"
```

Check the pack signature, fallback coverage, and model hashes on the build machine.

```bash
python3.12 - "$ECHO_RELEASE_ASSETS/pilot" <<'PYASSETS'
from base64 import b64decode
from hashlib import file_digest
from itertools import product
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import json
import sys

assets = Path(sys.argv[1])
envelope = json.loads((assets / "practice-pack.json").read_text())
payload = b64decode(envelope["payload"], validate=True)
with TemporaryDirectory() as work:
    signature = Path(work) / "signature.der"
    signature.write_bytes(b64decode(envelope["signature"], validate=True))
    run(["openssl", "dgst", "-sha256", "-verify", str(assets / "practice-key.der"),
         "-keyform", "DER", "-signature", str(signature)], input=payload, check=True)
pack = json.loads(payload)
if pack["schema"] != 1 or pack["scope"] != "echo-december-primary" or pack["version"] < 1:
    raise SystemExit("Unexpected practice pack schema, scope, or version")
cards = pack["cards"]
if any(set(card["texts"]) != {"en", "am"} for card in cards):
    raise SystemExit("Practice text is missing a required translation")
for grade, subject in product(range(1, 5), ("Reading", "Mathematics", "Other")):
    if not any(grade in card["grades"] and subject in card["subjects"]
               and "all" in card["goals"] and "all" in card.get("lesson_languages", ["all"])
               for card in cards):
        raise SystemExit(f"No general practice for Grade {grade} {subject}")
print(f"Practice pack version {pack['version']}")

sound_labels = {"single_voice", "overlapping_voices", "no_voice", "indeterminate"}
for kind in ("language", "sound"):
    manifest = json.loads((assets / f"{kind}.json").read_text())
    with (assets / f"{kind}.onnx").open("rb") as model:
        digest = file_digest(model, "sha256").hexdigest()
    labels = manifest["labels"]
    if (manifest["schema"] != 1 or manifest["window_samples"] != 64000
            or digest != manifest["sha256"] or not 2 <= len(labels) <= 256
            or len(labels) != len(set(labels))):
        raise SystemExit(f"Invalid {kind} manifest or model hash")
    if kind == "language" and not {"am", "en"} <= set(labels):
        raise SystemExit("Language model lacks a required output")
    if kind == "sound" and set(labels) != sound_labels:
        raise SystemExit("Sound model labels differ from the runtime contract")
    print(f"{kind} SHA-256 {digest}")
PYASSETS
```

Record the model licenses, runtime, label order, thresholds, and versions used in device tests. A manifest and checksum confirm asset identity. Physical-device testing establishes that the model runs on a pilot phone. [Model contract](DECEMBER_PILOT_RELEASE.md#model-and-thresholds)

## 4. Build, sign, and verify the APK

From the repository root, after supplying the approved asset directory and HTTPS origin:

```bash
(cd edge/android && ./gradlew :app:testDebugUnitTest :app:lintRelease :app:assembleRelease \
    -PechoDecemberRelease=true \
    -PechoPilotModelRuntime=true \
    -PechoPilotAssets="$ECHO_RELEASE_ASSETS" \
    -PechoPilotEnvironment=live \
    -PechoResearchOrigin="$ECHO_PUBLIC_ORIGIN")
```

Check the APK’s version code against any prior signed teacher build before distributing an upgrade. The current Gradle source specifies `versionCode = 1`. For an upgrade, retain the authorized signing identity and increment the version code as needed. Rehearse an in-place update on a test device. Uninstalling a prior app can remove its encrypted recordings.

The current release build does not configure a Gradle signing key. Use the approved signing process. For local signing, set `ECHO_ANDROID_BUILD_TOOLS` to the absolute path of the installed build-tools version directory. Set `ECHO_APK_KEYSTORE` to the authorized keystore path and `ECHO_APK_KEY_ALIAS` to its alias. Let `apksigner` prompt privately for passwords.

```bash
: "${ECHO_ANDROID_BUILD_TOOLS:?Set the installed Android build-tools directory}"
: "${ECHO_APK_KEYSTORE:?Set the authorized signing keystore path}"
: "${ECHO_APK_KEY_ALIAS:?Set the authorized signing alias}"
: "${ECHO_SIGNED_APK:?Set the absolute release APK output path}"
tools="$ECHO_ANDROID_BUILD_TOOLS"
apk_dir=edge/android/app/build/outputs/apk/release
"$tools/zipalign" -f -P 16 4 "$apk_dir/app-release-unsigned.apk" "$apk_dir/app-release-aligned.apk"
"$tools/apksigner" sign --ks "$ECHO_APK_KEYSTORE" --ks-key-alias "$ECHO_APK_KEY_ALIAS" \
    --out "$ECHO_SIGNED_APK" "$apk_dir/app-release-aligned.apk"
"$tools/apksigner" verify --verbose --print-certs "$ECHO_SIGNED_APK"
"$tools/zipalign" -c -P 16 4 "$ECHO_SIGNED_APK"
shasum -a 256 "$ECHO_SIGNED_APK"
```

Record the APK SHA-256 and certificate SHA-256. Install this exact signed artifact on the phones used for acceptance. Check a fresh airplane-mode install for offline pack availability and run the actual local models on the lowest-memory phone.

## 5. Validate research and operations

- Use synthetic accounts and synthetic weekly summaries to verify an unauthorized role is denied, two schools see separate data, observation changes are attributed, an identical retry is deduplicated, a newer revision replaces the same summary, and withdrawal removes access and blocks later submissions. Check the signed pack endpoint, a tampered pack, and a staged withdrawal that reaches Android on its next app-open sync.
- After consent is recorded, issue individual v3 enrollment codes with `venv/bin/python server/pilot/manage.py issue_enrollment --schema-version 3`. Add `--school-roster-entry ID` only when the evidence authorizes teacher-linked school access. Send each code privately to its intended teacher. The code lasts 24 hours and the grant lasts 30 days.
- The [Echo December Pilot Operations dashboard](https://us.posthog.com/project/508615/dashboard/2429549) is configured for daily counts of accepted requests, duplicate retries, and failures. One separate synthetic capture event has verified the project token. The Django exporter still needs an end-to-end rehearsal against an authorized destination using a closed synthetic day with known counts.
- Preview with `venv/bin/python server/pilot/manage.py export_pilot_operations --date YYYY-MM-DD`. For the approved test delivery, load `ECHO_POSTHOG_PROJECT_TOKEN` privately and use `ECHO_POSTHOG_ORIGIN=https://us.i.posthog.com` and `ECHO_POSTHOG_APPROVED=yes` for the linked US Cloud project. Add `--send` and compare PostHog’s event payloads and chart totals to the preview. Before any scheduled field delivery, record provider approval, retention and IP handling. If a staging project is separate, keep the destination and its dashboard separate from field totals.

## 6. Decide, distribute, and support

| Evidence required before distribution | Record |
|---|---|
| Host and gateway, provider residency and retention, backup and deletion rehearsal | Host, approver, date, test result |
| School permissions, study consent, and chosen annotation access and deletion arrangement | Owner, signed decision, rehearsal result |
| Field pack and model readiness | Signed pack revision, content reviewers, model licenses and hashes, lowest-memory latency, peak RAM and battery result |
| Exact signed candidate and device acceptance | Git SHA, migration head, APK and certificate hashes, phone/OS/mic matrix, actual result for every case |
| Web, research and operational acceptance | School isolation, duplicate and corrected submissions, revocation, pack withdrawal, PostHog export result |
| December 4 advisor decision | Go/no-go, date, unresolved defects, support owner and teacher contact |

After a go decision, distribute the verified signed APK and the [bilingual teacher instructions](DECEMBER_PILOT_RELEASE.md#teacher-instructions) through the approved channel. Check the first Sunday reflection on December 6, then review service readiness, device issues, missing submissions, and withdrawals during the pilot.

For an incident, pause enrollment and distribution. Keep retention maintenance running. Withdraw a faulty published practice using the dashboard and verify the newer signed pack propagates. For an Android regression, ship a signed forward fix that preserves local recordings. Roll back server code only after verifying compatibility with the applied schema on staging. Keep withdrawal and expiry decisions in effect during recovery. The access-only backup omits research records and school roster and practice data. Document the separate approved recovery plan for those records and retain signed release packs and model artifacts in the authorized release store.
