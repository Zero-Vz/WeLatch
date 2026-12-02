#include "art_symbol.h"

#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <cstring>
#include <string>
#include <unordered_map>
#include <vector>

#define LOG_TAG "WeLatch"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace welatch {

struct SymEntry { uintptr_t offset = 0; };

static std::unordered_map<std::string, SymEntry> g_symbols;

ArtSymbol &ArtSymbol::instance() {
    static ArtSymbol s;
    return s;
}

// Find libart.so's load base and path from /proc/self/maps.
static bool find_libart(std::string &path, uintptr_t &base, size_t &size) {
    FILE *f = fopen("/proc/self/maps", "r");
    if (!f) return false;
    char line[512];
    bool found = false;
    while (fgets(line, sizeof(line), f)) {
        // Typical entries:
        //   7f...-7f... r--p ... /apex/com.android.art/lib64/libart.so
        // Pick the first mapping whose path ends with libart.so (r--p base).
        const char *p = strstr(line, "libart.so");
        if (!p) continue;
        // Make sure it is a path, not e.g. libart.so.bridge.
        char next = *(p + strlen("libart.so"));
        if (next != '\0' && next != '\n' && next != ' ') continue;
        uintptr_t lo = 0, hi = 0;
        if (sscanf(line, "%lx-%lx", &lo, &hi) == 2) {
            // Extract path after the permissions/offset fields.
            char perms[8] = {0};
            unsigned long offset = 0;
            int dev_major = 0, dev_minor = 0;
            unsigned long inode = 0;
            char pathbuf[512] = {0};
            if (sscanf(line, "%lx-%lx %7s %lx %x:%x %lu %511s",
                       &lo, &hi, perms, &offset, &dev_major, &dev_minor, &inode, pathbuf) >= 7) {
                if (strstr(pathbuf, "libart.so")) {
                    path = pathbuf;
                    base = lo - offset;  // ELF load bias
                    size = hi - lo;
                    found = true;
                    break;
                }
            }
        }
    }
    fclose(f);
    return found;
}

bool ArtSymbol::parse(const std::string &path, uintptr_t elf_base) {
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) { LOGE("ArtSymbol: open %s failed", path.c_str()); return false; }

    Elf64_Ehdr ehdr;
    if (read(fd, &ehdr, sizeof(ehdr)) != sizeof(ehdr)) { close(fd); return false; }
    if (ehdr.e_machine != EM_AARCH64 || ehdr.e_type != ET_DYN) { close(fd); return false; }

    size_t shnum = ehdr.e_shnum;
    size_t shoff = ehdr.e_shoff;
    size_t shentsize = ehdr.e_shentsize;
    if (shnum == 0 || shoff == 0) { close(fd); return false; }

    std::vector<Elf64_Shdr> sections(shnum);
    if (lseek(fd, shoff, SEEK_SET) < 0 ||
        read(fd, sections.data(), shnum * shentsize) != (ssize_t)(shnum * shentsize)) {
        close(fd); return false;
    }

    // e_shstrndx
    if (ehdr.e_shstrndx >= shnum) { close(fd); return false; }
    const Elf64_Shdr &shstr = sections[ehdr.e_shstrndx];
    std::vector<char> shstrtab(shstr.sh_size);
    if (lseek(fd, shstr.sh_offset, SEEK_SET) < 0 ||
        read(fd, shstrtab.data(), shstr.sh_size) != (ssize_t)shstr.sh_size) {
        close(fd); return false;
    }

    auto sectionName = [&](uint32_t idx) -> const char * {
        if (idx >= shstrtab.size()) return "";
        return &shstrtab[sections[idx].sh_name];
    };

    int parsed = 0;
    for (size_t i = 0; i < shnum; i++) {
        const Elf64_Shdr &sec = sections[i];
        if (sec.sh_type != SHT_SYMTAB && sec.sh_type != SHT_DYNSYM) continue;
        if (sec.sh_link >= shnum) continue;
        const Elf64_Shdr &strsec = sections[sec.sh_link];
        std::vector<char> strtab(strsec.sh_size);
        if (lseek(fd, strsec.sh_offset, SEEK_SET) < 0 ||
            read(fd, strtab.data(), strsec.sh_size) != (ssize_t)strsec.sh_size) continue;

        size_t count = sec.sh_size / sizeof(Elf64_Sym);
        std::vector<Elf64_Sym> syms(count);
        if (lseek(fd, sec.sh_offset, SEEK_SET) < 0 ||
            read(fd, syms.data(), sec.sh_size) != (ssize_t)sec.sh_size) continue;

        for (const Elf64_Sym &sym : syms) {
            if (sym.st_value == 0 || sym.st_shndx == SHN_UNDEF) continue;
            if (sym.st_name >= strtab.size()) continue;
            const char *name = &strtab[sym.st_name];
            if (!name || !*name) continue;
            // Prefer defined symbols; keep first occurrence (dynsym usually first).
            g_symbols.emplace(std::string(name), SymEntry{(uintptr_t)sym.st_value});
            parsed++;
        }
    }
    close(fd);
    LOGI("ArtSymbol: parsed %d symbols from %s (base=%llx)", parsed, path.c_str(),
         (unsigned long long)elf_base);
    return parsed > 0;
}

