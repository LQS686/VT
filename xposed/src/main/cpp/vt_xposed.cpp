#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <dirent.h>
#include <elf.h>
#include <fcntl.h>
#include <limits.h>
#include <link.h>
#include <signal.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <time.h>
#include <unwind.h>
#include <unistd.h>

#include <atomic>
#include <cstdarg>
#include <cstdlib>

#include <cstdint>
#include <cstring>
#include <cstdio>
#include <map>
#include <unordered_map>
#include <mutex>
#include <string>
#include <string_view>
#include <vector>

#include "dobby.h"
#include "lsplant.hpp"
#include "xz.h"

#define LOG_TAG "VT-Native"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {
bool g_initialized = false;

// --- 最小原生崩溃探针（记录信号、maps 与 PC 回栈；记录后退出） ---
int g_crash_fd = -1;
char g_crash_alt_stack[64 * 1024];

void CrashWrite(int fd, const char *data, size_t len) {
    while (len > 0) {
        ssize_t n = write(fd, data, len);
        if (n <= 0) break;
        data += n;
        len -= static_cast<size_t>(n);
    }
}

void CrashWriteStr(int fd, const char *s) {
    CrashWrite(fd, s, strlen(s));
}

void CrashWriteHex(int fd, uintptr_t value) {
    char buf[2 + sizeof(uintptr_t) * 2 + 1];
    buf[0] = '0';
    buf[1] = 'x';
    for (int i = 0; i < static_cast<int>(sizeof(uintptr_t) * 2); ++i) {
        int shift = (static_cast<int>(sizeof(uintptr_t)) - 1 - i / 2) * 8;
        int nibble = (value >> shift) & 0xF;
        buf[2 + i] = static_cast<char>(nibble < 10 ? '0' + nibble : 'a' + nibble - 10);
    }
    buf[2 + sizeof(uintptr_t) * 2] = '\0';
    CrashWriteStr(fd, buf);
}

_Unwind_Reason_Code CrashUnwind(struct _Unwind_Context *ctx, void *arg) {
    int fd = *static_cast<int *>(arg);
    uintptr_t pc = static_cast<uintptr_t>(_Unwind_GetIP(ctx));
    if (pc == 0) return _URC_NO_REASON;
    CrashWriteStr(fd, "  pc=");
    CrashWriteHex(fd, pc);
    Dl_info info{};
    if (dladdr(reinterpret_cast<void *>(pc), &info) != 0 && info.dli_fname != nullptr) {
        CrashWriteStr(fd, " ");
        CrashWriteStr(fd, info.dli_fname);
        if (info.dli_sname != nullptr) {
            CrashWriteStr(fd, "!");
            CrashWriteStr(fd, info.dli_sname);
        }
    }
    CrashWriteStr(fd, "\n");
    return _URC_NO_REASON;
}

void CrashHandler(int sig, siginfo_t *info, void *) {
    int fd = g_crash_fd;
    if (fd < 0) _exit(128 + sig);
    char header[256];
    int n = snprintf(
            header, sizeof(header),
            "\n=== VT_NATIVE_CRASH pid=%d tid=%ld sig=%d code=%d addr=%p ===\n",
            getpid(), static_cast<long>(syscall(SYS_gettid)), sig,
            info != nullptr ? info->si_code : 0,
            info != nullptr ? info->si_addr : nullptr);
    if (n > 0) CrashWrite(fd, header, static_cast<size_t>(n));
    int maps = open("/proc/self/maps", O_RDONLY);
    if (maps >= 0) {
        char buf[4096];
        ssize_t r;
        while ((r = read(maps, buf, sizeof(buf))) > 0) {
            CrashWrite(fd, buf, static_cast<size_t>(r));
        }
        close(maps);
    }
    CrashWriteStr(fd, "--- backtrace ---\n");
    _Unwind_Backtrace(CrashUnwind, &fd);
    CrashWriteStr(fd, "=== END ===\n");
    _exit(128 + sig);
}

// --- 诊断用原生调用追踪：只记录 SecSDK 关注的环境检查原语 ---
int g_trace_fd = -1;
std::atomic<int> g_trace_getuid{0};
std::string g_env_host_pkg;
std::string g_env_guest_pkg;
std::string g_env_real_apk;
std::string g_env_actual_data;
std::string g_env_actual_device;
std::string g_env_actual_external;
std::string g_env_visible_data;
std::string g_env_visible_device;
std::string g_env_visible_external;
std::atomic<bool> g_env_shim{false};
bool g_env_apk_spoof = true;
bool g_readlink_hooked = false;
bool g_openat_hooked = false;
bool g_open_hooked = false;
bool g_fopen_hooked = false;
bool g_open64_hooked = false;
bool g_openat64_hooked = false;
bool g_fopen64_hooked = false;
bool g_readlinkat_hooked = false;
bool g_stat_hooked = false;
bool g_lstat_hooked = false;
bool g_access_hooked = false;
bool g_opendir_hooked = false;
bool g_faccessat_hooked = false;
bool g_mkdir_hooked = false;
bool g_rename_hooked = false;
bool g_unlink_hooked = false;
bool g_rmdir_hooked = false;
bool g_chmod_hooked = false;
bool g_truncate_hooked = false;
bool g_realpath_hooked = false;
bool g_statfs_hooked = false;
bool g_statvfs_hooked = false;
bool g_utimensat_hooked = false;
bool g_dl_iterate_hooked = false;
std::vector<void *> g_hooked_targets;
std::unordered_map<std::string, std::string> g_device_props;
bool g_prop_hooked = false;
int (*orig_system_property_get)(const char *, char *) = nullptr;

int trace_system_property_get(const char *name, char *value) {
    if (name != nullptr) {
        auto found = g_device_props.find(name);
        if (found != g_device_props.end()) {
            if (value == nullptr) return static_cast<int>(found->second.size());
            size_t length = found->second.size();
            if (length > 91) length = 91;  // PROP_VALUE_MAX - 1
            memcpy(value, found->second.data(), length);
            value[length] = '\0';
            return static_cast<int>(length);
        }
    }
    return orig_system_property_get != nullptr
            ? orig_system_property_get(name, value) : -1;
}

bool TraceInteresting(const char *s) {
    if (s == nullptr || *s == '\0') return false;
    static const char *const keys[] = {
            "/proc", "/system", "/data/app", ".apk", "su", "magisk", "xposed",
            "frida", "virtual", "maps", "status", "cmdline", "getprop", "busybox",
            "mount", "ps", "which", "/data/user", "io.vt", "app_process"
    };
    for (const char *key : keys) {
        if (strstr(s, key) != nullptr) return true;
    }
    return false;
}

void TraceLine(const char *fmt, ...) {
    int fd = g_trace_fd;
    if (fd < 0) return;
    char buf[512];
    va_list args;
    va_start(args, fmt);
    int n = vsnprintf(buf, sizeof(buf), fmt, args);
    va_end(args);
    if (n > 0) CrashWrite(fd, buf, static_cast<size_t>(n < static_cast<int>(sizeof(buf)) ? n : sizeof(buf) - 1));
}

void TraceCaller(void *returnAddress, char *out, size_t size) {
    if (out == nullptr || size == 0) return;
    Dl_info info{};
    if (returnAddress != nullptr && dladdr(returnAddress, &info) != 0 &&
        info.dli_fname != nullptr) {
        snprintf(out, size, "%s", info.dli_fname);
    } else {
        snprintf(out, size, "?");
    }
}

