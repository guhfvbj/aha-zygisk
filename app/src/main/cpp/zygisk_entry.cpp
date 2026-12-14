#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <unistd.h>

#include "scope.hpp"
#include "zygisk.hpp"

namespace {

constexpr const char *kLogTag = "ProtoHubZygisk";
using protohub::kMaxProcessNameLen;
using protohub::kMaxScopeBytes;
using protohub::kMaxScopeEntries;

constexpr const char *kDisablePath = "/data/adb/modules/protohub_zygisk/disable";
constexpr const char *kRemovePath = "/data/adb/modules/protohub_zygisk/remove";
constexpr const char *kScopePath = "/data/adb/modules/protohub_zygisk/scope.conf";
constexpr const char *kDexPath = "/data/adb/modules/protohub_zygisk/dex/classes.dex";
constexpr const char *kDexRelPath = "dex/classes.dex";
constexpr const char *kEntryClassName = "com.protohub.zygisk.ZygiskEntry";
constexpr const char *kEntryMethodName = "onZygiskLoad";
constexpr const char *kEntryMethodSig = "(Ljava/nio/ByteBuffer;Ljava/lang/String;Ljava/lang/reflect/Method;)V";

constexpr uint32_t kCompanionMagic = 0x50485A53u;       // "PHZS" (memfd preferred, inline fallback)
constexpr uint32_t kCompanionMagicInline = 0x50485A49u; // "PHZI" (explicit inline Unix stream)
constexpr size_t kMaxDexBytes = 16u * 1024u * 1024u;
constexpr int kCompanionSocketTimeoutMs = 1500;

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
#ifndef F_GET_SEALS
#define F_GET_SEALS 1034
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

constexpr int kRequiredSeals = F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_WRITE | F_SEAL_SEAL;

struct CompanionRequestHeader {
    uint32_t magic;
    uint32_t nameLen;
};

struct CompanionReply {
    uint32_t size;
    uint32_t mode;
};

static_assert(sizeof(CompanionRequestHeader) == 8 && sizeof(CompanionReply) == 8);

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, kLogTag, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, kLogTag, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, kLogTag, __VA_ARGS__)

void setSocketTimeoutMsBestEffort(int fd, int timeoutMs) {
    if (fd < 0) return;
    struct timeval tv {};
    tv.tv_sec = timeoutMs / 1000;
    tv.tv_usec = (timeoutMs % 1000) * 1000;
    if (setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv)) != 0) {
        LOGW("setsockopt(SO_RCVTIMEO) failed (errno=%d); continuing", errno);
    }
    if (setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv)) != 0) {
        LOGW("setsockopt(SO_SNDTIMEO) failed (errno=%d); continuing", errno);
    }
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
    if (!buf || size < 8 || memcmp(buf, "dex\n", 4) != 0) return false;
    const auto *bytes = static_cast<const uint8_t *>(buf);
    for (size_t i = 4; i < 7; ++i) {
        if (bytes[i] < '0' || bytes[i] > '9') return false;
    }
    return bytes[7] == 0;
}

// Read only the published generation. A staged update can have a different native ABI.
bool moduleEnabled() {
    struct stat st {};
    if (lstat(kDisablePath, &st) == 0 || errno != ENOENT) return false;
    return lstat(kRemovePath, &st) != 0 && errno == ENOENT;
}

bool sameFile(const struct stat &a, const struct stat &b) {
    return a.st_dev == b.st_dev && a.st_ino == b.st_ino && a.st_size == b.st_size
            && a.st_mtim.tv_sec == b.st_mtim.tv_sec && a.st_mtim.tv_nsec == b.st_mtim.tv_nsec
            && a.st_ctim.tv_sec == b.st_ctim.tv_sec && a.st_ctim.tv_nsec == b.st_ctim.tv_nsec;
}

