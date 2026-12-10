#!/usr/bin/env bash
# Run the instrumented suite on a real device WITHOUT touching an installed release build.
#
#   scripts/test-on-device.sh [adb-serial] [--minify] [-- extra am instrument args]
#
# The problem this solves: instrumented tests need a debug-signed studio.primeminutes, and Android
# refuses to install that over a release-signed one. Gradle's connectedAndroidTest resolves the
# clash by UNINSTALLING first, which deletes the session library and every downloaded model.
#
# So this installs under its own application id (-PisolatedTestId -> studio.primeminutes.androidtest),
# which coexists with the real app. Two details make that work:
#   * androidTestImplementation of compose ui-test-manifest — with a suffixed id the Compose
#     rules launch ComponentActivity from the TEST package, so it must be declared there too.
#   * we install and instrument against ONE serial, so Gradle can't fan out to every device.
#
# The isolated app has its own storage: it re-downloads models (~1.7 GB) on first run and cannot
# see the real app's sessions. That is the point — nothing of the user's is read or written.
#
# This runs a DEBUG build (debug minify keeps studio.primeminutes.**), so it misses R8 bugs in our
# own code. Before a release, also launch-smoke `./gradlew assembleRelease -PreleaseSmoke` (the
# real release R8 rules, same .androidtest id, debug-signed; not instrumentable).
#
# --minify closes that gap for the instrumented suite: the app APK goes through R8 with the RELEASE
# keep rules plus the test-only keeps in app/proguard-debug-tests.pro, so an R8 bug that only shows
# up once names are rewritten is caught on the phone instead of in the release. Three things about
# it, two of which are already paid for with a device run:
#   * -PminifyDebug minifies the TEST APK as well as the app: both minifyDebugWithR8 and
#     minifyDebugAndroidTestWithR8 are in the task graph for any invocation carrying the property
#     (./gradlew :app:assembleDebugAndroidTest -PminifyDebug --dry-run shows them). The fix for the
#     build that died on androidx.test's compile-time-only errorprone annotations (item 124 §6) is
#     therefore app/proguard-android-test.pro via testProguardFiles — not a way of grouping tasks.
#   * R8 shrinks classes the app itself never uses that the tests do reach by name — the test APK
#     links against the app's copy of Compose, the Kotlin stdlib, androidx.collection and
#     androidx.tracing. app/proguard-debug-tests.pro keeps those; when they were missing, every
#     createComposeRule() class died with NoClassDefFoundError …InfiniteAnimationPolicy$DefaultImpls
#     on both test phones while the app itself ran fine (items 124 / 140).
#   * so the build is checked BEFORE the phone is touched: scripts/r8-test-refs-check.py compares the
#     minified app against the same debug build without R8 and fails if a class the suite references
#     disappeared. The unminified build below exists only to give it that baseline.
# The route deliberately NOT taken: "run the UI classes unminified" (build the app with
# -PminifyDebug, then assembleDebugAndroidTest WITHOUT the property, which leaves the test APK
# unminified — 3202 classes instead of 2445). That is the fallback if a keep rule is ever shown to
# hide a real failure, because it stops testing the shipping shrink at all; here the keeps are debug-
# only and the check above bounds what they may hide, so the minified run is worth having.
# Whether the suite actually passes minified still needs the phone: this machine has no device, so
# the ClassNotFound fix is verified as far as "the app still supplies what the tests name".
#
# "Unable to resolve activity …" — two DIFFERENT causes, do not confuse them:
#
#   1. On the x86_64 EMULATOR, createComposeRule() tests (AddSourceSheetTest, SourceSheetsTest,
#      UiComponentsTest, SettingsContentTest …) fail under the suffixed id looking for
#      <testpkg>/androidx.activity.ComponentActivity. Adding ui-test-manifest as an androidTest
#      dependency and declaring the activity in an androidTest manifest both failed to fix it.
#      This does NOT reproduce on a real device: all four classes pass here on a Boox (API 30).
#
#   2. After ANY class crashes, Android marks the app package "stopped" and excludes it from
#      intent and provider resolution, so every later class that launches an activity or touches
#      the FileProvider fails the same way — a cascade with nothing wrong in those classes. The
#      loop below clears the flag by launching the app after a crash.
set -euo pipefail

