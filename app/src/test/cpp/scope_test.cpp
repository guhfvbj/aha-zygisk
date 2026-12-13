#include "../../main/cpp/scope.hpp"

#include <assert.h>

int main() {
    using namespace protohub;
    const char *entries[kMaxScopeEntries];
    size_t count = 0;
    char normal[] = " # only a comment\r\n\tcom.example.demo  # app\ncom.example.demo:worker_2";
    assert(parseScope(normal, sizeof(normal) - 1, entries, count));
    assert(count == 2);
    assert(strcmp(entries[0], "com.example.demo") == 0);
    assert(strcmp(entries[1], "com.example.demo:worker_2") == 0);

    char empty[] = "# no entries\n \r\n";
    assert(parseScope(empty, sizeof(empty) - 1, entries, count) && count == 0);
    char invalid[] = "com.example.demo\ncom.example.*\n";
    assert(!parseScope(invalid, sizeof(invalid) - 1, entries, count) && count == 0);
    char embedded[] = "com.example.demo\0anything\n";
    assert(!parseScope(embedded, sizeof(embedded) - 1, entries, count) && count == 0);

    char many[4 * (kMaxScopeEntries + 1) + 1] = {};
    for (size_t i = 0; i <= kMaxScopeEntries; ++i) memcpy(many + 4 * i, "a.b\n", 4);
    assert(!parseScope(many, sizeof(many) - 1, entries, count) && count == 0);

    char names[][20] = {"a", "a.b:", "a..b", ".a.b", "a.b::x", "a.b:/x", "a.b:.", "a.b c.d"};
    for (auto &name : names) assert(!validProcessName(name, strlen(name)));
    char large[kMaxProcessNameLen + 1];
    memset(large, 'x', sizeof(large));
    large[1] = '.';
    assert(validProcessName(large, kMaxProcessNameLen));
    assert(!validProcessName(large, sizeof(large)));
    return 0;
}