bool IsGuestNativeCaller(void *returnAddress);
bool IsMapsPath(const char *path);
FILE *FilterMapsFopen(const char *path, const char *mode);
const char *TranslatePath(const char *path, std::string &storage);
ssize_t SpoofReadlinkResult(const char *path, char *buf, size_t size, ssize_t result);

uid_t (*orig_getuid)() = nullptr;
uid_t trace_getuid() {
    uid_t value = orig_getuid != nullptr ? orig_getuid() : static_cast<uid_t>(-1);
    int count = g_trace_getuid.fetch_add(1);
    if (count < 500) {
        char caller[256];
        TraceCaller(__builtin_return_address(0), caller, sizeof(caller));
        TraceLine("getuid=%u caller=%s\n", static_cast<unsigned>(value), caller);
    }
    return value;
}

FILE *(*orig_fopen)(const char *, const char *) = nullptr;
FILE *trace_fopen(const char *path, const char *mode) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    if (g_env_shim.load() && IsMapsPath(real)) {
        FILE *filtered = FilterMapsFopen(real, mode);
        if (filtered != nullptr) return filtered;
    }
    if (TraceInteresting(path)) {
        char caller[256];
        TraceCaller(__builtin_return_address(0), caller, sizeof(caller));
        TraceLine("fopen %s mode=%s caller=%s\n", path, mode != nullptr ? mode : "", caller);
    }
    return orig_fopen != nullptr ? orig_fopen(real, mode) : nullptr;
}

int (*orig_stat)(const char *, struct stat *) = nullptr;
int trace_stat(const char *path, struct stat *buf) {
    if (TraceInteresting(path)) {
        char caller[256];
        TraceCaller(__builtin_return_address(0), caller, sizeof(caller));
        TraceLine("stat %s caller=%s\n", path, caller);
    }
    std::string translated;
    const char *real = TranslatePath(path, translated);
    return orig_stat != nullptr ? orig_stat(real, buf) : -1;
}

int (*orig_lstat)(const char *, struct stat *) = nullptr;
int trace_lstat(const char *path, struct stat *buf) {
    if (TraceInteresting(path)) {
        char caller[256];
        TraceCaller(__builtin_return_address(0), caller, sizeof(caller));
        TraceLine("lstat %s caller=%s\n", path, caller);
    }
    std::string translated;
    const char *real = TranslatePath(path, translated);
    return orig_lstat != nullptr ? orig_lstat(real, buf) : -1;
}

int (*orig_access)(const char *, int) = nullptr;
int trace_access(const char *path, int mode) {
    if (TraceInteresting(path)) {
        char caller[256];
        TraceCaller(__builtin_return_address(0), caller, sizeof(caller));
        TraceLine("access %s mode=%d caller=%s\n", path, mode, caller);
    }
    std::string translated;
    const char *real = TranslatePath(path, translated);
    return orig_access != nullptr ? orig_access(real, mode) : -1;
}

ssize_t SpoofReadlinkResult(const char *path, char *buf, size_t size, ssize_t result);

ssize_t (*orig_readlink)(const char *, char *, size_t) = nullptr;
ssize_t trace_readlink(const char *path, char *buf, size_t size) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    ssize_t result = orig_readlink != nullptr ? orig_readlink(real, buf, size) : -1;
    if (result > 0 && buf != nullptr && size > 0) {
        size_t len = static_cast<size_t>(result) < size ? static_cast<size_t>(result) : size - 1;
        char target[256];
        size_t copy = len < sizeof(target) - 1 ? len : sizeof(target) - 1;
        memcpy(target, buf, copy);
        target[copy] = '\0';
        if (TraceInteresting(path) || TraceInteresting(target)) {
            char caller[256];
            TraceCaller(__builtin_return_address(0), caller, sizeof(caller));
            TraceLine("readlink %s -> %s caller=%s\n", path, target, caller);
        }
    }
    return SpoofReadlinkResult(path, buf, size, result);
}

DIR *(*orig_opendir)(const char *) = nullptr;
DIR *trace_opendir(const char *path) {
    if (TraceInteresting(path)) {
        char caller[256];
        TraceCaller(__builtin_return_address(0), caller, sizeof(caller));
        TraceLine("opendir %s caller=%s\n", path, caller);
    }
    std::string translated;
    const char *real = TranslatePath(path, translated);
    return orig_opendir != nullptr ? orig_opendir(real) : nullptr;
}

int (*orig_system)(const char *) = nullptr;
int trace_system(const char *command) {
    if (command != nullptr) {
        char caller[256];
        TraceCaller(__builtin_return_address(0), caller, sizeof(caller));
        TraceLine("system %s caller=%s\n", command, caller);
    }
    return orig_system != nullptr ? orig_system(command) : -1;
}

FILE *(*orig_popen)(const char *, const char *) = nullptr;
FILE *trace_popen(const char *command, const char *mode) {
    if (command != nullptr) {
        char caller[256];
        TraceCaller(__builtin_return_address(0), caller, sizeof(caller));
        TraceLine("popen %s mode=%s caller=%s\n", command, mode != nullptr ? mode : "", caller);
    }
    return orig_popen != nullptr ? orig_popen(command, mode) : nullptr;
}

bool EndsWith(const char *value, const char *suffix) {
    if (value == nullptr || suffix == nullptr) return false;
    size_t value_len = strlen(value);
    size_t suffix_len = strlen(suffix);
    return value_len >= suffix_len && strcmp(value + value_len - suffix_len, suffix) == 0;
}

bool IsMapsPath(const char *path) {
    if (path == nullptr) return false;
    size_t len = strlen(path);
    if (len < 6 || strncmp(path, "/proc/", 6) != 0) return false;
    return EndsWith(path, "/maps") || EndsWith(path, "/smaps") ||
           EndsWith(path, "/smaps_rollup");
}

bool IsGuestNativeCaller(void *returnAddress) {
    char caller[256];
    TraceCaller(returnAddress, caller, sizeof(caller));
    return strstr(caller, "libhoudini") != nullptr ||
           strstr(caller, "libmetasec") != nullptr ||
           strstr(caller, "liblynx") != nullptr ||
           strstr(caller, "libmsao") != nullptr ||
           strstr(caller, "metasec") != nullptr ||
           strstr(caller, "bytedance") != nullptr ||
           strstr(caller, "com.dragon") != nullptr ||
           strstr(caller, "com.phoenix") != nullptr;
}

void ReplaceAll(std::string &value, const std::string &from, const std::string &to) {
    if (from.empty()) return;
    size_t position = 0;
    while ((position = value.find(from, position)) != std::string::npos) {
        value.replace(position, from.size(), to);
        position += to.size();
    }
}

bool ReplacePrefix(std::string &value, const std::string &from, const std::string &to) {
    if (from.empty() || value.size() < from.size() ||
        value.compare(0, from.size(), from) != 0) {
        return false;
    }
    value = to + value.substr(from.size());
    return true;
}

