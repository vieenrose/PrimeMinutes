#!/bin/bash
# Gate B on Apple silicon: gateb_cli (the REFERENCE engine source) for the iOS simulator (or a device), linked with the app's
# own CLiteRTLM.framework (stock LiteRT), run with `xcrun simctl spawn <udid> OUT/gateb_cli ...` next to the app's
# VOX_RC2PARITY=gateb run.   gateb_build_ios.sh REF_SRC IOS_NATIVE_MFA OUT [iphonesimulator|iphoneos]
# REF_SRC: the reference src/; IOS_NATIVE_MFA: ios/native/mfa (logit_rec.h, third_party/ LiteRT headers).
set -e
REF=$1; M=$2; OUT=$3; SDK=${4:-iphonesimulator}
HERE=$(cd "$(dirname "$0")" && pwd)
FW=$HOME/work/cl/CLiteRTLM.xcframework/$([ $SDK = iphonesimulator ] && echo ios-arm64-simulator || echo ios-arm64)
MIN=$([ $SDK = iphonesimulator ] && echo -mios-simulator-version-min=17.0 || echo -miphoneos-version-min=17.0)
mkdir -p $OUT
CC="xcrun --sdk $SDK clang++ -O3 -std=c++17 -fexceptions -Wno-unknown-pragmas -arch arm64 -isysroot $(xcrun --sdk $SDK --show-sdk-path) $MIN -I$REF -I$M -I$M/third_party"
# no OpenMP runtime on iOS: i8_attn.cc serial (omp_stub.h), split_attn.cc has its own fallback
$CC -c $REF/i8_attn.cc -include $HERE/omp_stub.h -o $OUT/i8_attn.o
for f in $HERE/gateb_cli.cc $REF/mfa_engine.cc $REF/split_attn.cc; do $CC -c $f -o $OUT/$(basename $f .cc).o; done
$CC $OUT/*.o -F$FW -framework CLiteRTLM -Wl,-rpath,$FW -o $OUT/gateb_cli
echo built $OUT/gateb_cli
