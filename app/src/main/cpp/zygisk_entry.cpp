#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <sys/types.h>
#include <unistd.h>

#include "zygisk.hpp"

namespace {

constexpr const char *kLogTag = "ProtoHubZygisk";
constexpr const char *kDexRelPath = "dex/classes.dex";
constexpr const char *kScopeRelPath = "scope.conf";
constexpr const char *kModActiveDir = "/data/adb/modules/protohub_zygisk";
constexpr const char *kModUpdateDir = "/data/adb/modules_update/protohub_zygisk";
constexpr const char *kEntryClassName = "com.protohub.zygisk.ZygiskEntry";
constexpr const char *kEntryMethodName = "onZygiskLoad";
constexpr const char *kEntryMethodSig = "(Ljava/nio/ByteBuffer;Ljava/lang/String;Ljava/lang/reflect/Method;)V";

constexpr uint32_t kCompanionMagic = 0x50485A53u; // "PHZS"
constexpr size_t kMaxProcessNameLen = 255u;
constexpr size_t kMaxScopeBytes = 64u * 1024u;
constexpr size_t kMaxScopeEntries = 256u;
constexpr size_t kMaxDexBytes = 16u * 1024u * 1024u;
constexpr int kCompanionSocketTimeoutMs = 1000;

constexpr uint32_t kReplyModeError = 0u;
constexpr uint32_t kReplyModeNotScoped = 1u;
constexpr uint32_t kReplyModeMemfd = 2u;
constexpr uint32_t kReplyModeInline = 3u;

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001U
#endif
#ifndef MFD_ALLOW_SEALING
#define MFD_ALLOW_SEALING 0x0002U
#endif
#ifndef F_ADD_SEALS
#define F_ADD_SEALS 1033
#endif
#ifndef F_SEAL_SEAL
#define F_SEAL_SEAL 0x0001
#endif
#ifndef F_SEAL_SHRINK
#define F_SEAL_SHRINK 0x0002
#endif
#ifndef F_SEAL_GROW
#define F_SEAL_GROW 0x0004
#endif
#ifndef F_SEAL_WRITE
#define F_SEAL_WRITE 0x0008
#endif
#ifndef MSG_CMSG_CLOEXEC
#define MSG_CMSG_CLOEXEC 0x40000000
#endif

struct CompanionRequestHeader {
    uint32_t magic;
    uint32_t nameLen;
};

struct CompanionReply {
    uint32_t size;
    uint32_t mode;
};

enum class CompanionOutcome : uint8_t {
    kLoaded = 0,
    kNotScoped = 1,
    kTransportFailed = 2,
};

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, kLogTag, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, kLogTag, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, kLogTag, __VA_ARGS__)

void setSocketTimeoutMs(int fd, int timeoutMs) {
    if (fd < 0) return;
    struct timeval tv {};
    tv.tv_sec = timeoutMs / 1000;
    tv.tv_usec = (timeoutMs % 1000) * 1000;
    (void) setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    (void) setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
}

bool readFileExact(int fd, void *buf, size_t len) {
    auto *p = static_cast<uint8_t *>(buf);
    size_t done = 0;
    while (done < len) {
        ssize_t r;
        do {
            r = read(fd, p + done, len - done);
        } while (r < 0 && errno == EINTR);
        if (r <= 0) {
            return false;
        }
        done += static_cast<size_t>(r);
    }
    return true;
}

bool writeFileExact(int fd, const void *buf, size_t len) {
    const auto *p = static_cast<const uint8_t *>(buf);
    size_t done = 0;
    while (done < len) {
        ssize_t w;
        do {
            w = write(fd, p + done, len - done);
        } while (w < 0 && errno == EINTR);
        if (w <= 0) {
            return false;
        }
        done += static_cast<size_t>(w);
    }
    return true;
}

bool recvSocketExact(int sock, void *buf, size_t len) {
    auto *p = static_cast<uint8_t *>(buf);
    size_t done = 0;
    while (done < len) {
        ssize_t r;
        do {
            r = recv(sock, p + done, len - done, 0);
        } while (r < 0 && errno == EINTR);
        if (r <= 0) {
            return false;
        }
        done += static_cast<size_t>(r);
    }
    return true;
}

bool sendSocketExact(int sock, const void *buf, size_t len) {
    const auto *p = static_cast<const uint8_t *>(buf);
    size_t done = 0;
    while (done < len) {
        ssize_t w;
        do {
            w = send(sock, p + done, len - done, MSG_NOSIGNAL);
        } while (w < 0 && errno == EINTR);
        if (w <= 0) {
            return false;
        }
        done += static_cast<size_t>(w);
    }
    return true;
}

