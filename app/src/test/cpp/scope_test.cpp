#include "../../main/cpp/scope.hpp"

#include <assert.h>

int main() {
    using namespace aha;
    const char *entries[kMaxScopeEntries];
    size_t count = 0;
    char normal[] =
            " # only a comment\r\n"
            "\tcom.example.demo  # app\n"
            "com.example.demo:worker_2\n"
            "com.tencent.mm:appbrand*\n"
            "com.tencent.mm:*\n";
    assert(parseScope(normal, sizeof(normal) - 1, entries, count));
    assert(count == 4);
    assert(strcmp(entries[0], "com.example.demo") == 0);
    assert(strcmp(entries[1], "com.example.demo:worker_2") == 0);
    assert(strcmp(entries[2], "com.tencent.mm:appbrand*") == 0);
    assert(strcmp(entries[3], "com.tencent.mm:*") == 0);

    char empty[] = "# no entries\n \r\n";
    assert(parseScope(empty, sizeof(empty) - 1, entries, count) && count == 0);
    char invalid[] = "com.example.demo\ncom.example.*\n";
    assert(!parseScope(invalid, sizeof(invalid) - 1, entries, count) && count == 0);
    char embedded[] = "com.example.demo\0anything\n";
    assert(!parseScope(embedded, sizeof(embedded) - 1, entries, count) && count == 0);

    char many[4 * (kMaxScopeEntries + 1) + 1] = {};
    for (size_t i = 0; i <= kMaxScopeEntries; ++i) memcpy(many + 4 * i, "a.b\n", 4);
    assert(!parseScope(many, sizeof(many) - 1, entries, count) && count == 0);

    const char *badProcNames[] = {
            "a", "a.b:", "a..b", ".a.b", "a.b::x", "a.b:/x", "a.b:.", "a.b c.d",
            "a.b:*", "a.b:app*", "com.example.*"
    };
    for (auto *name : badProcNames) assert(!validProcessName(name, strlen(name)));

    const char *goodScopeEntries[] = {
            "com.tencent.mm",
            "com.tencent.mm:tools",
            "com.tencent.mm:*",
            "com.tencent.mm:appbrand*",
            "com.tencent.mm:tools.v2*",
            "a.b:0.test*"
    };
    for (auto *entry : goodScopeEntries) assert(validScopeEntry(entry, strlen(entry)));

    const char *badScopeEntries[] = {
            "a", "a:*", ":*", "*", "a.b:", "a.b:.", "a.b:.*", "a..b", ".a.b",
            "a.b::x", "a.b:/x", "a.b c.d", "com.example.*", "a.b*",
            "com.tencent.mm:**", "com.tencent.mm:app*brand", "com.tencent.mm:appbrand**"
    };
    for (auto *entry : badScopeEntries) assert(!validScopeEntry(entry, strlen(entry)));

    // matchesScopeEntry exact & trailing wildcard coverage
    assert(matchesScopeEntry("com.tencent.mm", "com.tencent.mm"));
    assert(!matchesScopeEntry("com.tencent.mm", "com.tencent.mm:appbrand0"));
    assert(matchesScopeEntry("com.tencent.mm:appbrand*", "com.tencent.mm:appbrand0"));
    assert(matchesScopeEntry("com.tencent.mm:appbrand*", "com.tencent.mm:appbrand1"));
    assert(matchesScopeEntry("com.tencent.mm:appbrand*", "com.tencent.mm:appbrand"));
    assert(!matchesScopeEntry("com.tencent.mm:appbrand*", "com.tencent.mm"));
    assert(!matchesScopeEntry("com.tencent.mm:appbrand*", "com.tencent.mm:push"));
    assert(!matchesScopeEntry("com.tencent.mm:appbrand*", "com.tencent.mm2:appbrand0"));
    assert(matchesScopeEntry("com.tencent.mm:*", "com.tencent.mm:appbrand0"));
    assert(matchesScopeEntry("com.tencent.mm:*", "com.tencent.mm:tools"));
    assert(!matchesScopeEntry("com.tencent.mm:*", "com.tencent.mm"));
    assert(!matchesScopeEntry("com.tencent.mm:*", "com.tencent.mm:"));
    assert(!matchesScopeEntry(nullptr, "com.tencent.mm"));
    assert(!matchesScopeEntry("com.tencent.mm", nullptr));

    char large[kMaxProcessNameLen + 1];
    memset(large, 'x', sizeof(large));
    large[1] = '.';
    assert(validProcessName(large, kMaxProcessNameLen));
    assert(!validProcessName(large, sizeof(large)));
    assert(validScopeEntry(large, kMaxProcessNameLen));
    assert(!validScopeEntry(large, sizeof(large)));
    return 0;
}
