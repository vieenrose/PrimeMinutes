// gateb_host.c - Gate B against the PC reference binary itself: libmfa_main.so (the engine of lt_server_v2_1*.py) through its
// C API (mfa_open / mfa_prefill / mfa_step, as the server's ctypes calls), teacher-forced like gateb_cli.cc, raw logits in the
// app recorder's format (logit_rec.h, RPH1, top 64).
//   cc -O2 gateb_host.c -ldl -o gateb_host
//   gateb_host LIB WORK GRAPH REC_DIR(req_000.bin+json) OUT_DIR [steps=128] [threads=4] [cache]
#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef void* (*open_t)(const char*, const char*, int, int, const char*);
typedef int (*int_t)(void*);
typedef int (*prefill_t)(void*, const int*, int);
typedef const float* (*step_t)(void*, int, int);

static int cmpdesc_v; static const float* gL;
static int cmp(const void* a, const void* b) { int x = *(const int*)a, y = *(const int*)b; return gL[x] > gL[y] ? -1 : gL[x] < gL[y] ? 1 : (x < y ? -1 : x > y); }

int main(int argc, char** argv) {
    if (argc < 6) { fprintf(stderr, "usage: gateb_host LIB WORK GRAPH REC_DIR OUT_DIR [steps] [threads] [cache]\n"); return 2; }
    const int steps = argc > 6 ? atoi(argv[6]) : 128, threads = argc > 7 ? atoi(argv[7]) : 4, K = 64;
    void* L = dlopen(argv[1], RTLD_NOW); if (!L) { fprintf(stderr, "%s\n", dlerror()); return 1; }
    open_t o = (open_t)dlsym(L, "mfa_open"); int_t vf = (int_t)dlsym(L, "mfa_vocab");
    prefill_t pf = (prefill_t)dlsym(L, "mfa_prefill"); step_t st = (step_t)dlsym(L, "mfa_step");
    char p[4096]; snprintf(p, sizeof p, "%s/req_000.bin", argv[4]);
    FILE* f = fopen(p, "rb"); if (!f) return 1;
    char magic[4]; int32_t hdr[3]; if (fread(magic, 1, 4, f) != 4 || fread(hdr, 4, 3, f) != 3) return 1;
    int n = hdr[0]; int* ids = malloc(4 * n); if (fread(ids, 4, n, f) != (size_t)n) return 1; fclose(f);
    snprintf(p, sizeof p, "%s/req_000.json", argv[4]); f = fopen(p, "rb"); fseek(f, 0, SEEK_END); long sz = ftell(f); rewind(f);
    char* js = malloc(sz + 1); if (fread(js, 1, sz, f) != (size_t)sz) return 1; js[sz] = 0; fclose(f);
    char* q = strstr(js, "\"out\""); q = strchr(q, '['); int forced[8192], nf = 0;
    for (++q; *q && *q != ']' && nf < steps;) { forced[nf++] = (int)strtol(q, &q, 10); while (*q == ',' || *q == ' ') ++q; }
    void* E = o(argv[2], argv[3], 0, threads, argc > 8 ? argv[8] : ""); if (!E) { fprintf(stderr, "open failed\n"); return 1; }
    const int V = vf(E);
    if (pf(E, ids, n) < 0) return 1;
    snprintf(p, sizeof p, "%s/req_000.rph", argv[5]); FILE* w = fopen(p, "wb");
    int32_t h3[3] = {n, V, K}; fwrite("RPH1", 1, 4, w); fwrite(h3, 4, 3, w); fwrite(ids, 4, n, w);
    int* idx = malloc(4 * V); int tok = ids[n - 1], pos = n - 1;
    for (int g = 0; g < nf; ++g, ++pos) {
        const float* l = st(E, tok, pos); if (!l) return 1;
        uint64_t h = 1469598103934665603ULL; const unsigned char* b = (const unsigned char*)l;
        for (size_t i = 0; i < (size_t)V * 4; ++i) { h ^= b[i]; h *= 1099511628211ULL; }
        for (int i = 0; i < V; ++i) idx[i] = i;
        gL = l; qsort(idx, V, 4, cmp);
        int32_t hd[2] = {tok, pos}; fwrite(hd, 4, 2, w); fwrite(&h, 8, 1, w);
        float vals[64]; for (int i = 0; i < K; ++i) vals[i] = l[idx[i]];
        fwrite(idx, 4, K, w); fwrite(vals, 4, K, w);
        tok = forced[g];
    }
    fclose(w); fprintf(stderr, "gateb_host: prompt %d, %d steps\n", n, nf); return 0;
}