bool isValidDexMagic(const void *buf, size_t size) {
    return buf != nullptr && size >= 8 && memcmp(buf, "dex\n", 4) == 0;
}

bool pathExists(const char *path) {
    struct stat st {};
    return path != nullptr && stat(path, &st) == 0;
}

bool isActiveModuleDisabledOrRemoved() {
    char flagBuf[256];
    snprintf(flagBuf, sizeof(flagBuf), "%s/disable", kModActiveDir);
    if (pathExists(flagBuf)) return true;
    snprintf(flagBuf, sizeof(flagBuf), "%s/remove", kModActiveDir);
    return pathExists(flagBuf);
}

bool isAsciiSpace(char c) {
    return c == ' ' || c == '\t' || c == '\r' || c == '\v' || c == '\f';
}

// Parse scope.conf content in place into an array of trimmed non-empty NUL-terminated entries.
// Lines starting with '#' and inline '#' comments are stripped.
size_t parseScopeBufferInPlace(char *buf, size_t len, const char **outEntries, size_t maxEntries) {
    size_t count = 0;
    size_t pos = 0;
    while (pos < len && count < maxEntries) {
        size_t lineStart = pos;
        while (pos < len && buf[pos] != '\n') {
            pos++;
        }
        size_t lineEnd = pos;
        if (pos < len && buf[pos] == '\n') {
            pos++;
        }

        // Strip inline or full-line '#' comments.
        for (size_t i = lineStart; i < lineEnd; i++) {
            if (buf[i] == '#') {
                lineEnd = i;
                break;
            }
        }

        while (lineStart < lineEnd && isAsciiSpace(buf[lineStart])) {
            lineStart++;
        }
        while (lineEnd > lineStart && isAsciiSpace(buf[lineEnd - 1])) {
            lineEnd--;
        }

        size_t entryLen = lineEnd - lineStart;
        if (entryLen == 0 || entryLen > kMaxProcessNameLen) {
            continue;
        }

        buf[lineEnd] = '\0';
        outEntries[count++] = buf + lineStart;
    }
    return count;
}

bool matchProcessInScopeBuffer(char *mutableBuf, size_t len, const char *procName) {
    if (mutableBuf == nullptr || len == 0 || procName == nullptr || procName[0] == '\0') {
        return false;
    }
    const char *entries[kMaxScopeEntries];
    size_t count = parseScopeBufferInPlace(mutableBuf, len, entries, kMaxScopeEntries);
    for (size_t i = 0; i < count; i++) {
        if (strcmp(entries[i], procName) == 0) {
            return true;
        }
    }
    return false;
}

bool resolveModuleFilePath(char *outBuf, size_t outCap, const char *relPath, void *selfSym) {
    if (outBuf == nullptr || outCap < 64 || relPath == nullptr) return false;

    if (isActiveModuleDisabledOrRemoved()) {
        return false;
    }

    // 1. Prefer modules_update so freshly flashed DEX / scope.conf take effect without rebooting.
    snprintf(outBuf, outCap, "%s/%s", kModUpdateDir, relPath);
    if (pathExists(outBuf)) {
        return true;
    }

    // 2. Active module directory (/data/adb/modules/protohub_zygisk/<relPath>).
    snprintf(outBuf, outCap, "%s/%s", kModActiveDir, relPath);
    if (pathExists(outBuf)) {
        return true;
    }

    // 3. Fallback relative to companion .so location on disk (when not loaded from memfd).
    Dl_info dlInfo {};
    if (dladdr(selfSym, &dlInfo) != 0 && dlInfo.dli_fname != nullptr) {
        const char *marker = strstr(dlInfo.dli_fname, "/zygisk/");
        if (marker != nullptr) {
            size_t prefixLen = static_cast<size_t>(marker - dlInfo.dli_fname) + 1u;
            size_t relLen = strlen(relPath);
            if (prefixLen + relLen + 1u <= outCap) {
                memcpy(outBuf, dlInfo.dli_fname, prefixLen);
                memcpy(outBuf + prefixLen, relPath, relLen + 1u);
                if (pathExists(outBuf)) {
                    return true;
                }
            }
        }
    }
    return false;
}

int createSealedMemfdFromBuffer(const uint8_t *data, size_t size) {
#ifdef __NR_memfd_create
    int mfd = static_cast<int>(syscall(__NR_memfd_create, "", MFD_CLOEXEC | MFD_ALLOW_SEALING));
    if (mfd < 0) {
        return -1;
    }
    if (ftruncate(mfd, static_cast<off_t>(size)) != 0 || !writeFileExact(mfd, data, size)) {
        close(mfd);
        return -1;
    }
    if (lseek(mfd, 0, SEEK_SET) != 0) {
        close(mfd);
        return -1;
    }
    // Seal the anonymous RAM-backed descriptor immutable before sharing via SCM_RIGHTS.
    (void) fcntl(mfd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_WRITE | F_SEAL_SEAL);
    return mfd;
#else
    (void) data;
    (void) size;
    return -1;
#endif
}