// App 看到的是真实安装形态的路径；落盘前翻译回容器私有目录。
const char *TranslatePath(const char *path, std::string &storage) {
    if (path == nullptr || !g_env_shim.load()) return path;
    std::string value(path);
    if (ReplacePrefix(value, g_env_visible_external, g_env_actual_external) ||
        ReplacePrefix(value, g_env_visible_device, g_env_actual_device) ||
        ReplacePrefix(value, g_env_visible_data, g_env_actual_data) ||
        ReplacePrefix(value, "/data/data/" + g_env_guest_pkg, g_env_actual_data)) {
        storage = std::move(value);
        return storage.c_str();
    }
    return path;
}

bool MapContainerPath(const std::string &input, std::string &output) {
    output = input;
    if (!g_env_shim.load()) return false;
    // external 位于 dataDir 之下，必须先于 dataDir 匹配。
    if (ReplacePrefix(output, g_env_actual_external, g_env_visible_external)) return true;
    if (ReplacePrefix(output, g_env_actual_data, g_env_visible_data)) return true;
    if (ReplacePrefix(output, g_env_actual_device, g_env_visible_device)) return true;
    if (!g_env_host_pkg.empty() && !g_env_guest_pkg.empty()) {
        std::string hostGuestData =
                "/data/data/" + g_env_host_pkg + "/files/guests/" + g_env_guest_pkg;
        std::string hostGuestUser =
                "/data/user/0/" + g_env_host_pkg + "/files/guests/" + g_env_guest_pkg;
        if (ReplacePrefix(output, hostGuestData, g_env_visible_data)) return true;
        if (ReplacePrefix(output, hostGuestUser, g_env_visible_data)) return true;
    }
    return output != input;
}

ssize_t SpoofReadlinkResult(const char *path, char *buf, size_t size, ssize_t result) {
    if (result <= 0 || buf == nullptr || size == 0 || !g_env_shim.load()) return result;
    std::string target(buf, static_cast<size_t>(result) < size
                                ? static_cast<size_t>(result) : size);
    std::string mapped;
    if (MapContainerPath(target, mapped)) {
        if (mapped.size() <= size) {
            memcpy(buf, mapped.data(), mapped.size());
            TraceLine("readlink map %s -> %s\n", path, mapped.c_str());
            return static_cast<ssize_t>(mapped.size());
        }
        memcpy(buf, mapped.data(), size);
        TraceLine("readlink map truncated %s\n", path);
        return static_cast<ssize_t>(size);
    }
    if (g_env_apk_spoof && strstr(path, "/fd/") != nullptr &&
        target.find(g_env_host_pkg) != std::string::npos &&
        target.find(".apk") != std::string::npos && !g_env_real_apk.empty()) {
        if (g_env_real_apk.size() < size) {
            memcpy(buf, g_env_real_apk.data(), g_env_real_apk.size());
            TraceLine("readlink spoof apk %s -> %s\n", path, g_env_real_apk.c_str());
            return static_cast<ssize_t>(g_env_real_apk.size());
        }
    }
    return result;
}

std::string FilterMaps(const std::string &data) {
    const std::string guestRoot = g_env_visible_data.empty()
            ? "/data/user/0/" + g_env_guest_pkg : g_env_visible_data;
    const std::string hostData = "/data/data/" + g_env_host_pkg;
    const std::string hostUser = "/data/user/0/" + g_env_host_pkg;
    const std::string guestData = hostData + "/files/guests/" + g_env_guest_pkg;
    const std::string guestUser = hostUser + "/files/guests/" + g_env_guest_pkg;
    std::string result;
    size_t start = 0;
    while (start < data.size()) {
        size_t end = data.find('\n', start);
        if (end == std::string::npos) end = data.size(); else end++;
        std::string line = data.substr(start, end - start);
        if (line.find(g_env_host_pkg) != std::string::npos ||
            line.find("libappcore") != std::string::npos ||
            line.find("lsplant") != std::string::npos ||
            line.find("xposed") != std::string::npos) {
            start = end;
            continue;
        }
        if (!g_env_actual_external.empty()) ReplaceAll(line, g_env_actual_external, g_env_visible_external);
        if (!g_env_actual_device.empty()) ReplaceAll(line, g_env_actual_device, g_env_visible_device);
        if (!g_env_actual_data.empty()) ReplaceAll(line, g_env_actual_data, g_env_visible_data);
        ReplaceAll(line, guestData, guestRoot);
        ReplaceAll(line, guestUser, guestRoot);
        result += line;
        start = end;
    }
    return result;
}

int FilterMapsFd(int fd, const char *path) {
    std::string data;
    char buffer[8192];
    ssize_t count;
    while ((count = read(fd, buffer, sizeof(buffer))) > 0) {
        data.append(buffer, static_cast<size_t>(count));
    }
    close(fd);
    if (data.empty()) return -1;
    std::string filtered = FilterMaps(data);
    int memfd = static_cast<int>(syscall(SYS_memfd_create, "maps", 0));
    if (memfd < 0) return -1;
    size_t written = 0;
    while (written < filtered.size()) {
        ssize_t n = write(memfd, filtered.data() + written, filtered.size() - written);
        if (n <= 0) break;
        written += static_cast<size_t>(n);
    }
    lseek(memfd, 0, SEEK_SET);
    fcntl(memfd, F_SETFD, FD_CLOEXEC);
    TraceLine("maps filtered %s bytes=%zu->%zu\n", path, data.size(), filtered.size());
    return memfd;
}

// fopen/fopen64 无法直接替换 fd，返回过滤后的内存文件而不是原文件。
FILE *FilterMapsFopen(const char *path, const char *mode) {
    (void) mode;
    int fd = static_cast<int>(syscall(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC, 0));
    if (fd < 0) return nullptr;
    int filtered = FilterMapsFd(fd, path);
    if (filtered < 0) return nullptr;
    FILE *fp = fdopen(filtered, "r");
    if (fp == nullptr) close(filtered);
    return fp;
}

int (*orig_openat)(int, const char *, int, mode_t) = nullptr;
int trace_openat(int dirfd, const char *path, int flags, mode_t mode) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    int fd = orig_openat != nullptr ? orig_openat(dirfd, real, flags, mode) : -1;
    if (fd >= 0 && g_env_shim.load() && IsMapsPath(real)) {
        int filtered = FilterMapsFd(fd, real);
        if (filtered >= 0) return filtered;
        TraceLine("maps filter fallback %s\n", real);
        fd = static_cast<int>(orig_openat != nullptr ? orig_openat(dirfd, real, flags, mode) : -1);
    }
    return fd;
}

int (*orig_open)(const char *, int, mode_t) = nullptr;
int trace_open(const char *path, int flags, mode_t mode) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    int fd = orig_open != nullptr ? orig_open(real, flags, mode) : -1;
    if (fd >= 0 && g_env_shim.load() && IsMapsPath(real)) {
        int filtered = FilterMapsFd(fd, real);
        if (filtered >= 0) return filtered;
        TraceLine("maps filter fallback %s\n", real);
        fd = static_cast<int>(orig_open != nullptr ? orig_open(real, flags, mode) : -1);
    }
    return fd;
}

int (*orig_open64)(const char *, int, mode_t) = nullptr;
int trace_open64(const char *path, int flags, mode_t mode) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    int fd = orig_open64 != nullptr ? orig_open64(real, flags, mode) : -1;
    if (fd >= 0 && g_env_shim.load() && IsMapsPath(real)) {
        int filtered = FilterMapsFd(fd, real);
        if (filtered >= 0) return filtered;
        fd = static_cast<int>(orig_open64 != nullptr ? orig_open64(real, flags, mode) : -1);
    }
    return fd;
}