bool ArtSymbol::init() {
    if (ready_) return true;
    std::string path;
    uintptr_t base = 0;
    size_t size = 0;
    if (!find_libart(path, base, size)) {
        LOGE("ArtSymbol: libart.so not found in maps");
        return false;
    }
    base_ = base;
    if (!parse(path, base)) return false;
    ready_ = true;
    return true;
}

void ArtSymbol::stats(int &total, int &art) const {
    total = (int)g_symbols.size();
    art = 0;
    for (const auto &kv : g_symbols) {
        if (kv.first.rfind("_ZN3art", 0) == 0) art++;
    }
}

// Cut a mangled name right after its method-name segment: "_ZN3art11ClassLinker14Register-
// NativeEPNS_6ThreadE..." -> "_ZN3art11ClassLinker14RegisterNativeE". Parameter encodings
// change between ART versions; the name part stays stable.
static std::string stable_prefix(std::string_view name) {
    if (name.rfind("_Z", 0) != 0) return std::string(name);
    auto pos = name.rfind('E');
    if (pos == std::string_view::npos) return std::string(name);
    return std::string(name.substr(0, pos + 1));
}

void *ArtSymbol::resolve_fuzzy(std::string_view name, std::string *matched) const {
    if (!ready_) return nullptr;
    if (auto exact = resolve(name, false)) {
        if (matched) *matched = std::string(name);
        return exact;
    }
    std::string prefix = stable_prefix(name);
    if (prefix.size() < 8) prefix = std::string(name);
    const std::string *best = nullptr;
    for (const auto &kv : g_symbols) {
        if (kv.first.rfind(prefix, 0) != 0) continue;
        // Prefer the shortest match: closer to the requested overload.
        if (!best || kv.first.size() < best->size()) best = &kv.first;
    }
    if (!best) return nullptr;
    if (matched) *matched = *best;
    return (void *)(base_ + g_symbols.at(*best).offset);
}

void ArtSymbol::dump_matches(std::string_view needle, int limit,
                             std::vector<std::string> &out) const {
    int n = 0;
    for (const auto &kv : g_symbols) {
        if (kv.first.find(needle) == std::string::npos) continue;
        out.push_back(kv.first);
        if (++n >= limit) break;
    }
}

void *ArtSymbol::resolve(std::string_view name, bool prefix) const {
    if (!ready_) return nullptr;
    if (!prefix) {
        auto it = g_symbols.find(std::string(name));
        if (it != g_symbols.end()) return (void *)(base_ + it->second.offset);
        return nullptr;
    }
    for (const auto &kv : g_symbols) {
        if (kv.first.size() >= name.size() &&
            kv.first.compare(0, name.size(), name) == 0) {
            return (void *)(base_ + kv.second.offset);
        }
    }
    return nullptr;
}

}  // namespace welatch