# --minify can sit anywhere before the "--" separator; everything after "--" goes to am instrument.
MINIFY=0 ARGS=()
for arg in "$@"; do
  if [ "$arg" = --minify ]; then MINIFY=1; else ARGS+=("$arg"); fi
done
set -- ${ARGS[@]+"${ARGS[@]}"}

SERIAL="${1:-}"
[ $# -gt 0 ] && shift || true
[ "${1:-}" = "--" ] && shift || true

ADB="${ADB:-$HOME/Android/Sdk/platform-tools/adb}"
APP_ID=studio.primeminutes.androidtest   # -PisolatedTestId suffixes the real id with .androidtest
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

if [ -z "$SERIAL" ]; then
  mapfile -t devices < <("$ADB" devices | awk '/\tdevice$/{print $1}')
  [ "${#devices[@]}" -eq 1 ] || {
    echo "error: specify a serial — found ${#devices[@]} devices:" >&2
    printf '  %s\n' "${devices[@]:-<none>}" >&2; exit 1; }
  SERIAL="${devices[0]}"
fi

# arm64 is the shipping ABI; emulators need x86_64. Pick from the device itself.
ABI="$("$ADB" -s "$SERIAL" shell getprop ro.product.cpu.abi | tr -d '\r')"
echo ">> device $SERIAL ($ABI)"

APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
TEST_APK="$ROOT/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
if [ "$MINIFY" = 1 ]; then
  # Baseline first: the same debug variant without R8, kept only so the check below can tell "R8
  # removed it" apart from "nothing ever provided it". A failing check stops here — before anything
  # is installed, so a phone is never wired up to find out.
  WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
  echo ">> building the unminified baseline (input for the R8 reference check)"
  "$ROOT/gradlew" -p "$ROOT" :app:assembleDebug -PisolatedTestId -PprimeminutesAbi="$ABI"
  cp "$APK" "$WORK/app-debug-unminified.apk"
  echo ">> building the R8-minified app and instrumentation APKs (-PminifyDebug minifies both)"
  "$ROOT/gradlew" -p "$ROOT" :app:assembleDebug :app:assembleDebugAndroidTest \
    -PisolatedTestId -PminifyDebug -PprimeminutesAbi="$ABI"
  echo ">> checking the minified app still supplies every class the suite references"
  python3 "$ROOT/scripts/r8-test-refs-check.py" "$WORK/app-debug-unminified.apk" "$APK" "$TEST_APK"
else
  "$ROOT/gradlew" -p "$ROOT" :app:assembleDebug :app:assembleDebugAndroidTest \
    -PisolatedTestId -PprimeminutesAbi="$ABI"
fi

# The isolated app may already be in use for manual testing (its sessions and ~1.7 GB of models):
# keep it afterwards if it was there before this run.
had_app=$("$ADB" -s "$SERIAL" shell pm list packages studio.primeminutes.androidtest | grep -cx 'package:studio.primeminutes.androidtest' || true)
echo ">> installing (alongside any release build)"
"$ADB" -s "$SERIAL" install -r -t "$APK" >/dev/null
"$ADB" -s "$SERIAL" install -r -t "$TEST_APK" >/dev/null

# Seed models the tests would otherwise DOWNLOAD onto the device. Worth doing: several classes
# provision what they need rather than skipping (ActionItemExtractorTest calls ensureLlmModel), and
# a 2.6 GB summarizer over a tablet's wifi does not finish inside the 20-minute test timeout — the
# class then fails on TestTimedOutException, which looks like a product bug and is not one.
# Point PRIMEMINUTES_SEED_MODELS at a directory laid out like the app's files/models:
#   nemo/{x-asr-zh-en-q8_0.gguf,nemotron-3-diarization-q8_0.gguf,.revision}
#   qwen35-gguf/...   (the summarizer; see LlmRegistry)
# nemo/.revision must hold ModelManager's NEMO_REVISION, or the app re-downloads over the seed.
if [ -n "${PRIMEMINUTES_SEED_MODELS:-}" ] && [ -d "$PRIMEMINUTES_SEED_MODELS" ]; then
  echo ">> seeding models from $PRIMEMINUTES_SEED_MODELS (skips the on-device download)"
  "$ADB" -s "$SERIAL" shell "rm -rf /data/local/tmp/primeminutes-seed && mkdir -p /data/local/tmp/primeminutes-seed"
  "$ADB" -s "$SERIAL" push "$PRIMEMINUTES_SEED_MODELS/." /data/local/tmp/primeminutes-seed >/dev/null
  "$ADB" -s "$SERIAL" shell "run-as ${APP_ID} sh -c 'mkdir -p files/models && cp -r /data/local/tmp/primeminutes-seed/. files/models/'"
  "$ADB" -s "$SERIAL" shell "rm -rf /data/local/tmp/primeminutes-seed"
fi

# Boox (and other aggressively-managed devices) DISABLE a package after it crashes: the state shows
# up as `enabled=3` in `dumpsys package <pkg> | grep 'User 0:'`. A disabled package's components
# cannot be launched, so ActivityScenario fails with "Unable to find explicit activity class …
# InstrumentationActivityInvoker$EmptyActivity" or "Unable to resolve activity", and EVERY
# activity-based class fails for a reason that has nothing to do with the code. Re-enable both
# packages before each run — cheap, and it turns a full red suite back green.
"$ADB" -s "$SERIAL" shell pm enable "$APP_ID" >/dev/null 2>&1 || true
"$ADB" -s "$SERIAL" shell pm enable "$APP_ID.test" >/dev/null 2>&1 || true

echo ">> running the suite (models not seeded above are downloaded on first use — slow)"
# Per class, not one big run: a test that gets OOM-killed takes the whole instrumentation with it
# (the runner dies, and every class after it silently never reports). Isolating them means one
# crash costs one class. Pass -e class ... yourself to run a single one.
RUNNER=studio.primeminutes.androidtest.test/androidx.test.runner.AndroidJUnitRunner
if [ $# -gt 0 ]; then
  "$ADB" -s "$SERIAL" shell am instrument -w -r "$@" "$RUNNER"
else
  # Enumerate DECLARED class names, not filenames: LlmEngineTest.kt declares TextGenTest, and a
  # filename-derived list silently never ran it while reporting a phantom ClassNotFoundException
  # failure for the file's name. Only files that actually contain @Test are considered.
  CLASSES=$(grep -l '@Test' "$ROOT"/app/src/androidTest/java/studio/primeminutes/*.kt \
    | xargs -r grep -hoP '^\s*class\s+\K\w+' | sort -u)
  pass=0; fail=0; crash=0
  for c in $CLASSES; do
    printf '\n=== %s ===\n' "$c"
    out=$("$ADB" -s "$SERIAL" shell am instrument -w -r -e class "studio.primeminutes.$c" "$RUNNER" 2>&1) || true
    echo "$out" | grep -E '^(OK|FAILURES|Tests run|INSTRUMENTATION_RESULT: shortMsg)' || true
    if echo "$out" | grep -q 'Process crashed'; then
      crash=$((crash+1))
      # A crash leaves the app package FORCE-STOPPED, and Android excludes stopped packages from
      # intent/provider resolution — every later class that launches an activity or touches the
      # FileProvider then fails with "Unable to resolve activity", which looks like a real failure
      # and is not. Launching the app clears the stopped flag so the next class starts clean.
      # A crash can leave the package DISABLED (Boox) or merely stopped. Re-enable both and wake
      # the app; do NOT force-stop afterwards, that would re-set the flag we are clearing.
      "$ADB" -s "$SERIAL" shell pm enable "$APP_ID" >/dev/null 2>&1 || true
      "$ADB" -s "$SERIAL" shell pm enable "$APP_ID.test" >/dev/null 2>&1 || true
      "$ADB" -s "$SERIAL" shell monkey -p "$APP_ID" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true
      sleep 3
    elif echo "$out" | grep -q '^FAILURES'; then fail=$((fail+1))
    else pass=$((pass+1)); fi
  done
  printf '\n>> classes: %d clean, %d with failures, %d crashed\n' "$pass" "$fail" "$crash"
fi

# Clean up so the isolated copy's models do not sit on the device forever.
echo ">> uninstalling the isolated test build"
"$ADB" -s "$SERIAL" uninstall studio.primeminutes.androidtest.test >/dev/null 2>&1 || true
if [ "$had_app" = 0 ]; then
  "$ADB" -s "$SERIAL" uninstall studio.primeminutes.androidtest >/dev/null 2>&1 || true
else
  echo ">> kept studio.primeminutes.androidtest (installed before this run, with its data)"
fi
echo ">> done — the installed release build was never touched"