int (*orig_openat64)(int, const char *, int, mode_t) = nullptr;
int trace_openat64(int dirfd, const char *path, int flags, mode_t mode) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    int fd = orig_openat64 != nullptr ? orig_openat64(dirfd, real, flags, mode) : -1;
    if (fd >= 0 && g_env_shim.load() && IsMapsPath(real)) {
        int filtered = FilterMapsFd(fd, real);
        if (filtered >= 0) return filtered;
        fd = static_cast<int>(orig_openat64 != nullptr
                ? orig_openat64(dirfd, real, flags, mode) : -1);
    }
    return fd;
}

FILE *(*orig_fopen64)(const char *, const char *) = nullptr;
FILE *trace_fopen64(const char *path, const char *mode) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    if (g_env_shim.load() && IsMapsPath(real)) {
        FILE *filtered = FilterMapsFopen(real, mode);
        if (filtered != nullptr) return filtered;
    }
    return orig_fopen64 != nullptr ? orig_fopen64(real, mode) : nullptr;
}

ssize_t (*orig_readlinkat)(int, const char *, char *, size_t) = nullptr;
ssize_t trace_readlinkat(int dirfd, const char *path, char *buf, size_t size) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    ssize_t result = orig_readlinkat != nullptr
            ? orig_readlinkat(dirfd, real, buf, size) : -1;
    return SpoofReadlinkResult(path, buf, size, result);
}

struct DlIterateArgs {
    int (*callback)(struct dl_phdr_info *, size_t, void *);
    void *data;
};

bool ShouldHideDlName(const char *name) {
    if (name == nullptr || *name == '\0') return false;
    if (!g_env_host_pkg.empty() && strstr(name, g_env_host_pkg.c_str()) != nullptr) return true;
    return strstr(name, "libappcore") != nullptr || strstr(name, "lsplant") != nullptr ||
           strstr(name, "xposed") != nullptr || strstr(name, "dobby") != nullptr;
}

int FilterDlCallback(struct dl_phdr_info *info, size_t size, void *data) {
    auto *args = static_cast<DlIterateArgs *>(data);
    if (info != nullptr && ShouldHideDlName(info->dlpi_name)) {
        return 0;
    }
    return args->callback(info, size, args->data);
}

int (*orig_dl_iterate_phdr)(int (*)(struct dl_phdr_info *, size_t, void *), void *) = nullptr;
int trace_dl_iterate_phdr(int (*callback)(struct dl_phdr_info *, size_t, void *), void *data) {
    if (orig_dl_iterate_phdr == nullptr || callback == nullptr) return -1;
    // 只过滤 Guest ARM 原生调用方；ART/framework 自身的枚举保持原样，避免影响运行时。
    if (!g_env_shim.load() || !IsGuestNativeCaller(__builtin_return_address(0))) {
        return orig_dl_iterate_phdr(callback, data);
    }
    DlIterateArgs args{callback, data};
    return orig_dl_iterate_phdr(FilterDlCallback, &args);
}

int (*orig_faccessat)(int, const char *, int, int) = nullptr;
int trace_faccessat(int dirfd, const char *path, int mode, int flags) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    return orig_faccessat != nullptr ? orig_faccessat(dirfd, real, mode, flags) : -1;
}

int (*orig_mkdir)(const char *, mode_t) = nullptr;
int trace_mkdir(const char *path, mode_t mode) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    return orig_mkdir != nullptr ? orig_mkdir(real, mode) : -1;
}

int (*orig_rename)(const char *, const char *) = nullptr;
int trace_rename(const char *old_path, const char *new_path) {
    std::string old_translated;
    std::string new_translated;
    const char *old_real = TranslatePath(old_path, old_translated);
    const char *new_real = TranslatePath(new_path, new_translated);
    return orig_rename != nullptr ? orig_rename(old_real, new_real) : -1;
}

int (*orig_unlink)(const char *) = nullptr;
int trace_unlink(const char *path) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    return orig_unlink != nullptr ? orig_unlink(real) : -1;
}

int (*orig_rmdir)(const char *) = nullptr;
int trace_rmdir(const char *path) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    return orig_rmdir != nullptr ? orig_rmdir(real) : -1;
}

int (*orig_chmod)(const char *, mode_t) = nullptr;
int trace_chmod(const char *path, mode_t mode) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    return orig_chmod != nullptr ? orig_chmod(real, mode) : -1;
}

int (*orig_truncate)(const char *, off_t) = nullptr;
int trace_truncate(const char *path, off_t length) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    return orig_truncate != nullptr ? orig_truncate(real, length) : -1;
}

char *(*orig_realpath)(const char *, char *) = nullptr;
char *trace_realpath(const char *path, char *resolved_path) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    char *result = orig_realpath != nullptr ? orig_realpath(real, resolved_path) : nullptr;
    if (result != nullptr && g_env_shim.load()) {
        std::string mapped;
        if (MapContainerPath(result, mapped)) {
            if (resolved_path != nullptr) {
                if (mapped.size() < PATH_MAX) {
                    memcpy(resolved_path, mapped.c_str(), mapped.size() + 1);
                    return resolved_path;
                }
            } else {
                char *copy = static_cast<char *>(malloc(mapped.size() + 1));
                if (copy != nullptr) {
                    memcpy(copy, mapped.c_str(), mapped.size() + 1);
                    return copy;
                }
            }
        }
    }
    return result;
}

int (*orig_statfs)(const char *, struct statfs *) = nullptr;
int trace_statfs(const char *path, struct statfs *buf) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    return orig_statfs != nullptr ? orig_statfs(real, buf) : -1;
}

int (*orig_statvfs)(const char *, struct statvfs *) = nullptr;
int trace_statvfs(const char *path, struct statvfs *buf) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    return orig_statvfs != nullptr ? orig_statvfs(real, buf) : -1;
}

int (*orig_utimensat)(int, const char *, const struct timespec *, int) = nullptr;
int trace_utimensat(int dirfd, const char *path, const struct timespec times[2], int flags) {
    std::string translated;
    const char *real = TranslatePath(path, translated);
    return orig_utimensat != nullptr ? orig_utimensat(dirfd, real, times, flags) : -1;
}

