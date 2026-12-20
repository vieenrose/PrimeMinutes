// gateb_cli.cc - Gate B of the RC2 parity work (item 164): the REFERENCE mfa::Engine (HF Luigi/Prime6-mfa-engine src/, the
// engine behind the PC reference's libmfa_main.so) teacher-forced on a part's prompt, its raw logits written in the format of
// the app's recorder (app/src/main/cpp/mfa/logit_rec.h), so `cmp` tells whether the app's engine computes the same bits on
// the same ISA. Built with the reference src/ (gateb_build.sh), linked with the app's own libLiteRt.so.
//   gateb_cli DIR MAIN REQ_000.json-or-ids OUT_DIR [steps=128] [threads=4] [weight_cache] [ctx=32768]
// The prompt and the forced tokens come from a Gate A recording (req_000.bin: prompt; req_000.json "out": the reference's tokens).
#include <stdio.h>
#include <stdlib.h>

#include <fstream>
#include <sstream>
#include <string>
#include <vector>

#include "logit_rec.h"
#include "mfa_engine.h"

static std::vector<int> ints_after(const std::string& s, const std::string& key) {   // the int list after "key": [ (or "key": "[)
    std::vector<int> v;
    size_t p = s.find("\"" + key + "\"");
    if (p == std::string::npos) return v;
    p = s.find('[', p);
    const size_t e = s.find(']', p);
    std::istringstream is(s.substr(p + 1, e - p - 1));
    std::string tok;
    while (std::getline(is, tok, ',')) v.push_back(atoi(tok.c_str()));
    return v;
}

int main(int argc, char** argv) {
    if (argc < 5) { fprintf(stderr, "usage: gateb_cli DIR MAIN REC_DIR(req_000.bin+json) OUT_DIR [steps] [threads] [cache] [ctx]\n"); return 2; }
    const std::string rec = argv[3], out = argv[4];
    const int steps = argc > 5 ? atoi(argv[5]) : 128, threads = argc > 6 ? atoi(argv[6]) : 4, ctx = argc > 8 ? atoi(argv[8]) : 32768;
    // prompt: the header of req_000.bin
    FILE* f = fopen((rec + "/req_000.bin").c_str(), "rb");
    if (!f) { fprintf(stderr, "no %s/req_000.bin\n", rec.c_str()); return 1; }
    char magic[4]; int32_t hdr[3];
    if (fread(magic, 1, 4, f) != 4 || fread(hdr, 4, 3, f) != 3) return 1;
    std::vector<int32_t> p32(hdr[0]);
    if (fread(p32.data(), 4, hdr[0], f) != (size_t)hdr[0]) return 1;
    fclose(f);
    std::vector<int> ids(p32.begin(), p32.end());
    std::ifstream jf(rec + "/req_000.json"); std::stringstream ss; ss << jf.rdbuf();
    std::vector<int> forced = ints_after(ss.str(), "out");
    if ((int)forced.size() > steps) forced.resize(steps);
    try {
        mfa::Engine e(argv[1], argv[2], ctx, threads, argc > 7 ? argv[7] : "", 0);
        mfa::LogitRecorder r(out);
        r.begin(ids, e.vocab());
        e.prefill_prefix(ids);   // ids[0, n-1): the app's generate() prefills the same span, then feeds ids[n-1] in the first step
        int tok = ids.back(), pos = (int)ids.size() - 1;
        for (size_t g = 0; g < forced.size(); ++g, ++pos) {
            const float* l = e.step(tok, pos);
            r.step(tok, pos, l, e.vocab());
            tok = forced[g];
        }
        r.close();
        fprintf(stderr, "gateb: prompt %zu, %zu steps -> %s/req_000.rph\n", ids.size(), forced.size(), out.c_str());
    } catch (std::exception& ex) { fprintf(stderr, "error: %s\n", ex.what()); return 1; }
}