bool sendReplyWithFd(int sock, const CompanionReply &reply, int fdToSend) {
    struct iovec iov {};
    iov.iov_base = const_cast<CompanionReply *>(&reply);
    iov.iov_len = sizeof(reply);

    struct msghdr msg {};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;

    alignas(struct cmsghdr) char cbuf[CMSG_SPACE(sizeof(int))];
    memset(cbuf, 0, sizeof(cbuf));
    if (fdToSend >= 0) {
        msg.msg_control = cbuf;
        msg.msg_controllen = sizeof(cbuf);
        struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
        cmsg->cmsg_level = SOL_SOCKET;
        cmsg->cmsg_type = SCM_RIGHTS;
        cmsg->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(cmsg), &fdToSend, sizeof(int));
    }

    ssize_t sent;
    do {
        sent = sendmsg(sock, &msg, MSG_NOSIGNAL);
    } while (sent < 0 && errno == EINTR);
    return sent == static_cast<ssize_t>(sizeof(reply));
}

bool recvReplyWithFd(int sock, CompanionReply &reply, int &outFd) {
    outFd = -1;
    memset(&reply, 0, sizeof(reply));

    struct iovec iov {};
    iov.iov_base = &reply;
    iov.iov_len = sizeof(reply);

    alignas(struct cmsghdr) char cbuf[CMSG_SPACE(sizeof(int))];
    memset(cbuf, 0, sizeof(cbuf));

    struct msghdr msg {};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cbuf;
    msg.msg_controllen = sizeof(cbuf);

    ssize_t recvd;
    do {
        recvd = recvmsg(sock, &msg, MSG_CMSG_CLOEXEC);
    } while (recvd < 0 && errno == EINTR);
    if (recvd != static_cast<ssize_t>(sizeof(reply))) {
        return false;
    }

    for (struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg); cmsg != nullptr; cmsg = CMSG_NXTHDR(&msg, cmsg)) {
        if (cmsg->cmsg_level == SOL_SOCKET
                && cmsg->cmsg_type == SCM_RIGHTS
                && cmsg->cmsg_len >= CMSG_LEN(sizeof(int))) {
            memcpy(&outFd, CMSG_DATA(cmsg), sizeof(int));
            break;
        }
    }
    return true;
}

uint8_t *readDexFileAlloc(int fd, size_t &outSize) {
    outSize = 0;
    if (fd < 0) return nullptr;
    struct stat st {};
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        return nullptr;
    }
    if (st.st_size <= 0 || static_cast<uint64_t>(st.st_size) > kMaxDexBytes) {
        return nullptr;
    }
    const auto sz = static_cast<size_t>(st.st_size);
    auto *buf = static_cast<uint8_t *>(malloc(sz));
    if (buf == nullptr) {
        return nullptr;
    }
    if (!readFileExact(fd, buf, sz) || !isValidDexMagic(buf, sz)) {
        free(buf);
        return nullptr;
    }
    outSize = sz;
    return buf;
}

char *readTextFileAlloc(int fd, size_t maxBytes, size_t &outSize) {
    outSize = 0;
    if (fd < 0) return nullptr;
    struct stat st {};
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        return nullptr;
    }
    if (st.st_size < 0 || static_cast<uint64_t>(st.st_size) > maxBytes) {
        return nullptr;
    }
    const auto sz = static_cast<size_t>(st.st_size);
    auto *buf = static_cast<char *>(malloc(sz + 1u));
    if (buf == nullptr) {
        return nullptr;
    }
    if (sz > 0 && !readFileExact(fd, buf, sz)) {
        free(buf);
        return nullptr;
    }
    buf[sz] = '\0';
    outSize = sz;
    return buf;
}

bool clearJniException(JNIEnv *env, const char *step) {
    if (env->ExceptionCheck()) {
        if (step != nullptr) {
            LOGW("JNI exception at %s", step);
        }
        env->ExceptionClear();
        return true;
    }
    return false;
}

struct LocalFrameGuard {
    JNIEnv *env;
    bool active;

    LocalFrameGuard(JNIEnv *e, jint capacity)
        : env(e), active(e != nullptr && e->PushLocalFrame(capacity) == JNI_OK) {}

    ~LocalFrameGuard() {
        if (active) {
            env->PopLocalFrame(nullptr);
        }
    }
};

struct DlcloseGuard {
    zygisk::Api *api;
    explicit DlcloseGuard(zygisk::Api *a) : api(a) {}
    ~DlcloseGuard() {
        if (api != nullptr) {
            api->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
        }
    }
};