void TraceHook(const char *name, void *replacement, void **original) {
    void *target = dlsym(RTLD_DEFAULT, name);
    if (target == nullptr) {
        TraceLine("trace hook missing %s\n", name);
        return;
    }
    for (void *hooked : g_hooked_targets) {
        if (hooked == target) {
            TraceLine("trace hook %s skipped alias\n", name);
            return;
        }
    }
    int result = DobbyHook(target, replacement, original);
    TraceLine("trace hook %s=%d\n", name, result);
    if (result == 0) {
        g_hooked_targets.push_back(target);
        if (strcmp(name, "readlink") == 0) g_readlink_hooked = true;
        if (strcmp(name, "readlinkat") == 0) g_readlinkat_hooked = true;
        if (strcmp(name, "openat") == 0) g_openat_hooked = true;
        if (strcmp(name, "open") == 0) g_open_hooked = true;
        if (strcmp(name, "open64") == 0) g_open64_hooked = true;
        if (strcmp(name, "openat64") == 0) g_openat64_hooked = true;
        if (strcmp(name, "fopen") == 0) g_fopen_hooked = true;
        if (strcmp(name, "fopen64") == 0) g_fopen64_hooked = true;
        if (strcmp(name, "stat") == 0) g_stat_hooked = true;
        if (strcmp(name, "lstat") == 0) g_lstat_hooked = true;
        if (strcmp(name, "access") == 0) g_access_hooked = true;
        if (strcmp(name, "opendir") == 0) g_opendir_hooked = true;
        if (strcmp(name, "faccessat") == 0) g_faccessat_hooked = true;
        if (strcmp(name, "mkdir") == 0) g_mkdir_hooked = true;
        if (strcmp(name, "rename") == 0) g_rename_hooked = true;
        if (strcmp(name, "unlink") == 0) g_unlink_hooked = true;
        if (strcmp(name, "rmdir") == 0) g_rmdir_hooked = true;
        if (strcmp(name, "chmod") == 0) g_chmod_hooked = true;
        if (strcmp(name, "truncate") == 0) g_truncate_hooked = true;
        if (strcmp(name, "realpath") == 0) g_realpath_hooked = true;
        if (strcmp(name, "statfs") == 0) g_statfs_hooked = true;
        if (strcmp(name, "statvfs") == 0) g_statvfs_hooked = true;
        if (strcmp(name, "utimensat") == 0) g_utimensat_hooked = true;
        if (strcmp(name, "dl_iterate_phdr") == 0) g_dl_iterate_hooked = true;
    }
}

void ExemptHiddenApis(JNIEnv *env) {
    jclass vm_runtime = env->FindClass("dalvik/system/VMRuntime");
    if (vm_runtime == nullptr) {
        env->ExceptionClear();
        LOGE("VMRuntime not found");
        return;
    }
    jmethodID get_runtime = env->GetStaticMethodID(
            vm_runtime, "getRuntime", "()Ldalvik/system/VMRuntime;");
    jmethodID set_exemptions = env->GetMethodID(
            vm_runtime, "setHiddenApiExemptions", "([Ljava/lang/String;)V");
    if (get_runtime == nullptr || set_exemptions == nullptr) {
        env->ExceptionClear();
        LOGE("setHiddenApiExemptions not found");
        return;
    }
    jobject runtime = env->CallStaticObjectMethod(vm_runtime, get_runtime);
    jclass string_class = env->FindClass("java/lang/String");
    jobjectArray exemptions = env->NewObjectArray(1, string_class, env->NewStringUTF("L"));
    env->CallVoidMethod(runtime, set_exemptions, exemptions);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        LOGE("setHiddenApiExemptions failed");
    }
    env->DeleteLocalRef(exemptions);
    env->DeleteLocalRef(runtime);
    env->DeleteLocalRef(vm_runtime);
}

void *InlineHook(void *target, void *hooker) {
    void *backup = nullptr;
    int result = DobbyHook(target, hooker, &backup);
    return result == 0 ? backup : nullptr;
}

bool InlineUnhook(void *func) {
    bool result = DobbyDestroy(func) == 0;
    return result;
}

// ---------------------------------------------------------------------------
// libart symbol resolution
//
// Release libart.so has no .symtab. It carries a compressed MiniDebugInfo
// (.gnu_debugdata) instead. LSPlant needs internal symbols such as
// GetMethodShorty, so resolve exact and prefixed names from that section.
// ---------------------------------------------------------------------------

struct LibArtInfo {
    uintptr_t bias = 0;
    std::string path;
};

LibArtInfo g_libart;
std::once_flag g_symbols_once;
std::map<std::string, uintptr_t> g_mini_symbols;
std::vector<uint8_t> g_mini_storage;

int FindLibArt(struct dl_phdr_info *info, size_t, void *) {
    if (info->dlpi_name == nullptr) return 0;
    std::string_view path(info->dlpi_name);
    if (path.find("libart.so") == std::string_view::npos) return 0;
    g_libart.bias = info->dlpi_addr;
    g_libart.path = std::string(path);
    return 1;
}

std::vector<uint8_t> ReadFile(const std::string &path) {
    std::vector<uint8_t> data;
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return data;
    struct stat st {};
    if (fstat(fd, &st) == 0 && st.st_size > 0) {
        data.resize(static_cast<size_t>(st.st_size));
        size_t offset = 0;
        while (offset < data.size()) {
            ssize_t read_size = read(fd, data.data() + offset, data.size() - offset);
            if (read_size <= 0) break;
            offset += static_cast<size_t>(read_size);
        }
        if (offset != data.size()) data.clear();
    }
    close(fd);
    return data;
}

bool DecompressXz(const uint8_t *input, size_t input_size, std::vector<uint8_t> &output) {
    static std::once_flag crc_once;
    std::call_once(crc_once, []() { xz_crc32_init(); });

    struct xz_dec *decoder = xz_dec_init(XZ_DYNALLOC, 64U << 20);
    if (decoder == nullptr) {
        LOGE("xz_dec_init failed");
        return false;
    }
    output.assign(16 * 1024 * 1024, 0);
    struct xz_buf buffer {};
    buffer.in = input;
    buffer.in_size = input_size;
    buffer.in_pos = 0;
    buffer.out = output.data();
    buffer.out_size = output.size();
    buffer.out_pos = 0;
    enum xz_ret result = xz_dec_run(decoder, &buffer);
    bool ok = result == XZ_STREAM_END || result == XZ_UNSUPPORTED_CHECK ||
              (result == XZ_OK && buffer.in_pos == buffer.in_size && buffer.out_pos > 0);
    if (ok) {
        output.resize(buffer.out_pos);
    } else {
        LOGE("xz decode failed: %d (in=%zu/%zu out=%zu/%zu)", result,
             buffer.in_pos, buffer.in_size, buffer.out_pos, buffer.out_size);
        output.clear();
    }
    xz_dec_end(decoder);
    return ok;
}

