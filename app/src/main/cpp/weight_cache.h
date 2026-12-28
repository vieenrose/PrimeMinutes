// weight_cache.h - the XNNPACK weight cache files of the LiteRT graphs, shared by nemo/ and mfa/.
//
// What LiteRT 2.4.2 / 2.5.0 do with a cache file, measured on a Note10+ (docs/design/litert-weight-cache.md):
//   - written by another LiteRT version: opened without an error, then every weight is packed again in private memory
//     at each load (Prime6 v2: +1.8 GB, 16 s) and the file is never replaced -> the version is in the file name;
//   - its writer was killed: the part that is there may be adopted the same way -> built under a temporary name;
//   - the disk fills up while it is written: abort() -> room is checked before, never attempted without.
#pragma once

#include <fcntl.h>
#include <stdio.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <unistd.h>

#include <mutex>
#include <string>

// The LiteRT version of libLiteRt.so, from app/build.gradle.kts (host tools build against their own copy).
#ifndef LITERT_VERSION
#define LITERT_VERSION "host"
#endif

namespace weight_cache {

// Kept free besides the cache: the recording or the download that may be running.
constexpr unsigned long long kMargin = 256ull << 20;

inline unsigned long long size_of(const std::string& p) {
    struct stat st;
    return stat(p.c_str(), &st) == 0 ? (unsigned long long)st.st_size : 0;
}

inline bool ready(const std::string& cache) { return size_of(cache) > 0; }

// The cache of a graph that has no name of its own for it. Kotlin sweeps the other versions (WeightCaches.kt).
inline std::string beside(const std::string& tflite) { return tflite + ".litert-" LITERT_VERSION ".wcache"; }

// One build at a time in the process; look at ready() again once it is held.
inline std::mutex& build_lock() { static std::mutex m; return m; }

// A cache being built. Hand tmp() to LiteRT, then commit(); without commit() nothing is left behind, and a killed
// process leaves only the temporary file, which the next build removes.
class Build {
public:
    explicit Build(const std::string& cache) : cache_(cache), tmp_(cache + ".tmp") { unlink(tmp_.c_str()); }
    ~Build() { if (!done_) unlink(tmp_.c_str()); }
    Build(const Build&) = delete;
    Build& operator=(const Build&) = delete;

    const std::string& tmp() const { return tmp_; }

    // The packed weights are never larger than the graph that holds them.
    bool has_room(const std::string& tflite) const {
        struct statvfs v;
        const std::string::size_type s = cache_.rfind('/');
        if (statvfs(s == std::string::npos ? "." : cache_.substr(0, s).c_str(), &v) != 0) return true;
        return (unsigned long long)v.f_bavail * v.f_frsize >= size_of(tflite) + kMargin;
    }

    // Durable before it gets its name: a power cut must not leave a complete-looking file of zeros.
    bool commit() {
        const int fd = open(tmp_.c_str(), O_RDONLY);
        if (fd < 0) return false;
        const bool ok = fsync(fd) == 0 && size_of(tmp_) > 0;
        close(fd);
        done_ = ok && rename(tmp_.c_str(), cache_.c_str()) == 0;
        return done_;
    }

private:
    std::string cache_, tmp_;
    bool done_ = false;
};

}  // namespace weight_cache
