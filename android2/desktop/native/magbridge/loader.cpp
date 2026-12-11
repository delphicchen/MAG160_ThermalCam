// A minimal ELF64/AArch64 shared-object loader: maps PT_LOAD into guest memory, applies
// RELA relocations (RELATIVE, ABS64, GLOB_DAT, JUMP_SLOT — all the vendor .so uses),
// points imports at shim trampolines and runs the initializers.
#include "mb.h"

#include <cstdio>
#include <map>
#include <string>

namespace mb {

Image g_image;

namespace {
struct Ehdr { u8 ident[16]; u16 type, machine; u32 version; u64 entry, phoff, shoff; u32 flags;
              u16 ehsize, phentsize, phnum, shentsize, shnum, shstrndx; };
struct Phdr { u32 type, flags; u64 offset, vaddr, paddr, filesz, memsz, align; };
struct Shdr { u32 name, type; u64 flags, addr, offset, size; u32 link, info; u64 addralign, entsize; };
struct Sym  { u32 name; u8 info, other; u16 shndx; u64 value, size; };
struct Rela { u64 offset, info; i64 addend; };

constexpr u32 PT_LOAD = 1, PT_DYNAMIC = 2;
constexpr i64 DT_NULL = 0, DT_STRTAB = 5, DT_SYMTAB = 6, DT_RELA = 7, DT_RELASZ = 8,
              DT_INIT = 12, DT_JMPREL = 23, DT_PLTRELSZ = 2, DT_INIT_ARRAY = 25,
              DT_INIT_ARRAYSZ = 27;
constexpr u32 R_ABS64 = 257, R_GLOB_DAT = 1025, R_JUMP_SLOT = 1026, R_RELATIVE = 1027;

std::map<std::string, Shim>& imports() { static std::map<std::string, Shim> m; return m; }
std::map<std::string, u64>& data_objs() { static std::map<std::string, u64> m; return m; }

u64 g_init = 0, g_init_array = 0, g_init_array_n = 0;

// An import nobody wrote a shim for: stops with its name the first time it is called.
std::map<u32, std::string> g_missing;
void missing_shim(Cpu& c) {
    // the stub index is recovered from the return address: lr points into the caller,
    // so look the stub up by the PC that trapped instead
    u64 stub = c.pc() - 4;
    u32 idx = u32((stub - kStubBase) / 8);
    fatal("the vendor library called %s, which magbridge does not implement yet (lr %#llx)",
          stub_name(idx), (unsigned long long)c.lr());
}
}  // namespace

void register_imports(const ImportDef* defs, size_t n) {
    for (size_t i = 0; i < n; ++i) imports()[defs[i].name] = defs[i].fn;
}
Shim find_import(const char* name) {
    auto it = imports().find(name);
    return it == imports().end() ? nullptr : it->second;
}

u64 data_import(const char* name) {
    auto& m = data_objs();
    if (auto it = m.find(name); it != m.end()) return it->second;
    u64 p = 0;
    if (!std::strcmp(name, "__sF")) {
        p = static_data(3 * 152);               // bionic LP64 sizeof(FILE) = 152
    } else if (!std::strcmp(name, "_ctype_")) {
        p = static_data(257, 1);                // BSD ctype: [0] is EOF
        for (int c = 0; c < 256; ++c) {
            u8 f = 0;
            if (c < 128) {
                if (c >= 'A' && c <= 'Z') f |= 0x01;
                if (c >= 'a' && c <= 'z') f |= 0x02;
                if (c >= '0' && c <= '9') f |= 0x04;
                if (c == ' ' || (c >= 9 && c <= 13)) f |= 0x08;
                if (c > 32 && c < 127 && !((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9'))) f |= 0x10;
                if (c < 32 || c == 127) f |= 0x20;
                if ((c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')) f |= 0x40;
                if (c == ' ') f |= 0x80;
            }
            wr<u8>(p + 1 + u64(c), f);
        }
    } else {
        return 0;
    }
    m[name] = p;
    return p;
}

u64 Image::sym(const char* name) const {
    for (auto& e : exports) if (e.first == name) return e.second;
    return 0;
}

bool load_library(const char* path, std::string* err) {
    FILE* f = std::fopen(path, "rb");
    if (!f) { *err = std::string("cannot open ") + path; return false; }
    std::fseek(f, 0, SEEK_END);
    long size = std::ftell(f);
    std::fseek(f, 0, SEEK_SET);
    std::vector<u8> file(static_cast<size_t>(size));
    if (std::fread(file.data(), 1, file.size(), f) != file.size()) { std::fclose(f); *err = "short read"; return false; }
    std::fclose(f);

    auto& eh = *reinterpret_cast<const Ehdr*>(file.data());
    if (file.size() < sizeof(Ehdr) || std::memcmp(eh.ident, "\x7f" "ELF", 4) || eh.ident[4] != 2 || eh.machine != 183) {
        *err = "not an ELF64 AArch64 shared object"; return false;
    }
    auto ph = reinterpret_cast<const Phdr*>(file.data() + eh.phoff);
    u64 lo = ~0ull, hi = 0;
    for (int i = 0; i < eh.phnum; ++i) if (ph[i].type == PT_LOAD) {
        lo = std::min(lo, ph[i].vaddr & ~(kPageSize - 1));
        hi = std::max(hi, ph[i].vaddr + ph[i].memsz);
    }
    u64 bias = kImageBase - lo;
    if (hi + bias > kHeapBase) { *err = "library too large for the image area"; return false; }
    for (int i = 0; i < eh.phnum; ++i) if (ph[i].type == PT_LOAD)
        std::memcpy(H(bias + ph[i].vaddr), file.data() + ph[i].offset, ph[i].filesz);
    g_image.bias = bias; g_image.lo = lo + bias; g_image.hi = hi + bias; g_image.path = path;
    for (int i = 0; i < eh.phnum; ++i)
        if (ph[i].type == PT_LOAD && ph[i].offset == 0) { g_image.phdr = bias + ph[i].vaddr + eh.phoff; break; }
    g_image.phnum = eh.phnum;

    // the dynamic symbol table: its size comes from the section headers
    auto sh = reinterpret_cast<const Shdr*>(file.data() + eh.shoff);
    const Sym* syms = nullptr; u64 nsyms = 0; const char* strtab = nullptr;
    for (int i = 0; i < eh.shnum; ++i) if (sh[i].type == 11 /* SHT_DYNSYM */) {
        syms = reinterpret_cast<const Sym*>(file.data() + sh[i].offset);
        nsyms = sh[i].size / sizeof(Sym);
        strtab = reinterpret_cast<const char*>(file.data() + sh[sh[i].link].offset);
    }
    if (!syms) { *err = "no .dynsym"; return false; }

    const Phdr* dyn = nullptr;
    for (int i = 0; i < eh.phnum; ++i) if (ph[i].type == PT_DYNAMIC) dyn = &ph[i];
    if (!dyn) { *err = "no PT_DYNAMIC"; return false; }
    u64 rela = 0, relasz = 0, jmprel = 0, pltrelsz = 0;
    for (u64 p = bias + dyn->vaddr;; p += 16) {
        i64 tag = rd<i64>(p); u64 val = rd<u64>(p + 8);
        if (tag == DT_NULL) break;
        switch (tag) {
        case DT_RELA: rela = val; break;
        case DT_RELASZ: relasz = val; break;
        case DT_JMPREL: jmprel = val; break;
        case DT_PLTRELSZ: pltrelsz = val; break;
        case DT_INIT: g_init = val + bias; break;
        case DT_INIT_ARRAY: g_init_array = val + bias; break;
        case DT_INIT_ARRAYSZ: g_init_array_n = val / 8; break;
        default: break;
        }
    }

    for (u64 i = 0; i < nsyms; ++i)
        if (syms[i].shndx != 0 && syms[i].value && (syms[i].info >> 4) != 0 /* not LOCAL */)
            g_image.exports.emplace_back(strtab + syms[i].name, syms[i].value + bias);

    // resolve every undefined symbol once
    std::vector<u64> sym_addr(nsyms, 0);
    int n_import = 0, n_missing = 0;
    for (u64 i = 1; i < nsyms; ++i) {
        const Sym& s = syms[i];
        const char* name = strtab + s.name;
        if (s.shndx != 0) { sym_addr[i] = s.value + bias; continue; }
        if (!*name) continue;
        u8 type = s.info & 0xf;
        if (u64 d = data_import(name)) { sym_addr[i] = d; continue; }
        if (type == 1 /* OBJECT */) { *err = std::string("unknown data import ") + name; return false; }
        ++n_import;
        Shim fn = find_import(name);
        if (!fn) { fn = missing_shim; ++n_missing; }
        sym_addr[i] = stub_addr(add_stub(strdup(name), fn));
    }

    auto apply = [&](u64 table, u64 size) {
        for (u64 p = table + bias; p < table + bias + size; p += sizeof(Rela)) {
            Rela r; std::memcpy(&r, H(p), sizeof r);
            u32 type = u32(r.info); u64 si = r.info >> 32;
            u64 where = r.offset + bias;
            switch (type) {
            case R_RELATIVE: wr<u64>(where, bias + u64(r.addend)); break;
            case R_ABS64: case R_GLOB_DAT: case R_JUMP_SLOT:
                wr<u64>(where, sym_addr[si] + u64(r.addend)); break;
            default:
                fatal("unsupported relocation type %u at %#llx", type, (unsigned long long)r.offset);
            }
        }
    };
    apply(rela, relasz);
    apply(jmprel, pltrelsz);
    if (g_trace) logf("loaded %s at %#llx: %d imports (%d without a shim), %zu exports\n", path,
                      (unsigned long long)g_image.lo, n_import, n_missing, g_image.exports.size());
    return true;
}

void run_initializers() {
    if (g_init) call(g_init, {0, 0, 0});
    for (u64 i = 0; i < g_init_array_n; ++i) {
        u64 fn = rd<u64>(g_init_array + 8 * i);
        if (fn && fn != ~0ull) call(fn, {0, 0, 0});
    }
}

}  // namespace mb
