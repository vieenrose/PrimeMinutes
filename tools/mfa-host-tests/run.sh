#!/bin/sh
# Host tests of the reader engine's portable C++ (no LiteRT, no device): i8 attention in both KV
# modes, sampler parity with sampler_ref.py, SWA prefix-reuse guard.
set -e
here=$(cd "$(dirname "$0")" && pwd)
src="$here/../../app/src/main/cpp/mfa"
out=${TMPDIR:-/tmp}/mfa-host-tests
mkdir -p "$out"
${CXX:-g++} -std=c++17 -O2 -fopenmp -DI8_ATTN_CORE_ONLY -I"$src" \
    "$here/test_mfa.cc" "$src/i8_attn.cc" "$src/sampler.cc" -o "$out/test_mfa"
"$out/test_mfa" "$out/sampler_cases.json"
python3 -I "$here/sampler_ref.py" "$out/sampler_cases.json"