// Companion-side stat-validated scope.conf cache for rebootless whitelist updates.
struct CompanionScopeCache {
    pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
    bool loaded = false;
    dev_t dev = 0;
    ino_t ino = 0;
    size_t file_size = 0;
    time_t mtime_sec = 0;
    long mtime_nsec = 0;
    char *raw_buf = nullptr;
    const char **entries = nullptr;
    size_t entry_count = 0;
};

// Companion-side stat-validated sealed memfd cache for rebootless DEX hot updates.
struct CompanionMemfdCache {
    pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
    int mfd = -1;
    size_t size = 0;
    dev_t dev = 0;
    ino_t ino = 0;
    time_t mtime_sec = 0;
    long mtime_nsec = 0;
};

CompanionScopeCache g_scope_cache;
CompanionMemfdCache g_dex_cache;

void resetScopeCacheLocked() {
    free(g_scope_cache.entries);
    free(g_scope_cache.raw_buf);
    g_scope_cache.entries = nullptr;
    g_scope_cache.raw_buf = nullptr;
    g_scope_cache.entry_count = 0;
    g_scope_cache.loaded = false;
    g_scope_cache.dev = 0;
    g_scope_cache.ino = 0;
    g_scope_cache.file_size = 0;
    g_scope_cache.mtime_sec = 0;
    g_scope_cache.mtime_nsec = 0;
}

bool isProcessScopedInCompanion(const char *procName, void *selfSym) {
    if (procName == nullptr || procName[0] == '\0') {
        return false;
    }

    char scopePath[512];
    if (!resolveModuleFilePath(scopePath, sizeof(scopePath), kScopeRelPath, selfSym)) {
        pthread_mutex_lock(&g_scope_cache.mu);
        resetScopeCacheLocked();
        pthread_mutex_unlock(&g_scope_cache.mu);
        return false;
    }

    struct stat st {};
    if (stat(scopePath, &st) != 0 || !S_ISREG(st.st_mode)
            || st.st_size < 0 || static_cast<uint64_t>(st.st_size) > kMaxScopeBytes) {
        pthread_mutex_lock(&g_scope_cache.mu);
        resetScopeCacheLocked();
        pthread_mutex_unlock(&g_scope_cache.mu);
        return false;
    }

    bool matched = false;
    pthread_mutex_lock(&g_scope_cache.mu);

    bool cacheHit = (g_scope_cache.loaded
            && g_scope_cache.dev == st.st_dev
            && g_scope_cache.ino == st.st_ino
            && g_scope_cache.file_size == static_cast<size_t>(st.st_size)
            && g_scope_cache.mtime_sec == st.st_mtim.tv_sec
            && g_scope_cache.mtime_nsec == st.st_mtim.tv_nsec);

    if (!cacheHit) {
        int fd;
        do {
            fd = open(scopePath, O_RDONLY | O_CLOEXEC);
        } while (fd < 0 && errno == EINTR);
        if (fd >= 0) {
            size_t fileBytes = 0;
            char *raw = readTextFileAlloc(fd, kMaxScopeBytes, fileBytes);
            close(fd);
            if (raw != nullptr) {
                const char *tmpEntries[kMaxScopeEntries];
                size_t count = parseScopeBufferInPlace(raw, fileBytes, tmpEntries, kMaxScopeEntries);
                const char **entriesCopy = nullptr;
                bool allocOk = true;
                if (count > 0) {
                    entriesCopy = static_cast<const char **>(malloc(count * sizeof(const char *)));
                    if (entriesCopy != nullptr) {
                        memcpy(entriesCopy, tmpEntries, count * sizeof(const char *));
                    } else {
                        allocOk = false;
                    }
                }
                if (allocOk) {
                    resetScopeCacheLocked();
                    g_scope_cache.raw_buf = raw;
                    g_scope_cache.entries = entriesCopy;
                    g_scope_cache.entry_count = count;
                    g_scope_cache.loaded = true;
                    g_scope_cache.dev = st.st_dev;
                    g_scope_cache.ino = st.st_ino;
                    g_scope_cache.file_size = static_cast<size_t>(st.st_size);
                    g_scope_cache.mtime_sec = st.st_mtim.tv_sec;
                    g_scope_cache.mtime_nsec = st.st_mtim.tv_nsec;
                    LOGI("companion refreshed scope.conf (%zu entries) from %s", count, scopePath);
                } else {
                    free(raw);
                }
            }
        }
    }

    for (size_t i = 0; i < g_scope_cache.entry_count; i++) {
        if (strcmp(g_scope_cache.entries[i], procName) == 0) {
            matched = true;
            break;
        }
    }

    pthread_mutex_unlock(&g_scope_cache.mu);
    return matched;
}

