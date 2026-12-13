#!/usr/bin/env bash
# One-shot launch checks for the 14 Dec pilot build. Run from anywhere on the release Mac:
#   bash tools/launch/run_launch_checks.sh [all|code|android|server|python|models|apk]
# Logs go to .launch-logs/ in the repo (git-ignored via .git/info/exclude). No secrets are printed.
# Secrets come only from the environment: ECHO_POSTHOG_KEY, ECHO_KEYSTORE_*.
set -u
REPO="$(cd "$(dirname "$0")/../.." && pwd)"
LOGS="$REPO/.launch-logs"; mkdir -p "$LOGS"
WORK="${ECHO_LAUNCH_WORK:-$HOME/echo-launch}"; mkdir -p "$WORK"
ASSETS="${ECHO_ASSETS:-$HOME/echo-assets}"
ORIGIN="${ECHO_RESEARCH_ORIGIN:-}"
STEP="${1:-all}"
SUMMARY="$LOGS/summary.txt"
: > "$SUMMARY"

export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"

note() { echo "$*" | tee -a "$SUMMARY"; }
run() {  # run NAME command...
  local name="$1"; shift
  echo "== $name: $*" > "$LOGS/$name.log"
  if "$@" >> "$LOGS/$name.log" 2>&1; then note "PASS $name"; else note "FAIL $name (see .launch-logs/$name.log)"; fi
}

env_report() {
  {
    echo "date: $(date)"; echo "branch: $(git -C "$REPO" rev-parse --abbrev-ref HEAD) $(git -C "$REPO" rev-parse --short HEAD)"
    echo "macOS: $(sw_vers -productVersion 2>/dev/null) $(uname -m)"
    echo "JAVA_HOME exists: $([ -d "$JAVA_HOME" ] && echo yes || echo NO)"; "$JAVA_HOME/bin/java" -version 2>&1 | head -1
    echo "ANDROID_HOME exists: $([ -d "$ANDROID_HOME" ] && echo yes || echo NO)"; ls "$ANDROID_HOME/platforms" 2>/dev/null | tr '\n' ' '; echo
    echo "python3: $(command -v python3) $(python3 --version 2>&1)"
    for v in python3.12 python3.11; do command -v $v >/dev/null && echo "$v: $(command -v $v)"; done
    echo "assets dir: $ASSETS"; ls -la "$ASSETS/pilot" 2>/dev/null | awk '{print $5, $9}'
    echo "ECHO_POSTHOG_KEY set: $([ -n "${ECHO_POSTHOG_KEY:-}" ] && echo yes || echo no)"
    echo "ECHO_KEYSTORE_PATH set: $([ -n "${ECHO_KEYSTORE_PATH:-}" ] && echo yes || echo no)"
    echo "ECHO_RESEARCH_ORIGIN: ${ORIGIN:-<unset>}"
  } > "$LOGS/env.log" 2>&1
  note "INFO env written to .launch-logs/env.log"
}

pick_python() { for v in python3.12 python3.11 python3; do command -v $v >/dev/null && { echo $v; return; }; done; }

android() {
  cd "$REPO/edge/android" || return 1
  run android-tests-nomodel ./gradlew --no-daemon :app:testDebugUnitTest
  run android-tests-model ./gradlew --no-daemon :app:testDebugUnitTest -PechoPilotModelRuntime=true
  run android-lint-model ./gradlew --no-daemon :app:lintDebug -PechoPilotModelRuntime=true
  run android-assemble-model ./gradlew --no-daemon :app:assembleDebug -PechoPilotModelRuntime=true
}

server() {
  local py; py=$(pick_python)
  [ -d "$WORK/venv-server" ] || $py -m venv "$WORK/venv-server"
  run server-pip "$WORK/venv-server/bin/pip" install -q -r "$REPO/server/pilot/requirements.txt"
  cd "$REPO/server/pilot" || return 1
  local P="$WORK/venv-server/bin/python"
  run server-check $P manage.py check
  run server-migrations $P manage.py makemigrations --check --dry-run
  run server-tests $P manage.py test research
}

python_suites() {
  cd "$REPO" || return 1
  local P="$WORK/venv-server/bin/python"; [ -x "$P" ] || P=$(pick_python)
  run py-indicators $P -m unittest discover -s indicators-core/python/tests
  for d in server/tests tests/demo tests/infrastructure; do
    [ -d "$d" ] && run "py-$(echo $d | tr / -)" $P -m unittest discover -s "$d"
  done
  run py-secret-guard bash tools/ci/secret_guard.sh
}

models() {
  local py; py=$(pick_python)
  [ -d "$WORK/venv-ml" ] || $py -m venv "$WORK/venv-ml"
  local P="$WORK/venv-ml/bin/python"
  run ml-pip "$WORK/venv-ml/bin/pip" install -q -r "$REPO/ml/export/requirements-export.txt"
  mkdir -p "$ASSETS/pilot"
  if [ -f "$ASSETS/pilot/sound.json" ]; then note "SKIP ml-export-sound (exists; set ECHO_REEXPORT=1 to redo)"; [ -n "${ECHO_REEXPORT:-}" ] && run ml-export-sound $P "$REPO/ml/export/export_sound_pyannote.py" --out "$ASSETS/pilot" --cache "$WORK/model-cache" --force
  else run ml-export-sound $P "$REPO/ml/export/export_sound_pyannote.py" --out "$ASSETS/pilot" --cache "$WORK/model-cache" --force; fi
  if [ -f "$ASSETS/pilot/language.json" ] && [ -z "${ECHO_REEXPORT:-}" ]; then note "SKIP ml-export-language (exists)"
  else run ml-export-language $P "$REPO/ml/export/export_language_voxlingua.py" --out "$ASSETS/pilot" --cache "$WORK/model-cache" --force; fi
  run ml-verify $P "$REPO/ml/export/verify_pilot_models.py" "$ASSETS"
}

apk() {  # signed live release with models; needs pack in $ASSETS/pilot, keystore env, PostHog key, origin
  cd "$REPO/edge/android" || return 1
  [ -n "$ORIGIN" ] || { note "FAIL apk: set ECHO_RESEARCH_ORIGIN=https://<render host>"; return 1; }
  local vc="${ECHO_VERSION_CODE:-11}"
  run apk-release ./gradlew --no-daemon :app:testDebugUnitTest :app:assembleRelease \
    -PechoPilotEnvironment=live -PechoResearchOrigin="$ORIGIN" \
    -PechoPilotModelRuntime=true -PechoDecemberRelease=true -PechoFieldRelease=true \
    -PechoPilotAssets="$ASSETS" -PechoPosthogHost=https://eu.i.posthog.com \
    -PechoVersionCode="$vc" -PechoVersionName="1.1-pilot"
  local out="$REPO/edge/android/app/build/outputs/apk/release"
  ls -la "$out" >> "$LOGS/apk-release.log" 2>&1
  shasum -a 256 "$out"/*.apk >> "$LOGS/apk-release.log" 2>&1
}

env_report
case "$STEP" in
  all) android; server; python_suites; models ;;
  code) android; server; python_suites ;;
  android) android ;;
  server) server ;;
  python) python_suites ;;
  models) models ;;
  apk) apk ;;
  *) echo "unknown step $STEP"; exit 2 ;;
esac
note "DONE $(date)"
cat "$SUMMARY"
