#!/bin/bash
# Gate B: build gateb_cli (the REFERENCE engine source, HF Luigi/Prime6-mfa-engine src/) for an Android ABI, linked with the
# app's own libLiteRt.so, so the reference and the app run the same LiteRT/XNNPACK on the same ISA.
#   gateb_build.sh REF_SRC LITERT_SO_DIR ABI OUT [arm-march]
# REF_SRC: the reference src/ (mfa_engine.cc, i8_attn.cc, split_attn.cc, third_party/); LITERT_SO_DIR: app/build/litert/jni.
# arm64 default march: the reference's own (armv8.2-a+dotprod+fp16); pass armv8.2-a+dotprod for the app's.
set -e
REF=$1; LR=$2; ABI=$3; OUT=$4; MARCH=${5:-armv8.2-a+dotprod+fp16}
NDK=${NDK:-$HOME/Android/Sdk/ndk/29.0.14206865}
HERE=$(cd "$(dirname "$0")" && pwd); APPMFA=$HERE/../../app/src/main/cpp/mfa
case $ABI in arm64-v8a) TGT=aarch64-linux-android28; ARCH=-march=$MARCH;; x86_64) TGT=x86_64-linux-android28; ARCH=;; *) echo "abi?"; exit 2;; esac
CXX=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/clang++
mkdir -p $OUT
$CXX --target=$TGT -std=c++17 -O3 -fexceptions -fopenmp $ARCH -I$REF -I$REF/third_party -I$APPMFA \
    $HERE/gateb_cli.cc $REF/mfa_engine.cc $REF/i8_attn.cc $REF/split_attn.cc \
    -L$LR/$ABI -lLiteRt -fopenmp -static-openmp -llog -static-libstdc++ -o $OUT/gateb_cli
cp $LR/$ABI/libLiteRt.so $OUT/
echo built $OUT/gateb_cli
