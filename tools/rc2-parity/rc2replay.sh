#!/bin/bash
# Gate A (item 164): replay the reference logits on one Android device (Rc2ParityTest#parts -e replay), then compare_replay.py.
# usage: [ONLINE=1] rc2replay.sh SERIAL APKDIR OUTNAME  — Gate A: install, stage the recorded logits, replay the 7 parts (post-hoc, or as the lane with ONLINE=1), pull the outputs
S=$1; A=$2; O=$3; P=studio.primeminutes.androidtest; D=/data/data/$P/files/rc2
REPLAY=${REPLAY:-$HOME/pm/replay}; RESULTS=${RESULTS:-$HOME/pm/replay_out}   # the recordings (mkreplayjobs.py: jobs_replay.json inside), where the outputs go
adb -s $S install -r $A/app/build/outputs/apk/debug/app-debug.apk && adb -s $S install -r $A/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk || exit 1
adb -s $S shell "rm -rf /data/local/tmp/replay; mkdir -p /data/local/tmp/replay"; adb -s $S push $REPLAY/. /data/local/tmp/replay/ >/dev/null || exit 1
adb -s $S shell "chmod -R a+rX /data/local/tmp/replay; run-as $P rm -rf files/rc2/replay; run-as $P cp -r /data/local/tmp/replay files/rc2/replay; run-as $P ls files/rc2/replay"
adb -s $S shell am instrument -w -e class studio.primeminutes.Rc2ParityTest#parts -e dir $D -e jobs $D/replay/jobs_replay.json -e out $D/$O -e replay $D/replay -e forced 0 ${ONLINE:+-e online 1} $P.test/androidx.test.runner.AndroidJUnitRunner
mkdir -p $RESULTS/$O; cd $RESULTS/$O
for f in $(adb -s $S shell "run-as $P ls files/rc2/$O" | tr -d "\r"); do adb -s $S shell "run-as $P cat files/rc2/$O/$f" > $f; done
echo REPLAY_DONE $(ls | wc -l)