jobject createJvmOwnedDirectBufferFromRaw(JNIEnv *env, const void *srcPtr, jsize len) {
    jclass bbCls = env->FindClass("java/nio/ByteBuffer");
    if (clearJniException(env, "FindClass(ByteBuffer)") || bbCls == nullptr) {
        return nullptr;
    }

    // Fast path: copy directly from memfd mmap view into a JVM-owned DirectByteBuffer
    // without allocating an intermediate Java byte[] array.
    jmethodID allocDirect = env->GetStaticMethodID(bbCls, "allocateDirect", "(I)Ljava/nio/ByteBuffer;");
    jmethodID putBuf = env->GetMethodID(bbCls, "put", "(Ljava/nio/ByteBuffer;)Ljava/nio/ByteBuffer;");
    jclass bufferCls = env->FindClass("java/nio/Buffer");
    jmethodID rewindMid = (bufferCls != nullptr)
            ? env->GetMethodID(bufferCls, "rewind", "()Ljava/nio/Buffer;")
            : nullptr;

    if (!clearJniException(env, nullptr)
            && allocDirect != nullptr
            && putBuf != nullptr
            && rewindMid != nullptr) {
        jobject srcView = env->NewDirectByteBuffer(const_cast<void *>(srcPtr), len);
        jobject dstBuf = env->CallStaticObjectMethod(bbCls, allocDirect, len);
        if (!clearJniException(env, nullptr) && srcView != nullptr && dstBuf != nullptr) {
            env->CallObjectMethod(dstBuf, putBuf, srcView);
            if (!clearJniException(env, nullptr)) {
                env->CallObjectMethod(dstBuf, rewindMid);
                if (!clearJniException(env, nullptr)) {
                    env->DeleteLocalRef(srcView);
                    return dstBuf;
                }
            }
        }
        clearJniException(env, nullptr);
        if (srcView != nullptr) env->DeleteLocalRef(srcView);
    }

    // Fallback: Java byte[] + ByteBuffer.wrap(byte[])
    jbyteArray arr = env->NewByteArray(len);
    if (clearJniException(env, "NewByteArray") || arr == nullptr) {
        return nullptr;
    }
    env->SetByteArrayRegion(arr, 0, len, static_cast<const jbyte *>(srcPtr));
    if (clearJniException(env, "SetByteArrayRegion")) {
        return nullptr;
    }
    jmethodID wrapMid = env->GetStaticMethodID(bbCls, "wrap", "([B)Ljava/nio/ByteBuffer;");
    if (clearJniException(env, "GetStaticMethodID(wrap)") || wrapMid == nullptr) {
        return nullptr;
    }
    jobject heapBuf = env->CallStaticObjectMethod(bbCls, wrapMid, arr);
    if (clearJniException(env, "ByteBuffer.wrap")) {
        return nullptr;
    }
    return heapBuf;
}

jobject reflectCurrentApplicationMethod(JNIEnv *env) {
    jclass atCls = env->FindClass("android/app/ActivityThread");
    if (clearJniException(env, nullptr) || atCls == nullptr) {
        return nullptr;
    }
    jmethodID curAppMid = env->GetStaticMethodID(
            atCls, "currentApplication", "()Landroid/app/Application;");
    if (clearJniException(env, nullptr) || curAppMid == nullptr) {
        env->DeleteLocalRef(atCls);
        return nullptr;
    }
    jobject reflected = env->ToReflectedMethod(atCls, curAppMid, JNI_TRUE);
    env->DeleteLocalRef(atCls);
    if (clearJniException(env, nullptr)) {
        return nullptr;
    }
    return reflected;
}

