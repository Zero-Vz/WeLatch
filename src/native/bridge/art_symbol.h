#pragma once

#include <cstdint>
#include <string>
#include <string_view>

namespace welatch {

// Resolves symbols from libart.so, including .symtab entries that dlsym cannot see.
class ArtSymbol {
public:
    static ArtSymbol &instance();

    bool init();
    void *resolve(std::string_view name, bool prefix) const;
    // Diagnostics: how many symbols were parsed, and how many live in the art:: namespace.
    void stats(int &total, int &art) const;
    // Resolve by stable name prefix (mangled signatures change across ART versions, the
    // name part does not). Returns the matched symbol name through `matched` when given.
    void *resolve_fuzzy(std::string_view name, std::string *matched) const;

private:
    ArtSymbol() = default;
    bool parse(const std::string &path, uintptr_t base);

    uintptr_t base_ = 0;
    bool ready_ = false;
};

}  // namespace welatch
