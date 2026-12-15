#pragma once

#include <stddef.h>
#include <string.h>

namespace aha {

constexpr size_t kMaxProcessNameLen = 255;
constexpr size_t kMaxScopeBytes = 64 * 1024;
constexpr size_t kMaxScopeEntries = 256;

inline bool letter(char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
}

inline bool word(char c) {
    return letter(c) || (c >= '0' && c <= '9') || c == '_';
}

// Validates a concrete Android process name with an optional ':suffix' (no wildcards).
inline bool validProcessName(const char *name, size_t size) {
    if (!name || size == 0 || size > kMaxProcessNameLen) return false;
    bool first = true;
    bool hasDot = false;
    bool suffix = false;
    for (size_t i = 0; i < size; ++i) {
        const char c = name[i];
        if (suffix) {
            if (!word(c) && (first || c != '.')) return false;
        } else if (first) {
            if (!letter(c)) return false;
        } else if (c == '.') {
            hasDot = true;
            first = true;
            continue;
        } else if (c == ':') {
            suffix = true;
            first = true;
            continue;
        } else if (!word(c)) {
            return false;
        }
        first = false;
    }
    return hasDot && !first;
}

// Validates a scope.conf entry: 'pkg', 'pkg:suffix', 'pkg:*', or 'pkg:prefix*'.
// '*' is strictly allowed only as the final character of the ':suffix' segment.
inline bool validScopeEntry(const char *name, size_t size) {
    if (!name || size == 0 || size > kMaxProcessNameLen) return false;
    bool first = true;
    bool hasDot = false;
    bool suffix = false;
    bool wildcardEnded = false;
    for (size_t i = 0; i < size; ++i) {
        if (wildcardEnded) return false;
        const char c = name[i];
        if (suffix) {
            if (c == '*') {
                wildcardEnded = true;
                first = false;
                continue;
            }
            if (!word(c) && (first || c != '.')) return false;
        } else if (first) {
            if (!letter(c)) return false;
        } else if (c == '.') {
            hasDot = true;
            first = true;
            continue;
        } else if (c == ':') {
            suffix = true;
            first = true;
            continue;
        } else if (!word(c)) {
            return false;
        }
        first = false;
    }
    return hasDot && !first;
}

// Matches a concrete Android process name against a validated scope.conf entry.
// Exact entries require full string equality; trailing '*' entries require prefix equality
// (and 'pkg:*' requires at least one suffix character after ':').
inline bool matchesScopeEntry(const char *entry, const char *procName) {
    if (!entry || !procName) return false;
    const size_t entryLen = strlen(entry);
    if (entryLen == 0) return false;
    if (entry[entryLen - 1] == '*') {
        const size_t prefixLen = entryLen - 1;
        if (prefixLen == 0) return false;
        const size_t procLen = strlen(procName);
        if (procLen < prefixLen) return false;
        if (memcmp(entry, procName, prefixLen) != 0) return false;
        if (entry[prefixLen - 1] == ':') {
            return procLen > prefixLen;
        }
        return true;
    }
    return strcmp(entry, procName) == 0;
}

inline bool blank(char c) {
    return c == ' ' || c == '\t' || c == '\r' || c == '\v' || c == '\f';
}

// The caller reserves one extra byte for the final terminator. Publish only a complete parse.
inline bool parseScope(char *buf, size_t len, const char **entries, size_t &count) {
    count = 0;
    if (!buf || !entries || len > kMaxScopeBytes || memchr(buf, '\0', len)) return false;
    size_t used = 0;
    for (size_t pos = 0; pos < len;) {
        size_t start = pos;
        while (pos < len && buf[pos] != '\n') ++pos;
        size_t end = pos;
        if (pos < len) ++pos;
        for (size_t i = start; i < end; ++i) {
            if (buf[i] == '#') {
                end = i;
                break;
            }
        }
        while (start < end && blank(buf[start])) ++start;
        while (start < end && blank(buf[end - 1])) --end;
        if (start == end) continue;
        if (used >= kMaxScopeEntries || !validScopeEntry(buf + start, end - start)) return false;
        buf[end] = '\0';
        entries[used++] = buf + start;
    }
    count = used;
    return true;
}

} // namespace aha