class ProtoHubZygiskModule : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api *api, JNIEnv *env) override {
        api_ = api;
        env_ = env;
    }

    void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
        if (args == nullptr || args->nice_name == nullptr) {
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }
        if (args->is_child_zygote != nullptr && *(args->is_child_zygote) == JNI_TRUE) {
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        const char *niceName = env_->GetStringUTFChars(args->nice_name, nullptr);
        size_t nameLen = 0;
        if (niceName != nullptr) {
            nameLen = strlen(niceName);
            if (nameLen > 0 && nameLen <= kMaxProcessNameLen) {
                memcpy(process_name_, niceName, nameLen + 1u);
            } else {
                process_name_[0] = '\0';
            }
            env_->ReleaseStringUTFChars(args->nice_name, niceName);
        }

        if (process_name_[0] == '\0') {
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        CompanionOutcome outcome = queryScopeAndLoadDexViaCompanion(process_name_, nameLen);
        if (outcome == CompanionOutcome::kNotScoped) {
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }
        if (outcome == CompanionOutcome::kTransportFailed) {
            if (!loadScopedDexViaModuleDir(process_name_)) {
                api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
                return;
            }
        }

        if (dex_ptr_ == nullptr || dex_size_ == 0) {
            LOGE("payload dex unavailable for %s; unloading", process_name_);
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        is_target_ = true;
        LOGI("preAppSpecialize matched %s (dex=%zu bytes, transport=%s)",
                process_name_, dex_size_, dex_is_mmap_ ? "sealed-memfd" : "buffer");
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs *) override {
        DlcloseGuard dlcloseGuard(api_);
        if (!is_target_ || dex_ptr_ == nullptr || dex_size_ == 0) {
            releaseDexMapping();
            return;
        }
        injectDexAndBootstrap();
    }

    void preServerSpecialize(zygisk::ServerSpecializeArgs *) override {
        api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
    }

private:
    zygisk::Api *api_ = nullptr;
    JNIEnv *env_ = nullptr;
    bool is_target_ = false;
    char process_name_[kMaxProcessNameLen + 1] = {};
    void *dex_ptr_ = nullptr;
    size_t dex_size_ = 0;
    bool dex_is_mmap_ = false;

    void releaseDexMapping() {
        if (dex_ptr_ != nullptr) {
            if (dex_is_mmap_) {
                munmap(dex_ptr_, dex_size_);
            } else {
                free(dex_ptr_);
            }
            dex_ptr_ = nullptr;
            dex_size_ = 0;
            dex_is_mmap_ = false;
        }
    }

    CompanionOutcome queryScopeAndLoadDexViaCompanion(const char *procName, size_t nameLen) {
        int cfd = api_->connectCompanion();
        if (cfd < 0) {
            return CompanionOutcome::kTransportFailed;
        }
        setSocketTimeoutMs(cfd, kCompanionSocketTimeoutMs);

        CompanionRequestHeader req {kCompanionMagic, static_cast<uint32_t>(nameLen)};
        if (!sendSocketExact(cfd, &req, sizeof(req))
                || !sendSocketExact(cfd, procName, nameLen)) {
            close(cfd);
            return CompanionOutcome::kTransportFailed;
        }

        CompanionReply reply {};
        int recvFd = -1;
        if (!recvReplyWithFd(cfd, reply, recvFd)) {
            if (recvFd >= 0) close(recvFd);
            close(cfd);
            return CompanionOutcome::kTransportFailed;
        }

        if (reply.mode == kReplyModeNotScoped) {
            if (recvFd >= 0) close(recvFd);
            close(cfd);
            return CompanionOutcome::kNotScoped;
        }

        if (reply.size == 0 || reply.size > kMaxDexBytes) {
            if (recvFd >= 0) close(recvFd);
            close(cfd);
            return CompanionOutcome::kTransportFailed;
        }

        if (reply.mode == kReplyModeMemfd && recvFd >= 0) {
            close(cfd);
            struct stat st {};
            bool statOk = (fstat(recvFd, &st) == 0 && static_cast<uint64_t>(st.st_size) == reply.size);
            void *mapped = statOk
                    ? mmap(nullptr, reply.size, PROT_READ, MAP_PRIVATE, recvFd, 0)
                    : MAP_FAILED;
            // Close memfd immediately before preAppSpecialize returns (zero open FDs across specialize).
            close(recvFd);

            if (mapped == MAP_FAILED) {
                LOGW("mmap on companion memfd failed (errno=%d)", errno);
                return CompanionOutcome::kTransportFailed;
            }
            if (!isValidDexMagic(mapped, reply.size)) {
                munmap(mapped, reply.size);
                return CompanionOutcome::kTransportFailed;
            }
            dex_ptr_ = mapped;
            dex_size_ = reply.size;
            dex_is_mmap_ = true;
            return CompanionOutcome::kLoaded;
        }

        if (recvFd >= 0) close(recvFd);

        if (reply.mode == kReplyModeInline) {
            auto *buf = static_cast<uint8_t *>(malloc(reply.size));
            bool ok = (buf != nullptr)
                    && recvSocketExact(cfd, buf, reply.size)
                    && isValidDexMagic(buf, reply.size);
            close(cfd);
            if (!ok) {
                free(buf);
                return CompanionOutcome::kTransportFailed;
            }
            dex_ptr_ = buf;
            dex_size_ = reply.size;
            dex_is_mmap_ = false;
            return CompanionOutcome::kLoaded;
        }

        close(cfd);
        return CompanionOutcome::kTransportFailed;
    }

    bool loadScopedDexViaModuleDir(const char *procName) {
        int dirFd = api_->getModuleDir();
        if (dirFd < 0) return false;

        int scopeFd;
        do {
            scopeFd = openat(dirFd, kScopeRelPath, O_RDONLY | O_CLOEXEC);
        } while (scopeFd < 0 && errno == EINTR);
        if (scopeFd < 0) {
            close(dirFd);
            return false;
        }

        size_t scopeLen = 0;
        char *scopeBuf = readTextFileAlloc(scopeFd, kMaxScopeBytes, scopeLen);
        close(scopeFd);
        bool matched = (scopeBuf != nullptr && matchProcessInScopeBuffer(scopeBuf, scopeLen, procName));
        free(scopeBuf);
        if (!matched) {
            close(dirFd);
            return false;
        }

        int dexFd;
        do {
            dexFd = openat(dirFd, kDexRelPath, O_RDONLY | O_CLOEXEC);
        } while (dexFd < 0 && errno == EINTR);
        close(dirFd);
        if (dexFd < 0) return false;

        size_t sz = 0;
        uint8_t *buf = readDexFileAlloc(dexFd, sz);
        close(dexFd);
        if (buf == nullptr) return false;

        dex_ptr_ = buf;
        dex_size_ = sz;
        dex_is_mmap_ = false;
        return true;
    }

    void injectDexAndBootstrap() {
        if (dex_size_ > static_cast<size_t>(INT_MAX)) {
            releaseDexMapping();
            return;
        }
        LocalFrameGuard frame(env_, 64);
        const auto len = static_cast<jsize>(dex_size_);

        jobject byteBuf = createJvmOwnedDirectBufferFromRaw(env_, dex_ptr_, len);
        // Release memfd VMA / native buffer immediately before executing Java bytecode.
        releaseDexMapping();

        if (byteBuf == nullptr) {
            LOGE("failed to prepare JVM DirectByteBuffer for payload dex");
            return;
        }

        jclass clCls = env_->FindClass("java/lang/ClassLoader");
        if (clearJniException(env_, "FindClass(ClassLoader)") || clCls == nullptr) {
            return;
        }
        jmethodID getSysCl = env_->GetStaticMethodID(
                clCls, "getSystemClassLoader", "()Ljava/lang/ClassLoader;");
        if (clearJniException(env_, "getSystemClassLoader") || getSysCl == nullptr) {
            return;
        }
        jobject sysCl = env_->CallStaticObjectMethod(clCls, getSysCl);
        if (clearJniException(env_, "CallStaticObjectMethod(getSystemClassLoader)")) {
            return;
        }

        jclass imdclCls = env_->FindClass("dalvik/system/InMemoryDexClassLoader");
        if (clearJniException(env_, "FindClass(InMemoryDexClassLoader)") || imdclCls == nullptr) {
            return;
        }
        jmethodID imdclInit = env_->GetMethodID(
                imdclCls, "<init>", "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
        if (clearJniException(env_, "InMemoryDexClassLoader.<init>") || imdclInit == nullptr) {
            return;
        }
        jobject dexLoader = env_->NewObject(imdclCls, imdclInit, byteBuf, sysCl);
        if (clearJniException(env_, "new InMemoryDexClassLoader") || dexLoader == nullptr) {
            return;
        }

        jmethodID loadClassMid = env_->GetMethodID(
                clCls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
        if (clearJniException(env_, "ClassLoader.loadClass") || loadClassMid == nullptr) {
            return;
        }
        jstring entryClassStr = env_->NewStringUTF(kEntryClassName);
        if (clearJniException(env_, "NewStringUTF(entryClass)") || entryClassStr == nullptr) {
            return;
        }
        auto entryCls = static_cast<jclass>(
                env_->CallObjectMethod(dexLoader, loadClassMid, entryClassStr));
        if (clearJniException(env_, "loadClass(ZygiskEntry)") || entryCls == nullptr) {
            return;
        }

        jmethodID onLoadMid = env_->GetStaticMethodID(entryCls, kEntryMethodName, kEntryMethodSig);
        if (clearJniException(env_, "GetStaticMethodID(onZygiskLoad)") || onLoadMid == nullptr) {
            return;
        }

        jstring procNameStr = env_->NewStringUTF(process_name_);
        if (clearJniException(env_, "NewStringUTF(processName)")) {
            procNameStr = nullptr;
        }
        jobject curAppMethod = reflectCurrentApplicationMethod(env_);

        env_->CallStaticVoidMethod(entryCls, onLoadMid, byteBuf, procNameStr, curAppMethod);
        if (clearJniException(env_, "ZygiskEntry.onZygiskLoad")) {
            return;
        }

        LOGI("Java runtime handed off for %s (memfd unmapped, dlclose scheduled)", process_name_);
    }
};

void companionHandler(int clientFd) {
    setSocketTimeoutMs(clientFd, kCompanionSocketTimeoutMs);

    CompanionRequestHeader req {};
    if (!recvSocketExact(clientFd, &req, sizeof(req))
            || req.magic != kCompanionMagic
            || req.nameLen == 0
            || req.nameLen > kMaxProcessNameLen) {
        CompanionReply err {0u, kReplyModeError};
        sendReplyWithFd(clientFd, err, -1);
        return;
    }

    char procName[kMaxProcessNameLen + 1];
    if (!recvSocketExact(clientFd, procName, req.nameLen)) {
        CompanionReply err {0u, kReplyModeError};
        sendReplyWithFd(clientFd, err, -1);
        return;
    }
    procName[req.nameLen] = '\0';

    void *selfSym = reinterpret_cast<void *>(&companionHandler);
    if (!isProcessScopedInCompanion(procName, selfSym)) {
        CompanionReply notScoped {0u, kReplyModeNotScoped};
        sendReplyWithFd(clientFd, notScoped, -1);
        return;
    }

    char dexPath[512];
    if (!resolveModuleFilePath(dexPath, sizeof(dexPath), kDexRelPath, selfSym)) {
        LOGE("companion could not locate %s", kDexRelPath);
        CompanionReply err {0u, kReplyModeError};
        sendReplyWithFd(clientFd, err, -1);
        return;
    }

    struct stat st {};
    if (stat(dexPath, &st) != 0 || !S_ISREG(st.st_mode)
            || st.st_size <= 0 || static_cast<uint64_t>(st.st_size) > kMaxDexBytes) {
        LOGE("companion invalid dex stat for %s", dexPath);
        CompanionReply err {0u, kReplyModeError};
        sendReplyWithFd(clientFd, err, -1);
        return;
    }

    int dupMemfd = -1;
    size_t dexSize = 0;
    uint8_t *fallbackInline = nullptr;

    pthread_mutex_lock(&g_dex_cache.mu);
    bool cacheHit = (g_dex_cache.mfd >= 0
            && g_dex_cache.dev == st.st_dev
            && g_dex_cache.ino == st.st_ino
            && g_dex_cache.size == static_cast<size_t>(st.st_size)
            && g_dex_cache.mtime_sec == st.st_mtim.tv_sec
            && g_dex_cache.mtime_nsec == st.st_mtim.tv_nsec);

    if (cacheHit) {
        dupMemfd = fcntl(g_dex_cache.mfd, F_DUPFD_CLOEXEC, 0);
        dexSize = g_dex_cache.size;
    } else {
        int fd;
        do {
            fd = open(dexPath, O_RDONLY | O_CLOEXEC);
        } while (fd < 0 && errno == EINTR);
        if (fd >= 0) {
            uint8_t *raw = readDexFileAlloc(fd, dexSize);
            close(fd);
            if (raw != nullptr) {
                int newMfd = createSealedMemfdFromBuffer(raw, dexSize);
                if (newMfd >= 0) {
                    if (g_dex_cache.mfd >= 0) close(g_dex_cache.mfd);
                    g_dex_cache.mfd = newMfd;
                    g_dex_cache.size = dexSize;
                    g_dex_cache.dev = st.st_dev;
                    g_dex_cache.ino = st.st_ino;
                    g_dex_cache.mtime_sec = st.st_mtim.tv_sec;
                    g_dex_cache.mtime_nsec = st.st_mtim.tv_nsec;
                    dupMemfd = fcntl(g_dex_cache.mfd, F_DUPFD_CLOEXEC, 0);
                    free(raw);
                    LOGI("companion refreshed sealed memfd (%zu bytes) from %s", dexSize, dexPath);
                } else {
                    // Kernel without memfd_create: fall back to inline stream over Unix socket.
                    fallbackInline = raw;
                }
            }
        }
    }
    pthread_mutex_unlock(&g_dex_cache.mu);

    if (dupMemfd >= 0 && dexSize > 0) {
        CompanionReply ok {static_cast<uint32_t>(dexSize), kReplyModeMemfd};
        sendReplyWithFd(clientFd, ok, dupMemfd);
        close(dupMemfd);
        return;
    }

    if (fallbackInline != nullptr && dexSize > 0) {
        CompanionReply ok {static_cast<uint32_t>(dexSize), kReplyModeInline};
        if (sendReplyWithFd(clientFd, ok, -1)) {
            sendSocketExact(clientFd, fallbackInline, dexSize);
        }
        free(fallbackInline);
        return;
    }

    CompanionReply err {0u, kReplyModeError};
    sendReplyWithFd(clientFd, err, -1);
}

} // namespace

REGISTER_ZYGISK_MODULE(ProtoHubZygiskModule)
REGISTER_ZYGISK_COMPANION(companionHandler)