void ParseMiniDebugInfo(const std::vector<uint8_t> &file) {
    if (file.size() < sizeof(ElfW(Ehdr))) return;
    auto *header = reinterpret_cast<const ElfW(Ehdr) *>(file.data());
    if (header->e_shoff == 0 || header->e_shnum == 0 ||
        header->e_shoff + header->e_shnum * sizeof(ElfW(Shdr)) > file.size()) {
        return;
    }
    auto *sections = reinterpret_cast<const ElfW(Shdr) *>(file.data() + header->e_shoff);
    if (header->e_shstrndx >= header->e_shnum) return;
    const char *shstr = reinterpret_cast<const char *>(
            file.data() + sections[header->e_shstrndx].sh_offset);

    // Exported symbols live in .dynsym; internal ones only in MiniDebugInfo.
    for (int i = 0; i < header->e_shnum; i++) {
        const ElfW(Shdr) &symtab = sections[i];
        if (symtab.sh_type != SHT_DYNSYM || symtab.sh_link >= header->e_shnum) continue;
        const ElfW(Shdr) &strtab = sections[symtab.sh_link];
        if (symtab.sh_offset + symtab.sh_size > file.size() ||
            strtab.sh_offset + strtab.sh_size > file.size()) {
            continue;
        }
        auto *symbols = reinterpret_cast<const ElfW(Sym) *>(file.data() + symtab.sh_offset);
        const char *strings = reinterpret_cast<const char *>(file.data() + strtab.sh_offset);
        size_t count = symtab.sh_size / sizeof(ElfW(Sym));
        for (size_t index = 0; index < count; index++) {
            const ElfW(Sym) &symbol = symbols[index];
            if (symbol.st_name == 0 || symbol.st_value == 0) continue;
            const char *name = strings + symbol.st_name;
            if (name[0] == 0) continue;
            g_mini_symbols.emplace(name, symbol.st_value);
        }
    }

    const uint8_t *debugdata = nullptr;
    size_t debugsize = 0;
    for (int i = 0; i < header->e_shnum; i++) {
        const char *name = shstr + sections[i].sh_name;
        if (std::strcmp(name, ".gnu_debugdata") == 0) {
            debugdata = file.data() + sections[i].sh_offset;
            debugsize = sections[i].sh_size;
            break;
        }
    }
    if (debugdata == nullptr || !DecompressXz(debugdata, debugsize, g_mini_storage)) {
        LOGE("Cannot decompress .gnu_debugdata");
        return;
    }

    auto *mini = reinterpret_cast<const ElfW(Ehdr) *>(g_mini_storage.data());
    if (mini->e_shoff == 0 ||
        mini->e_shoff + mini->e_shnum * sizeof(ElfW(Shdr)) > g_mini_storage.size()) {
        LOGE("Invalid MiniDebugInfo ELF");
        return;
    }
    auto *mini_sections = reinterpret_cast<const ElfW(Shdr) *>(
            g_mini_storage.data() + mini->e_shoff);
    for (int i = 0; i < mini->e_shnum; i++) {
        const ElfW(Shdr) &symtab = mini_sections[i];
        if (symtab.sh_type != SHT_SYMTAB || symtab.sh_link >= mini->e_shnum) continue;
        const ElfW(Shdr) &strtab = mini_sections[symtab.sh_link];
        if (symtab.sh_offset + symtab.sh_size > g_mini_storage.size() ||
            strtab.sh_offset + strtab.sh_size > g_mini_storage.size()) {
            continue;
        }
        auto *symbols = reinterpret_cast<const ElfW(Sym) *>(
                g_mini_storage.data() + symtab.sh_offset);
        const char *strings = reinterpret_cast<const char *>(
                g_mini_storage.data() + strtab.sh_offset);
        size_t count = symtab.sh_size / sizeof(ElfW(Sym));
        for (size_t index = 0; index < count; index++) {
            const ElfW(Sym) &symbol = symbols[index];
            if (symbol.st_name == 0 || symbol.st_value == 0) continue;
            const char *name = strings + symbol.st_name;
            if (name[0] == 0) continue;
            g_mini_symbols.emplace(name, symbol.st_value);
        }
    }
    LOGI("MiniDebugInfo symbols: %zu", g_mini_symbols.size());
}

void LoadArtSymbols() {
    dl_iterate_phdr(FindLibArt, nullptr);
    std::vector<uint8_t> data;
    if (!g_libart.path.empty()) {
        data = ReadFile(g_libart.path);
    }
    if (data.empty()) {
        const char *fallbacks[] = {
                "/apex/com.android.art/lib64/libart.so",
                "/system/lib64/libart.so",
                "/apex/com.android.art/lib/libart.so",
                "/system/lib/libart.so",
        };
        for (const char *path : fallbacks) {
            data = ReadFile(path);
            if (!data.empty()) break;
        }
    }
    if (data.empty()) {
        LOGE("Cannot read libart.so (%s)", g_libart.path.c_str());
        return;
    }
    ParseMiniDebugInfo(data);
}

void *ResolveArtSymbol(std::string_view name) {
    std::string symbol(name);
    std::call_once(g_symbols_once, LoadArtSymbols);
    // Android 15 removed JitCodeCache::GarbageCollectCache; DoCollection has the
    // same contract and is the fallback LSPlant itself uses on newer ART.
    if (symbol == "_ZN3art3jit12JitCodeCache19GarbageCollectCacheEPNS_6ThreadE") {
        auto fallback = g_mini_symbols.find(
                "_ZN3art3jit12JitCodeCache12DoCollectionEPNS_6ThreadE");
        if (fallback != g_mini_symbols.end()) {
            return reinterpret_cast<void *>(g_libart.bias + fallback->second);
        }
    }
    auto found = g_mini_symbols.find(symbol);
    void *result = nullptr;
    if (found != g_mini_symbols.end()) {
        result = reinterpret_cast<void *>(g_libart.bias + found->second);
    }
    if (result == nullptr) {
        LOGI("unresolved symbol: %s", symbol.c_str());
    }
    return result;
}

