#!/bin/bash
# Gate B (item 164): reference engine (gateb_cli) vs the app engine (Rc2ParityTest#gateb), same device, same prompt, same forced tokens.
# usage: gateb_run.sh SERIAL ABI SIDS(comma) STEPS — Gate B on one device: the reference CLI and the app engine, same prompt, same forced tokens
S=$1; ABI=$2; SIDS=$3; N=${4:-128}; P=studio.primeminutes.androidtest; D=/data/data/$P/files
GATEB=${GATEB:-$HOME/pm/gateb}; RESULTS=${RESULTS:-$HOME/pm/gateb_out}   # gateb_build.sh outputs (<abi>/gateb_cli + libLiteRt.so), where the .rph go
adb -s $S shell rm -rf /data/local/tmp/gateb; adb -s $S push $GATEB/$ABI /data/local/tmp/gateb >/dev/null
adb -s $S shell "chmod -R a+rX /data/local/tmp/gateb; run-as $P rm -rf files/gateb; run-as $P mkdir -p files/gateb/ref files/gateb/app; run-as $P cp /data/local/tmp/gateb/gateb_cli /data/local/tmp/gateb/libLiteRt.so files/gateb/; run-as $P chmod 755 files/gateb/gateb_cli"
for sid in ${SIDS//,/ }; do
  adb -s $S shell "run-as $P mkdir -p files/gateb/ref/$sid; run-as $P sh -c \"cd $D/gateb && LD_LIBRARY_PATH=$D/gateb ./gateb_cli $D/rc2 $D/rc2/optC_phaseB_opd80_main.tflite $D/rc2/replay/$sid $D/gateb/ref/$sid $N 4 $D/gateb/wcache.bin\"" 2>&1 | tail -n 2
done
[ -n "$SKIP_APP" ] || adb -s $S shell am instrument -w -e class studio.primeminutes.Rc2ParityTest#gateb -e dir $D/rc2 -e jobs $D/rc2/replay/jobs_replay.json -e replay $D/rc2/replay -e out $D/gateb/app -e only $SIDS -e steps $N $P.test/androidx.test.runner.AndroidJUnitRunner | tail -n 2
mkdir -p $RESULTS/$S; cd $RESULTS/$S
for sid in ${SIDS//,/ }; do for w in ref app; do mkdir -p $w/$sid; adb -s $S shell "run-as $P cat files/gateb/$w/$sid/req_000.rph" > $w/$sid/req_000.rph; done
  echo "$sid ref $(md5sum < ref/$sid/req_000.rph | cut -c1-12) $(stat -c%s ref/$sid/req_000.rph)  app $(md5sum < app/$sid/req_000.rph | cut -c1-12) $(stat -c%s app/$sid/req_000.rph)"; done
echo GATEB_DONE
