// Parallel loops for the custom attention ops (PM, iOS). The Android sources use OpenMP; Apple's
// SDK has none, so the OpenMP loops are rewritten onto these libdispatch fan-outs with the same
// schedules: contiguous chunks (static) or a shared task counter (dynamic). par_dynamic_t also
// passes the worker index (0..nth-1, the omp_get_thread_num() of the original) for per-thread scratch.
#pragma once
#include <algorithm>
#include <atomic>
#include <thread>
#ifdef _OPENMP
#include <omp.h>
inline int par_max_threads() { return omp_get_max_threads(); }
template <class F> inline void par_static(int nth, int n, F f) {
#pragma omp parallel for schedule(static) num_threads(nth)
  for (int i = 0; i < n; ++i) f(i);
}
template <class F> inline void par_dynamic(int nth, int n, F f) {
#pragma omp parallel for schedule(dynamic) num_threads(nth)
  for (int i = 0; i < n; ++i) f(i);
}
template <class F> inline void par_dynamic_t(int nth, int n, F f) {
#pragma omp parallel for schedule(dynamic) num_threads(nth)
  for (int i = 0; i < n; ++i) f(i, omp_get_thread_num());
}
#elif defined(__APPLE__)
#include <dispatch/dispatch.h>
inline int par_max_threads() { return (int)std::max(1u, std::thread::hardware_concurrency()); }
template <class F> inline void par_static(int nth, int n, F f) {
  nth = std::max(1, std::min(nth, n));
  if (nth == 1) { for (int i = 0; i < n; ++i) f(i); return; }
  F* fp = &f;
  dispatch_apply((size_t)nth, dispatch_get_global_queue(QOS_CLASS_USER_INTERACTIVE, 0), ^(size_t t) {
    const int a = (int)((long long)n * t / nth), b = (int)((long long)n * (t + 1) / nth);
    for (int i = a; i < b; ++i) (*fp)(i);
  });
}
template <class F> inline void par_dynamic_t(int nth, int n, F f) {
  nth = std::max(1, std::min(nth, n));
  if (nth == 1) { for (int i = 0; i < n; ++i) f(i, 0); return; }
  std::atomic<int> next{0};
  std::atomic<int>* const np = &next;
  F* fp = &f;
  dispatch_apply((size_t)nth, dispatch_get_global_queue(QOS_CLASS_USER_INTERACTIVE, 0), ^(size_t t) {
    for (int i; (i = np->fetch_add(1)) < n;) (*fp)(i, (int)t);
  });
}
template <class F> inline void par_dynamic(int nth, int n, F f) {
  par_dynamic_t(nth, n, [&](int i, int) { f(i); });
}
#else
inline int par_max_threads() { return 1; }
template <class F> inline void par_static(int, int n, F f) { for (int i = 0; i < n; ++i) f(i); }
template <class F> inline void par_dynamic(int, int n, F f) { for (int i = 0; i < n; ++i) f(i); }
template <class F> inline void par_dynamic_t(int, int n, F f) { for (int i = 0; i < n; ++i) f(i, 0); }
#endif