void *ResolveArtPrefix(std::string_view prefix) {
    std::call_once(g_symbols_once, LoadArtSymbols);
    std::string key(prefix);
    auto found = g_mini_symbols.lower_bound(key);
    if (found == g_mini_symbols.end() || found->first.compare(0, key.size(), key) != 0) {
        return nullptr;
    }
    return reinterpret_cast<void *>(g_libart.bias + found->second);
}
}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }
    ExemptHiddenApis(env);
    // Near-branch trampolines can be invalid under Android 16 BTI/PAC; use far trampolines.

    lsplant::InitInfo info{};
    info.inline_hooker = InlineHook;
    info.inline_unhooker = InlineUnhook;
    info.art_symbol_resolver = ResolveArtSymbol;
    info.art_symbol_prefix_resolver = ResolveArtPrefix;
    info.generated_class_name = "VTHooker_";
    info.generated_source_name = "VT";
    info.generated_field_name = "hooker";
    info.generated_method_name = "{target}";

    g_initialized = lsplant::Init(env, info);
    LOGI("LSPlant init: %s", g_initialized ? "ok" : "failed");
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_vt_xposed_VtNative_installCrashHandler(JNIEnv *env, jclass, jstring path) {
    if (path == nullptr) return JNI_FALSE;
    const char *raw = env->GetStringUTFChars(path, nullptr);
    if (raw == nullptr) return JNI_FALSE;
    int fd = open(raw, O_WRONLY | O_CREAT | O_APPEND, 0600);
    env->ReleaseStringUTFChars(path, raw);
    if (fd < 0) return JNI_FALSE;
    if (g_crash_fd >= 0) close(g_crash_fd);
    g_crash_fd = fd;

    stack_t ss{};
    ss.ss_sp = g_crash_alt_stack;
    ss.ss_size = sizeof(g_crash_alt_stack);
    sigaltstack(&ss, nullptr);

    struct sigaction action{};
    action.sa_sigaction = CrashHandler;
    action.sa_flags = SA_SIGINFO | SA_ONSTACK;
    sigemptyset(&action.sa_mask);
    sigaction(SIGSEGV, &action, nullptr);
    sigaction(SIGABRT, &action, nullptr);
    sigaction(SIGBUS, &action, nullptr);
    sigaction(SIGILL, &action, nullptr);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_vt_xposed_VtNative_installNativeTrace(JNIEnv *env, jclass, jstring path) {
    if (path == nullptr) return JNI_FALSE;
    const char *raw = env->GetStringUTFChars(path, nullptr);
    if (raw == nullptr) return JNI_FALSE;
    int fd = open(raw, O_WRONLY | O_CREAT | O_APPEND, 0600);
    env->ReleaseStringUTFChars(path, raw);
    if (fd < 0) return JNI_FALSE;
    if (g_trace_fd >= 0) close(g_trace_fd);
    g_trace_fd = fd;
    TraceLine("\n=== VT_NATIVE_TRACE pid=%d ===\n", getpid());
    TraceHook("getuid", reinterpret_cast<void *>(trace_getuid),
              reinterpret_cast<void **>(&orig_getuid));
    if (!g_fopen_hooked) {
        TraceHook("fopen", reinterpret_cast<void *>(trace_fopen),
                  reinterpret_cast<void **>(&orig_fopen));
    }
    if (!g_stat_hooked) {
        TraceHook("stat", reinterpret_cast<void *>(trace_stat),
                  reinterpret_cast<void **>(&orig_stat));
    }
    if (!g_lstat_hooked) {
        TraceHook("lstat", reinterpret_cast<void *>(trace_lstat),
                  reinterpret_cast<void **>(&orig_lstat));
    }
    if (!g_access_hooked) {
        TraceHook("access", reinterpret_cast<void *>(trace_access),
                  reinterpret_cast<void **>(&orig_access));
    }
    if (!g_readlink_hooked) {
        TraceHook("readlink", reinterpret_cast<void *>(trace_readlink),
                  reinterpret_cast<void **>(&orig_readlink));
    }
    if (!g_opendir_hooked) {
        TraceHook("opendir", reinterpret_cast<void *>(trace_opendir),
                  reinterpret_cast<void **>(&orig_opendir));
    }
    TraceHook("system", reinterpret_cast<void *>(trace_system),
              reinterpret_cast<void **>(&orig_system));
    TraceHook("popen", reinterpret_cast<void *>(trace_popen),
              reinterpret_cast<void **>(&orig_popen));
    if (!g_openat_hooked) {
        TraceHook("openat", reinterpret_cast<void *>(trace_openat),
                  reinterpret_cast<void **>(&orig_openat));
    }
    if (!g_open_hooked) {
        TraceHook("open", reinterpret_cast<void *>(trace_open),
                  reinterpret_cast<void **>(&orig_open));
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_vt_xposed_VtNative_setProcessName(JNIEnv *env, jclass, jstring name) {
    if (name == nullptr) return JNI_FALSE;
    const char *raw = env->GetStringUTFChars(name, nullptr);
    if (raw == nullptr) return JNI_FALSE;
    int result = prctl(PR_SET_NAME, raw);
    env->ReleaseStringUTFChars(name, raw);
    return result == 0 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_vt_xposed_VtNative_installEnvShim(
        JNIEnv *env, jclass, jstring hostPackage, jstring guestPackage, jstring realApk,
        jstring dataDir, jstring deviceDataDir, jstring externalDir) {
    // 早装之后 Guest 已在运行，重复调用不能再改写全局路径（其它线程正在读取）。
    if (g_env_shim.load()) return JNI_TRUE;
    auto toStd = [env](jstring value) -> std::string {
        if (value == nullptr) return {};
        const char *raw = env->GetStringUTFChars(value, nullptr);
        if (raw == nullptr) return {};
        std::string result(raw);
        env->ReleaseStringUTFChars(value, raw);
        return result;
    };
    g_env_host_pkg = toStd(hostPackage);
    g_env_guest_pkg = toStd(guestPackage);
    g_env_real_apk = toStd(realApk);
    g_env_actual_data = toStd(dataDir);
    g_env_actual_device = toStd(deviceDataDir);
    g_env_actual_external = toStd(externalDir);
    if (g_env_actual_data.empty() && !g_env_host_pkg.empty() && !g_env_guest_pkg.empty()) {
        g_env_actual_data = "/data/user/0/" + g_env_host_pkg +
                "/files/guests/" + g_env_guest_pkg + "/data";
    }
    if (g_env_actual_device.empty() && !g_env_actual_data.empty()) {
        g_env_actual_device = g_env_actual_data + "_de";
    }
    if (g_env_actual_external.empty() && !g_env_actual_data.empty()) {
        g_env_actual_external = g_env_actual_data + "/external";
    }
    g_env_visible_data = "/data/user/0/" + g_env_guest_pkg;
    g_env_visible_device = "/data/user_de/0/" + g_env_guest_pkg;
    g_env_visible_external = "/storage/emulated/0/Android/data/" + g_env_guest_pkg;
    g_env_shim.store(!g_env_host_pkg.empty() && !g_env_guest_pkg.empty());
    if (!g_readlink_hooked) {
        TraceHook("readlink", reinterpret_cast<void *>(trace_readlink),
                  reinterpret_cast<void **>(&orig_readlink));
    }
    if (!g_readlinkat_hooked) {
        TraceHook("readlinkat", reinterpret_cast<void *>(trace_readlinkat),
                  reinterpret_cast<void **>(&orig_readlinkat));
    }
    if (!g_openat_hooked) {
        TraceHook("openat", reinterpret_cast<void *>(trace_openat),
                  reinterpret_cast<void **>(&orig_openat));
    }
    if (!g_open_hooked) {
        TraceHook("open", reinterpret_cast<void *>(trace_open),
                  reinterpret_cast<void **>(&orig_open));
    }
    if (!g_open64_hooked) {
        TraceHook("open64", reinterpret_cast<void *>(trace_open64),
                  reinterpret_cast<void **>(&orig_open64));
    }
    if (!g_openat64_hooked) {
        TraceHook("openat64", reinterpret_cast<void *>(trace_openat64),
                  reinterpret_cast<void **>(&orig_openat64));
    }
    if (!g_fopen_hooked) {
        TraceHook("fopen", reinterpret_cast<void *>(trace_fopen),
                  reinterpret_cast<void **>(&orig_fopen));
    }
    if (!g_fopen64_hooked) {
        TraceHook("fopen64", reinterpret_cast<void *>(trace_fopen64),
                  reinterpret_cast<void **>(&orig_fopen64));
    }
    if (!g_stat_hooked) {
        TraceHook("stat", reinterpret_cast<void *>(trace_stat),
                  reinterpret_cast<void **>(&orig_stat));
    }
    if (!g_lstat_hooked) {
        TraceHook("lstat", reinterpret_cast<void *>(trace_lstat),
                  reinterpret_cast<void **>(&orig_lstat));
    }
    if (!g_access_hooked) {
        TraceHook("access", reinterpret_cast<void *>(trace_access),
                  reinterpret_cast<void **>(&orig_access));
    }
    // faccessat 不做 inline hook：bionic 的 access()/HAL 模块探测会走 faccessat，
    // Dobby 替换后 gralloc mapper 探测全部失败，首帧触发
    // LOG_ALWAYS_FATAL("gralloc-mapper is missing")。access() 已单独 Hook，
    // 路径校验能力不受影响。
    if (!g_opendir_hooked) {
        TraceHook("opendir", reinterpret_cast<void *>(trace_opendir),
                  reinterpret_cast<void **>(&orig_opendir));
    }
    if (!g_mkdir_hooked) {
        TraceHook("mkdir", reinterpret_cast<void *>(trace_mkdir),
                  reinterpret_cast<void **>(&orig_mkdir));
    }
    if (!g_rename_hooked) {
        TraceHook("rename", reinterpret_cast<void *>(trace_rename),
                  reinterpret_cast<void **>(&orig_rename));
    }
    if (!g_unlink_hooked) {
        TraceHook("unlink", reinterpret_cast<void *>(trace_unlink),
                  reinterpret_cast<void **>(&orig_unlink));
    }
    if (!g_rmdir_hooked) {
        TraceHook("rmdir", reinterpret_cast<void *>(trace_rmdir),
                  reinterpret_cast<void **>(&orig_rmdir));
    }
    if (!g_chmod_hooked) {
        TraceHook("chmod", reinterpret_cast<void *>(trace_chmod),
                  reinterpret_cast<void **>(&orig_chmod));
    }
    if (!g_truncate_hooked) {
        TraceHook("truncate", reinterpret_cast<void *>(trace_truncate),
                  reinterpret_cast<void **>(&orig_truncate));
    }
    if (!g_realpath_hooked) {
        TraceHook("realpath", reinterpret_cast<void *>(trace_realpath),
                  reinterpret_cast<void **>(&orig_realpath));
    }
    if (!g_statfs_hooked) {
        TraceHook("statfs", reinterpret_cast<void *>(trace_statfs),
                  reinterpret_cast<void **>(&orig_statfs));
    }
    if (!g_statvfs_hooked) {
        TraceHook("statvfs", reinterpret_cast<void *>(trace_statvfs),
                  reinterpret_cast<void **>(&orig_statvfs));
    }
    if (!g_utimensat_hooked) {
        TraceHook("utimensat", reinterpret_cast<void *>(trace_utimensat),
                  reinterpret_cast<void **>(&orig_utimensat));
    }
    if (!g_dl_iterate_hooked) {
        TraceHook("dl_iterate_phdr", reinterpret_cast<void *>(trace_dl_iterate_phdr),
                  reinterpret_cast<void **>(&orig_dl_iterate_phdr));
    }
    TraceLine("env shim active=%d host=%s guest=%s apk=%s data=%s device=%s external=%s\n",
              g_env_shim.load() ? 1 : 0, g_env_host_pkg.c_str(),
              g_env_guest_pkg.c_str(), g_env_real_apk.c_str(),
              g_env_actual_data.c_str(), g_env_actual_device.c_str(),
              g_env_actual_external.c_str());
    return g_env_shim.load() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_vt_xposed_VtNative_installDeviceProfile(
        JNIEnv *env, jclass, jstring model, jstring brand, jstring device,
        jstring manufacturer, jstring fingerprint, jstring display, jstring serial) {
    auto toStd = [env](jstring value) -> std::string {
        if (value == nullptr) return {};
        const char *raw = env->GetStringUTFChars(value, nullptr);
        if (raw == nullptr) return {};
        std::string result(raw);
        env->ReleaseStringUTFChars(value, raw);
        return result;
    };
    std::string m = toStd(model);
    std::string b = toStd(brand);
    std::string d = toStd(device);
    std::string mf = toStd(manufacturer);
    std::string fp = toStd(fingerprint);
    std::string disp = toStd(display);
    std::string sn = toStd(serial);
    if (m.empty() || d.empty() || sn.empty()) return JNI_FALSE;

    g_device_props.clear();
    g_device_props["ro.product.model"] = m;
    g_device_props["ro.product.brand"] = b;
    g_device_props["ro.product.device"] = d;
    g_device_props["ro.product.name"] = d;
    g_device_props["ro.product.manufacturer"] = mf;
    g_device_props["ro.product.product.model"] = m;
    g_device_props["ro.product.product.brand"] = b;
    g_device_props["ro.product.product.device"] = d;
    g_device_props["ro.product.product.name"] = d;
    g_device_props["ro.product.system.model"] = m;
    g_device_props["ro.product.system.brand"] = b;
    g_device_props["ro.product.system.device"] = d;
    g_device_props["ro.product.vendor.model"] = m;
    g_device_props["ro.product.vendor.brand"] = b;
    g_device_props["ro.product.vendor.device"] = d;
    g_device_props["ro.build.fingerprint"] = fp;
    g_device_props["ro.build.display.id"] = disp;
    g_device_props["ro.build.product"] = d;
    g_device_props["ro.serialno"] = sn;
    g_device_props["ro.boot.serialno"] = sn;

    if (!g_prop_hooked) {
        TraceHook("__system_property_get",
                  reinterpret_cast<void *>(trace_system_property_get),
                  reinterpret_cast<void **>(&orig_system_property_get));
        g_prop_hooked = true;
    }

    jclass build = env->FindClass("android/os/Build");
    if (build != nullptr) {
        auto setStr = [env, build](const char *name, const std::string &value) {
            jfieldID field = env->GetStaticFieldID(build, name, "Ljava/lang/String;");
            if (field == nullptr) {
                env->ExceptionClear();
                return;
            }
            jstring text = env->NewStringUTF(value.c_str());
            env->SetStaticObjectField(build, field, text);
            env->DeleteLocalRef(text);
            if (env->ExceptionCheck()) env->ExceptionClear();
        };
        setStr("MODEL", m);
        setStr("BRAND", b);
        setStr("DEVICE", d);
        setStr("MANUFACTURER", mf);
        setStr("FINGERPRINT", fp);
        setStr("DISPLAY", disp);
        setStr("SERIAL", sn);
        setStr("PRODUCT", d);
        setStr("ID", disp);
    }
    LOGI("Device profile applied: %s/%s fingerprint=%s serial=%s",
         m.c_str(), b.c_str(), fp.c_str(), sn.c_str());
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_vt_xposed_VtNative_nativeIsInitialized(JNIEnv *, jclass) {
    return g_initialized ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_vt_xposed_VtNative_nativeVersion(JNIEnv *env, jclass) {
    return env->NewStringUTF("LSPlant 6.4 + Dobby");
}

extern "C" JNIEXPORT jobject JNICALL
Java_io_vt_xposed_VtNative_hook(JNIEnv *env, jclass, jobject target, jobject hooker) {
    if (!g_initialized || target == nullptr || hooker == nullptr) {
        return nullptr;
    }
    jclass hooker_class = env->GetObjectClass(hooker);
    jmethodID callback = env->GetMethodID(
            hooker_class, "callback", "([Ljava/lang/Object;)Ljava/lang/Object;");
    if (callback == nullptr) {
        env->ExceptionClear();
        LOGE("Hooker.callback not found");
        return nullptr;
    }
    jobject reflected_callback = env->ToReflectedMethod(hooker_class, callback, JNI_FALSE);
    jobject backup = lsplant::Hook(env, target, hooker, reflected_callback);
    env->DeleteLocalRef(reflected_callback);
    return backup;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_vt_xposed_VtNative_unhook(JNIEnv *env, jclass, jobject target) {
    if (!g_initialized || target == nullptr) {
        return JNI_FALSE;
    }
    return lsplant::UnHook(env, target) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_vt_xposed_VtNative_isHooked(JNIEnv *env, jclass, jobject target) {
    if (!g_initialized || target == nullptr) {
        return JNI_FALSE;
    }
    return lsplant::IsHooked(env, target) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_vt_xposed_VtNative_makeDexTrusted(JNIEnv *, jclass, jobject) {
    return JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_vt_xposed_VtNative_deoptimize(JNIEnv *env, jclass, jobject method) {
    if (!g_initialized || method == nullptr) return JNI_FALSE;
    return lsplant::Deoptimize(env, method) ? JNI_TRUE : JNI_FALSE;
}


