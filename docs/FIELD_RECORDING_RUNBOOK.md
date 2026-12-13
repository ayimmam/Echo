# Field recording runbook — first live week (Monday 2026-12-14)

Goal: teachers record real lessons and receive approved feedback cards. Audio stays on the phone. No models and no research upload are needed for this.

**Go only if** the advisor's go/no-go record, school permissions and teacher consent are signed (see [DECEMBER_PILOT_RELEASE.md](DECEMBER_PILOT_RELEASE.md)). If not, run the same steps with adult test audio only.

## 1. Publish the cards (Fri–Sat)

1. On the publishing service: `python manage.py submit_december_drafts AUTHOR`.
2. At `/team/practices/`, record educator and Amharic review for each card, then publish the general practice first and the goal cards after. Publishing fails if Grades 1–4 × Reading/Mathematics/Other is not covered — fix coverage, don't bypass it.
3. Save the response of `GET /api/v1/pilot/practices` as `ASSETS/pilot/practice-pack.json` and the public key as `ASSETS/pilot/practice-key.der` (`openssl pkey -in PRIVATE.pem -pubout -outform DER -out practice-key.der`). `ASSETS` is a folder outside the repo.
4. Check it exactly as the phone will:

   ```sh
   python3 tools/release/verify_practice_pack.py ASSETS
   ```

## 2. Build and sign the field APK (Sat)

```sh
export ECHO_KEYSTORE_PATH=/secure/echo-release.jks ECHO_KEY_ALIAS=echo
export ECHO_KEYSTORE_PASSWORD=... ECHO_KEY_PASSWORD=...   # from the password manager, never committed
cd edge/android
./gradlew :app:testDebugUnitTest :app:assembleRelease \
  -PechoFieldRelease=true -PechoPilotAssets=/abs/ASSETS \
  -PechoPilotEnvironment=offline -PechoVersionCode=2 -PechoVersionName=1.1-field
# optional usability analytics: add ECHO_POSTHOG_KEY=phc_... to the environment (see docs/ANALYTICS.md)
cd ../.. && python3 tools/release/create_pilot_manifest.py \
  --apk edge/android/app/build/outputs/apk/release/app-release.apk --environment offline --output /abs/release/manifest.json
```

The build stops if the signed pack is missing. Keep the APK, manifest, pack and its version together in the release evidence folder (not in git).

For the live day-one build, use the same command with `-PechoPilotEnvironment=live`, `-PechoResearchOrigin=https://echo-synthetic-research.onrender.com` and the next version code. Leave the model runtime and PostHog off for this build. Share the signed APK privately with teachers and point them to `/teacher-setup/`. Use the original release signer for all later teacher APKs.

## 3. Install and check each phone (Sun)

On a fresh install, in airplane mode, with the teacher's K9/USB mic:

- [ ] The teacher chooses the app language and creates their own 4-digit PIN. The analytics question appears only in builds that include PostHog.
- [ ] Setup → class profile → mic check shows the external mic.
- [ ] Record 2 minutes, screen off for 30 s. Tap Stop, choose **Keep recording**, then Stop → **Stop and save**. Duration matches a stopwatch.
- [ ] Name the recording when asked; rename it from History.
- [ ] Play privately, drag the slider to the middle, use ±15 s; confirm language; choose a goal.
- [ ] A card appears in English and Amharic (not "no practice available"); save one rating.
- [ ] Leave Echo for over a minute; it asks for the PIN again.
- [ ] Delete the test lesson.
- [ ] Note phone model, Android version, free storage and battery on the release checklist.

## 4. During the week

- Teachers: Record → Stop and save → review and rate. Sunday: open Reflection and rate the weekly card.
- On the live build, offer research enrollment only after individual consent is recorded. The coordinator issues a one-time code and the teacher enters it under **Settings → Privacy & data**. See [the Render enrollment runbook](RENDER_LIVE_PILOT.md#7-enrollment-4-schools-8-teachers).
- Support checks daily: any failed save, missing mic, or phone below 1 GB free. Never ask a teacher to send audio.
- To withdraw a card: withdraw it on the dashboard and republish. Phones apply it on next open **only** in live builds; for offline builds, rebuild with the new pack and reinstall at the next visit.
