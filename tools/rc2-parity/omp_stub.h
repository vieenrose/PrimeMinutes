// omp_stub.h - Gate B on iOS (no OpenMP runtime): the reference i8_attn.cc built serial. Its OpenMP loops write disjoint
// outputs, so the serial build computes the same bits as a threaded one (and as the app's GCD port, ios/native/mfa/par.h).
#pragma once
#ifndef _OPENMP
static inline int omp_get_max_threads() { return 1; }
static inline int omp_get_thread_num() { return 0; }
#endif
