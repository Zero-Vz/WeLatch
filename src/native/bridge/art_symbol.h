#pragma once

#include <cstddef>
#include <functional>
#include <string>
#include <string_view>

namespace welatch {

// Resolves symbols from libart.so, including .symtab entries that dlsym cannot see.
class ArtSymbol {
public:
    static ArtSymbol &instance();

    bool init();
    void *resolve(std::string_view name, bool prefix) const;

private:
    ArtSymbol() = default;
    bool parse(const std::string &path, uintptr_t base, size_t size);

    uintptr_t base_ = 0;
    // map of symbol name -> offset
    struct Entry { uintptr_t offset; };
    std::string blob_;                 // raw file bytes
    bool ready_ = false;
};

}  // namespace welatch