// A changed or partially written file cannot be published under an earlier cache key.
uint8_t *readSnapshot(const char *path, const struct stat &expected) {
    int fd;
    do {
        fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    } while (fd < 0 && errno == EINTR);
    if (fd < 0) return nullptr;
    struct stat observed {};
    uint8_t *buf = nullptr;
    if (fstat(fd, &observed) == 0 && S_ISREG(observed.st_mode) && sameFile(expected, observed)) {
        size_t size = static_cast<size_t>(expected.st_size);
        buf = static_cast<uint8_t *>(malloc(size + 1u));
        if (buf != nullptr) {
            buf[size] = 0;
            if (!readFileExact(fd, buf, size) || fstat(fd, &observed) != 0
                    || !sameFile(expected, observed) || lstat(path, &observed) != 0
                    || !sameFile(expected, observed)) {
                free(buf);
                buf = nullptr;
            }
        }
    }
    close(fd);
    return buf;
}

uint8_t *readRegularDexAlloc(int fd, size_t &outSize) {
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
    if (fcntl(mfd, F_ADD_SEALS, kRequiredSeals) != 0) {
        close(mfd);
        return -1;
    }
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

struct RecvDiag {
    ssize_t recvd = 0;
    int msgFlags = 0;
    int err = 0;
    int extraFds = 0;
};

bool recvReplyWithFd(int sock, CompanionReply &reply, int &outFd, RecvDiag *diag) {
    outFd = -1;
    memset(&reply, 0, sizeof(reply));
    if (diag != nullptr) {
        *diag = RecvDiag {};
    }

    struct iovec iov {};
    iov.iov_base = &reply;
    iov.iov_len = sizeof(reply);

    // Reserve ample ancillary control space so kernel-attached SCM_CREDENTIALS / SCM_SECURITY
    // headers never truncate SCM_RIGHTS.
    alignas(struct cmsghdr) char cbuf[CMSG_SPACE(sizeof(int)) + 256];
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

    int savedErrno = (recvd < 0) ? errno : 0;
    if (diag != nullptr) {
        diag->recvd = recvd;
        diag->msgFlags = msg.msg_flags;
        diag->err = savedErrno;
    }

    if (recvd <= 0) {
        return false;
    }

    // Drain SCM_RIGHTS descriptors so no fd leaks even on partial/truncated replies.
    // Non-SCM_RIGHTS ancillary headers (e.g. SCM_CREDENTIALS / SCM_SECURITY) are ignored safely.
    int extraFds = 0;
    for (struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg); cmsg != nullptr; cmsg = CMSG_NXTHDR(&msg, cmsg)) {
        if (cmsg->cmsg_level != SOL_SOCKET || cmsg->cmsg_type != SCM_RIGHTS) {
            continue;
        }
        if (cmsg->cmsg_len < CMSG_LEN(sizeof(int))) {
            continue;
        }
        size_t bytes = cmsg->cmsg_len - CMSG_LEN(0);
        for (size_t off = 0; off + sizeof(int) <= bytes; off += sizeof(int)) {
            int fd = -1;
            memcpy(&fd, reinterpret_cast<const uint8_t *>(CMSG_DATA(cmsg)) + off, sizeof(fd));
            if (outFd < 0) {
                outFd = fd;
            } else if (fd >= 0) {
                close(fd);
                extraFds++;
            }
        }
    }
    if (diag != nullptr) {
        diag->extraFds = extraFds;
    }

    if (recvd != static_cast<ssize_t>(sizeof(reply)) || (msg.msg_flags & MSG_TRUNC) != 0) {
        if (outFd >= 0) {
            close(outFd);
            outFd = -1;
        }
        return false;
    }

    if (extraFds > 0) {
        LOGW("recvReplyWithFd closed %d unexpected extra SCM_RIGHTS fd(s)", extraFds);
    }
    return true;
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

struct CompanionScopeCache {
    pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
    struct stat stamp {};
    char *raw = nullptr;
    const char *entries[kMaxScopeEntries] {};
    size_t count = 0;
};

struct CompanionDexCache {
    pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
    struct stat stamp {};
    int mfd = -1;
    uint8_t *raw = nullptr;
    size_t size = 0;
};

CompanionScopeCache g_scope_cache;
CompanionDexCache g_dex_cache;

void clearDexCacheLocked(CompanionDexCache &cache) {
    if (cache.mfd >= 0) {
        close(cache.mfd);
        cache.mfd = -1;
    }
    free(cache.raw);
    cache.raw = nullptr;
    cache.size = 0;
    memset(&cache.stamp, 0, sizeof(cache.stamp));
}

bool isProcessScopedInCompanion(const char *procName) {
    auto &cache = g_scope_cache;
    pthread_mutex_lock(&cache.mu);
    struct stat st {};
    bool previouslyActive = cache.count > 0;
    bool valid = moduleEnabled() && lstat(kScopePath, &st) == 0 && S_ISREG(st.st_mode)
            && st.st_size >= 0 && static_cast<uint64_t>(st.st_size) <= kMaxScopeBytes;
    if (!valid || cache.raw == nullptr || !sameFile(cache.stamp, st)) {
        free(cache.raw);
        cache.raw = nullptr;
        cache.count = 0;
        if (valid) {
            char *raw = reinterpret_cast<char *>(readSnapshot(kScopePath, st));
            if (raw != nullptr) {
                // A malformed file has an empty result until its metadata changes.
                protohub::parseScope(raw, static_cast<size_t>(st.st_size), cache.entries, cache.count);
                cache.raw = raw;
                cache.stamp = st;
            }
        }
    }
    bool matched = false;
    for (size_t i = 0; i < cache.count; ++i) {
        if (strcmp(cache.entries[i], procName) == 0) {
            matched = true;
            break;
        }
    }
    bool retired = previouslyActive && cache.count == 0;
    pthread_mutex_unlock(&cache.mu);
    if (retired) {
        pthread_mutex_lock(&g_dex_cache.mu);
        clearDexCacheLocked(g_dex_cache);
        pthread_mutex_unlock(&g_dex_cache.mu);
    }
    return matched;
}

jobject createJvmOwnedDirectBufferFromRaw(JNIEnv *env, const void *srcPtr, jsize len) {
    jclass bbCls = env->FindClass("java/nio/ByteBuffer");
    if (clearJniException(env, "FindClass(ByteBuffer)") || bbCls == nullptr) {
        return nullptr;
    }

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
        if (niceName == nullptr) {
            clearJniException(env_, nullptr);
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }
        size_t nameLen = strlen(niceName);
        bool valid = protohub::validProcessName(niceName, nameLen);
        if (valid) memcpy(process_name_, niceName, nameLen + 1u);
        env_->ReleaseStringUTFChars(args->nice_name, niceName);

        if (!valid || !queryScopeAndLoadDexViaCompanion(process_name_, nameLen)) {
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        is_target_ = true;
        LOGI("preAppSpecialize matched %s (dex=%zu bytes, transport=%s)",
                process_name_, dex_size_, dex_transport_);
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
    const char *dex_transport_ = "none";

    void releaseDexMapping() {
        if (dex_ptr_ != nullptr) {
            if (dex_is_mmap_) {
                munmap(dex_ptr_, dex_size_);
            } else {
                free(dex_ptr_);
            }
        }
        dex_ptr_ = nullptr;
        dex_size_ = 0;
        dex_is_mmap_ = false;
        dex_transport_ = "none";
    }

    bool mapValidatedMemfd(int recvFd, uint32_t expectedSize, const char *procName) {
        int seals = fcntl(recvFd, F_GET_SEALS);
        if (seals < 0) {
            int sealErr = errno;
            if (sealErr == EINVAL || sealErr == ENOSYS || sealErr == EPERM) {
                LOGW("F_GET_SEALS unavailable for %s (errno=%d); proceeding with fstat and DEX header verification",
                        procName, sealErr);
            } else {
                LOGW("F_GET_SEALS failed for %s (errno=%d)", procName, sealErr);
                close(recvFd);
                return false;
            }
        } else if ((seals & kRequiredSeals) != kRequiredSeals) {
            LOGW("memfd seals mismatch for %s (seals=0x%x, required=0x%x)",
                    procName, seals, kRequiredSeals);
            close(recvFd);
            return false;
        }

        struct stat st {};
        if (fstat(recvFd, &st) != 0 || !S_ISREG(st.st_mode)
                || static_cast<uint64_t>(st.st_size) != expectedSize) {
            LOGW("memfd fstat mismatch for %s (errno=%d, mode=0%o, st_size=%lld, reply=%u)",
                    procName, errno, static_cast<unsigned>(st.st_mode),
                    static_cast<long long>(st.st_size), expectedSize);
            close(recvFd);
            return false;
        }

        void *mapped = mmap(nullptr, expectedSize, PROT_READ, MAP_PRIVATE, recvFd, 0);
        int mmapErr = (mapped == MAP_FAILED) ? errno : 0;
        // Always close memfd before returning from preAppSpecialize so zero FDs remain open.
        close(recvFd);
        if (mapped == MAP_FAILED) {
            LOGW("mmap on companion memfd failed for %s (size=%u, errno=%d)",
                    procName, expectedSize, mmapErr);
            return false;
        }
        if (!isValidDexMagic(mapped, expectedSize)) {
            LOGW("invalid DEX header in companion memfd for %s (size=%u)", procName, expectedSize);
            munmap(mapped, expectedSize);
            return false;
        }
        dex_ptr_ = mapped;
        dex_size_ = expectedSize;
        dex_is_mmap_ = true;
        dex_transport_ = "sealed-memfd";
        return true;
    }

    bool readInlineDexFromSocket(int cfd, uint32_t expectedSize, const char *procName) {
        auto *buf = static_cast<uint8_t *>(malloc(expectedSize));
        bool ok = (buf != nullptr) && recvSocketExact(cfd, buf, expectedSize);
        int readErr = ok ? 0 : errno;
        if (!ok) {
            LOGW("companion inline DEX read failed for %s (size=%u, errno=%d)",
                    procName, expectedSize, readErr);
            free(buf);
            return false;
        }
        if (!isValidDexMagic(buf, expectedSize)) {
            LOGW("invalid DEX header in inline reply for %s (size=%u)", procName, expectedSize);
            free(buf);
            return false;
        }
        dex_ptr_ = buf;
        dex_size_ = expectedSize;
        dex_is_mmap_ = false;
        dex_transport_ = "companion-inline";
        return true;
    }

    bool loadDexViaCompanionInline(const char *procName, size_t nameLen) {
        int cfd = api_->connectCompanion();
        if (cfd < 0) {
            LOGW("companion inline reconnect failed for %s (errno=%d)", procName, errno);
            return false;
        }
        setSocketTimeoutMsBestEffort(cfd, kCompanionSocketTimeoutMs);

        CompanionRequestHeader req {kCompanionMagicInline, static_cast<uint32_t>(nameLen)};
        if (!sendSocketExact(cfd, &req, sizeof(req)) || !sendSocketExact(cfd, procName, nameLen)) {
            LOGW("companion inline request send failed for %s (errno=%d)", procName, errno);
            close(cfd);
            return false;
        }

        CompanionReply reply {};
        if (!recvSocketExact(cfd, &reply, sizeof(reply))) {
            LOGW("companion inline reply header failed for %s (errno=%d)", procName, errno);
            close(cfd);
            return false;
        }
        if (reply.mode != kReplyModeInline || reply.size == 0 || reply.size > kMaxDexBytes) {
            LOGW("companion inline reply rejected for %s (mode=%u, size=%u)",
                    procName, reply.mode, reply.size);
            close(cfd);
            return false;
        }

        bool ok = readInlineDexFromSocket(cfd, reply.size, procName);
        close(cfd);
        return ok;
    }

    // Secondary safety net invoked ONLY after Companion confirmed the process is scoped.
    bool loadDexViaModuleDir(const char *procName) {
        int dirFd = api_->getModuleDir();
        if (dirFd < 0) {
            LOGW("getModuleDir fallback failed for %s (errno=%d)", procName, errno);
            return false;
        }
        int dexFd;
        do {
            dexFd = openat(dirFd, kDexRelPath, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
        } while (dexFd < 0 && errno == EINTR);
        int openErr = (dexFd < 0) ? errno : 0;
        close(dirFd);
        if (dexFd < 0) {
            LOGW("openat(%s) fallback failed for %s (errno=%d)", kDexRelPath, procName, openErr);
            return false;
        }

        size_t sz = 0;
        uint8_t *buf = readRegularDexAlloc(dexFd, sz);
        close(dexFd);
        if (buf == nullptr) {
            LOGW("readRegularDexAlloc fallback failed for %s", procName);
            return false;
        }

        dex_ptr_ = buf;
        dex_size_ = sz;
        dex_is_mmap_ = false;
        dex_transport_ = "module-dir";
        return true;
    }

    bool queryScopeAndLoadDexViaCompanion(const char *procName, size_t nameLen) {
        int cfd = api_->connectCompanion();
        if (cfd < 0) {
            LOGW("connectCompanion failed for %s (errno=%d)", procName, errno);
            return false;
        }
        setSocketTimeoutMsBestEffort(cfd, kCompanionSocketTimeoutMs);

        CompanionRequestHeader req {kCompanionMagic, static_cast<uint32_t>(nameLen)};
        if (!sendSocketExact(cfd, &req, sizeof(req)) || !sendSocketExact(cfd, procName, nameLen)) {
            LOGW("companion request send failed for %s (errno=%d)", procName, errno);
            close(cfd);
            return false;
        }

        CompanionReply reply {};
        int recvFd = -1;
        RecvDiag diag {};
        if (!recvReplyWithFd(cfd, reply, recvFd, &diag)) {
            LOGW("companion recvReplyWithFd failed for %s (recvd=%zd, flags=0x%x, errno=%d)",
                    procName, diag.recvd, diag.msgFlags, diag.err);
            if (recvFd >= 0) close(recvFd);
            close(cfd);
            return false;
        }

        // Non-scoped processes exit silently with zero log spam.
        if (reply.mode == kReplyModeNotScoped) {
            if (recvFd >= 0) close(recvFd);
            close(cfd);
            return false;
        }

        if (reply.mode == kReplyModeError || reply.size == 0 || reply.size > kMaxDexBytes) {
            LOGW("companion rejected or invalid reply for %s (mode=%u, size=%u)",
                    procName, reply.mode, reply.size);
            if (recvFd >= 0) close(recvFd);
            close(cfd);
            return false;
        }

        if (reply.mode == kReplyModeMemfd) {
            close(cfd);
            if (recvFd >= 0 && mapValidatedMemfd(recvFd, reply.size, procName)) {
                return true;
            }
            // Kernel/SELinux stripped SCM_RIGHTS fd (e.g. MSG_CTRUNC) or memfd mmap was rejected;
            // process is confirmed scoped, so fall back immediately to companion inline socket stream
            // and then module-dir read.
            LOGI("memfd fd unavailable for %s (flags=0x%x); falling back to companion inline stream",
                    procName, diag.msgFlags);
            if (loadDexViaCompanionInline(procName, nameLen)) {
                return true;
            }
            return loadDexViaModuleDir(procName);
        }

        if (recvFd >= 0) close(recvFd);

        if (reply.mode == kReplyModeInline) {
            bool ok = readInlineDexFromSocket(cfd, reply.size, procName);
            close(cfd);
            if (ok) {
                return true;
            }
            return loadDexViaModuleDir(procName);
        }

        close(cfd);
        LOGW("unexpected companion reply mode=%u for %s", reply.mode, procName);
        return false;
    }

    void injectDexAndBootstrap() {
        if (dex_size_ > static_cast<size_t>(INT_MAX)) {
            releaseDexMapping();
            return;
        }
        LocalFrameGuard frame(env_, 64);
        if (!frame.active) {
            clearJniException(env_, "PushLocalFrame");
            releaseDexMapping();
            return;
        }
        const auto len = static_cast<jsize>(dex_size_);

        jobject byteBuf = createJvmOwnedDirectBufferFromRaw(env_, dex_ptr_, len);
        // Release memfd VMA / native buffer immediately before executing Java bytecode.
        releaseDexMapping();

        if (byteBuf == nullptr) {
            LOGE("failed to prepare JVM DirectByteBuffer for payload dex (%s)", process_name_);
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
        if (clearJniException(env_, "CallStaticObjectMethod(getSystemClassLoader)") || !sysCl) {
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
        if (clearJniException(env_, "NewStringUTF(processName)") || !procNameStr) return;
        jobject curAppMethod = reflectCurrentApplicationMethod(env_);
        if (curAppMethod == nullptr) {
            LOGW("reflectCurrentApplicationMethod returned null for %s; using Java-side Application resolution",
                    process_name_);
        }

        env_->CallStaticVoidMethod(entryCls, onLoadMid, byteBuf, procNameStr, curAppMethod);
        if (clearJniException(env_, "ZygiskEntry.onZygiskLoad")) {
            return;
        }

        LOGI("Java runtime handed off for %s (dex buffer released, dlclose scheduled)", process_name_);
    }
};

void companionHandler(int clientFd) {
    setSocketTimeoutMsBestEffort(clientFd, kCompanionSocketTimeoutMs);

    CompanionRequestHeader req {};
    bool validMagic = recvSocketExact(clientFd, &req, sizeof(req))
            && (req.magic == kCompanionMagic || req.magic == kCompanionMagicInline)
            && req.nameLen > 0
            && req.nameLen <= kMaxProcessNameLen;
    if (!validMagic) {
        CompanionReply err {0u, kReplyModeError};
        sendReplyWithFd(clientFd, err, -1);
        return;
    }

    char procName[kMaxProcessNameLen + 1];
    if (!recvSocketExact(clientFd, procName, req.nameLen)
            || !protohub::validProcessName(procName, req.nameLen)) {
        CompanionReply err {0u, kReplyModeError};
        sendReplyWithFd(clientFd, err, -1);
        return;
    }
    procName[req.nameLen] = '\0';

    if (!isProcessScopedInCompanion(procName)) {
        sendReplyWithFd(clientFd, {0u, kReplyModeNotScoped}, -1);
        return;
    }

    const bool wantInline = (req.magic == kCompanionMagicInline);
    int dupMemfd = -1;
    uint8_t *inlineCopy = nullptr;
    size_t dexSize = 0;

    auto &cache = g_dex_cache;
    pthread_mutex_lock(&cache.mu);
    struct stat st {};
    bool valid = lstat(kDexPath, &st) == 0 && S_ISREG(st.st_mode)
            && st.st_size > 0 && static_cast<uint64_t>(st.st_size) <= kMaxDexBytes;
    if (!valid || cache.raw == nullptr || !sameFile(cache.stamp, st)) {
        clearDexCacheLocked(cache);
        if (valid) {
            size_t size = static_cast<size_t>(st.st_size);
            uint8_t *raw = readSnapshot(kDexPath, st);
            if (isValidDexMagic(raw, size)) {
                cache.raw = raw;
                cache.size = size;
                cache.stamp = st;
                cache.mfd = createSealedMemfdFromBuffer(raw, size);
            } else {
                free(raw);
            }
        }
    }

    if (cache.raw != nullptr && cache.size > 0) {
        dexSize = cache.size;
        if (!wantInline && cache.mfd >= 0) {
            dupMemfd = fcntl(cache.mfd, F_DUPFD_CLOEXEC, 0);
        }
        if (dupMemfd < 0) {
            // Either caller explicitly requested inline stream (PHZI), memfd creation failed,
            // or F_DUPFD_CLOEXEC failed; snapshot cached bytes before releasing mutex.
            inlineCopy = static_cast<uint8_t *>(malloc(dexSize));
            if (inlineCopy != nullptr) {
                memcpy(inlineCopy, cache.raw, dexSize);
            }
        }
    }
    pthread_mutex_unlock(&cache.mu);

    if (dupMemfd >= 0 && dexSize > 0) {
        sendReplyWithFd(clientFd, {static_cast<uint32_t>(dexSize), kReplyModeMemfd}, dupMemfd);
        close(dupMemfd);
        return;
    }
    if (inlineCopy != nullptr && dexSize > 0) {
        CompanionReply inlineReply {static_cast<uint32_t>(dexSize), kReplyModeInline};
        bool hdrOk = wantInline
                ? sendSocketExact(clientFd, &inlineReply, sizeof(inlineReply))
                : sendReplyWithFd(clientFd, inlineReply, -1);
        if (hdrOk) {
            (void) sendSocketExact(clientFd, inlineCopy, dexSize);
        }
        free(inlineCopy);
        return;
    }
    sendReplyWithFd(clientFd, {0u, kReplyModeError}, -1);
}

} // namespace

REGISTER_ZYGISK_MODULE(ProtoHubZygiskModule)
REGISTER_ZYGISK_COMPANION(companionHandler)
