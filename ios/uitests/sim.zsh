#!/bin/zsh
# Simulator QA of the DEV app (SimQAUITests): Settings sheet, appearances, library → meeting, PDF links. Never a phone.
#   zsh ios/uitests/sim.zsh [TestName|all]        env: SIM=<udid>   simulator (default: iPhone 17e D5252DEF…, else PMQA-16e)
#                                                      BUILD=1      rebuild the DEV simulator app first (ios/native/build_app.sh)
#                                                      OUT=<dir>    where the log, status.log and the xcresult go
# The system permission alerts that blocked the Settings sheet in the overnight run (matrix U4) cannot be granted
# from here (`simctl privacy` has no notifications), so the DEV app is launched with VOX_UITEST=1: it never asks (Dev.quiet).
# Holds the Mac mutex; refuses a physical device id. Leaves the demo meeting in the simulator's library only.
until mkdir ~/work/.maclock 2>/dev/null; do sleep 15; done; trap 'rmdir ~/work/.maclock' EXIT
ROOT=${0:A:h:h:h}; B=tw.com.pesi.primeminutes; T=${1:-all}; OUT=${OUT:-$ROOT/build-ios/sim-qa}; mkdir -p $OUT
PREF=D5252DEF-6145-4383-A33D-A9660C3104FA
SIM=${SIM:-$PREF}
if [[ $SIM == 00008* ]]; then echo "refusing: $SIM is a physical device; this runner is simulator-only"; exit 2; fi
if ! xcrun simctl list devices available | grep -q "$SIM"; then
  FB=$(xcrun simctl list devices available | grep -E "PMQA-16e|iPhone 16e" | head -1 | grep -oE '[0-9A-F]{8}(-[0-9A-F]{4}){3}-[0-9A-F]{12}')
  echo "simulator $SIM unavailable (no runtime for it on this Mac): using ${FB:?no fallback simulator}"; SIM=$FB
fi
echo "simulator: $(xcrun simctl list devices | grep "$SIM" | head -1 | sed 's/^ *//')"
xcrun simctl boot $SIM 2>/dev/null; xcrun simctl bootstatus $SIM -b >/dev/null
APP=$ROOT/build-ios/iphonesimulator-arm64/PrimeMinutes.app
if [[ -n $BUILD || ! -d $APP ]]; then (cd $ROOT && DEV=1 bash ios/native/build_app.sh iphonesimulator arm64 > $OUT/build.log 2>&1) || { echo "build failed: $OUT/build.log"; tail -5 $OUT/build.log; exit 1; }; fi
xcrun simctl terminate $SIM $B 2>/dev/null
xcrun simctl uninstall $SIM $B 2>/dev/null   # clean data: a queued job left by a failed run changes what the next one sees
xcrun simctl install $SIM $APP || exit 1
xcrun simctl privacy $SIM grant all $B >/dev/null 2>&1   # microphone, contacts, photos…; notifications: Dev.quiet
xcrun simctl privacy $SIM grant microphone $B >/dev/null 2>&1   # 'all' does not cover it on a fresh install (Xcode 27)
# One launch makes the data container, then the demo meeting goes into its library.
SIMCTL_CHILD_VOX_UITEST=1 xcrun simctl launch $SIM $B >/dev/null 2>&1; sleep 4; xcrun simctl terminate $SIM $B 2>/dev/null
D=$(xcrun simctl get_app_container $SIM $B data); mkdir -p "$D/Library/Application Support/sessions"
cp ${0:A:h}/fixtures/*.json "$D/Library/Application Support/sessions/" && echo "seeded $(ls ${0:A:h}/fixtures | wc -l | tr -d ' ') meeting(s)"
rm -f "$D/Documents/status.log"
R=$OUT/sim-$T-$(date +%H%M%S).xcresult; rm -rf $R
only=(-only-testing:PrimeMinutesUITests/SimQAUITests); [[ $T != all ]] && only=(-only-testing:PrimeMinutesUITests/SimQAUITests/$T)   # the other classes drive a phone (AirDrop, Mail, Contacts): run.zsh
cd ${0:A:h} && xcodebuild test -project PrimeMinutesUITests.xcodeproj -scheme PrimeMinutesUITests -destination "id=$SIM" $only \
  -test-timeouts-enabled YES -default-test-execution-time-allowance 240 -maximum-test-execution-time-allowance 360 \
  -resultBundlePath $R > $OUT/xcb-$T.log 2>&1
RC=$?
echo "xcodebuild exit $RC"
grep -a -E "error:|Test Case .*(passed|failed|skipped)|XCTAssert|failed -|\*\* TEST|Executed [0-9]+ test" $OUT/xcb-$T.log | head -40
cp "$D/Documents/status.log" $OUT/status-$T.log 2>/dev/null; grep -a "pdfcheck:" $OUT/status-$T.log 2>/dev/null | tail -2
# the PDF links verdict is part of the run: a missing or FAIL line fails it even when XCTest was happy
if [[ $T == all || $T == testPdfCheckHook ]]; then grep -a -q "pdfcheck: PASS" $OUT/status-$T.log 2>/dev/null || { echo "FAIL: no 'pdfcheck: PASS' in status.log"; RC=1; }; fi
O=$OUT/att-$T; rm -rf $O; mkdir -p $O; xcrun xcresulttool export attachments --path $R --output-path $O >/dev/null 2>&1 && echo "attachments: $O ($(ls $O | wc -l | tr -d ' '))"
exit $RC
