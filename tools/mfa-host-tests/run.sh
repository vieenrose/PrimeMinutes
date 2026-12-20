#!/bin/sh
# Host tests of the reader engine's portable C++ (no LiteRT, no device): per-token int8 KV writes of the
# split-cache engine, sampler parity with sampler_ref.py, SWA prefix-reuse guard, and the SamplerProfile v2.1
# controls (decode_ctl.cc) against lt_server_v2_1.py's logic (decode_ctl_ref.py).
set -e
here=$(cd "$(dirname "$0")" && pwd)
src="$here/../../app/src/main/cpp/mfa"
out=${TMPDIR:-/tmp}/mfa-host-tests
mkdir -p "$out"
${CXX:-g++} -std=c++17 -O2 -ffp-contract=off -fopenmp -I"$src" -I"$src/third_party" \
    "$here/test_mfa.cc" "$src/split_attn.cc" "$src/sampler.cc" "$src/decode_ctl.cc" -o "$out/test_mfa"
"$out/test_mfa" "$out/sampler_cases.json"
python3 -I "$here/sampler_ref.py" "$out/sampler_cases.json"
${CXX:-g++} -std=c++17 -O2 -ffp-contract=off -I"$src" "$here/test_decode_ctl.cc" "$src/decode_ctl.cc" -o "$out/test_decode_ctl"
python3 -I "$here/decode_ctl_ref.py" "$out/ctl_cases.txt"
"$out/test_decode_ctl" "$out/ctl_cases.txt"
