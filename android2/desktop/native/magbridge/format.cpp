// printf / scanf for guest arguments. The guest is LP64 Android (long = 64 bits,
// wchar_t = 32 bits); the host may be Windows (long = 32 bits), so every conversion is
// re-issued to the host with an explicit fixed-size type.
#include "mb.h"

#include <cinttypes>
#include <cstdio>
#include <cwchar>

namespace mb {

std::string gformat(const char* fmt, VaSource& va) {
    std::string out;
    if (!fmt) return out;
    char spec[64], buf[512];
    for (const char* p = fmt; *p;) {
        if (*p != '%') { out += *p++; continue; }
        if (p[1] == '%') { out += '%'; p += 2; continue; }
        const char* start = p++;
        std::string flags;
        while (*p && std::strchr("-+ #0'", *p)) flags += *p++;
        int width = -1, prec = -1;
        if (*p == '*') { width = int(i32(va.next_int())); ++p; }
        else if (*p >= '0' && *p <= '9') { width = 0; while (*p >= '0' && *p <= '9') width = width * 10 + (*p++ - '0'); }
        if (*p == '.') {
            ++p; prec = 0;
            if (*p == '*') { prec = int(i32(va.next_int())); ++p; }
            else while (*p >= '0' && *p <= '9') prec = prec * 10 + (*p++ - '0');
        }
        int len = 0;   // 0 int, 1 char, 2 short, 3 long/long long/size_t/intmax/ptrdiff, 4 long double
        for (;;) {
            if (*p == 'h') { len = len == 2 ? 1 : 2; ++p; }
            else if (*p == 'l' || *p == 'j' || *p == 'z' || *p == 't' || *p == 'q') { len = 3; ++p; }
            else if (*p == 'L') { len = 4; ++p; }
            else break;
        }
        char conv = *p ? *p++ : 0;
        auto mk = [&](const char* lenmod, char c) {
            int n = std::snprintf(spec, sizeof spec, "%%%s", flags.c_str());
            if (width >= 0) n += std::snprintf(spec + n, sizeof spec - n, "%d", width);
            if (prec >= 0) n += std::snprintf(spec + n, sizeof spec - n, ".%d", prec);
            std::snprintf(spec + n, sizeof spec - n, "%s%c", lenmod, c);
        };
        switch (conv) {
        case 'd': case 'i': {
            i64 v = i64(va.next_int());
            if (len == 0) v = i32(v); else if (len == 1) v = i8(v); else if (len == 2) v = i16(v);
            mk("ll", 'd'); std::snprintf(buf, sizeof buf, spec, (long long)v); out += buf; break;
        }
        case 'u': case 'x': case 'X': case 'o': {
            u64 v = va.next_int();
            if (len == 0) v = u32(v); else if (len == 1) v = u8(v); else if (len == 2) v = u16(v);
            mk("ll", conv); std::snprintf(buf, sizeof buf, spec, (unsigned long long)v); out += buf; break;
        }
        case 'c': {
            int v = int(va.next_int());
            mk("", 'c'); std::snprintf(buf, sizeof buf, spec, len == 3 ? (v < 256 ? v : '?') : v); out += buf; break;
        }
        case 's': {
            u64 g = va.next_int();
            std::string s;
            if (!g) s = "(null)";
            else if (len == 3) { for (u64 q = g; rd<u32>(q); q += 4) { u32 w = rd<u32>(q); s += w < 128 ? char(w) : '?'; } }
            else s = cstr(g);
            mk("", 's');
            int n = std::snprintf(nullptr, 0, spec, s.c_str());
            std::string tmp(size_t(n) + 1, '\0');
            std::snprintf(tmp.data(), tmp.size(), spec, s.c_str());
            tmp.resize(size_t(n));
            out += tmp; break;
        }
        case 'p': {
            u64 v = va.next_int();
            std::snprintf(buf, sizeof buf, "0x%llx", (unsigned long long)v); out += buf; break;
        }
        case 'f': case 'F': case 'e': case 'E': case 'g': case 'G': case 'a': case 'A': {
            double v;
            if (len == 4) {   // binary128 passed in a q register / 16 bytes: take the top 64 bits
                v = va.next_double();
            } else v = va.next_double();
            mk("", conv); std::snprintf(buf, sizeof buf, spec, v); out += buf; break;
        }
        case 'n': {
            u64 g = va.next_int();
            if (g) wr<i32>(g, i32(out.size()));
            break;
        }
        default:
            out.append(start, size_t(p - start));
            break;
        }
    }
    return out;
}

// scanf: the conversions are re-issued one at a time against the remaining input, so
// destination types can be widened/narrowed explicitly.
int gscanf(const char* in, const char* fmt, VaSource& va, int* consumed) {
    const char* s = in;
    int assigned = 0;
    auto skip_ws = [&] { while (*s == ' ' || (*s >= 9 && *s <= 13)) ++s; };
    for (const char* p = fmt; *p;) {
        if (*p == ' ' || (*p >= 9 && *p <= 13)) { skip_ws(); ++p; continue; }
        if (*p != '%') { if (*s != *p) break; ++s; ++p; continue; }
        if (p[1] == '%') { skip_ws(); if (*s != '%') break; ++s; p += 2; continue; }
        ++p;
        bool suppress = false;
        if (*p == '*') { suppress = true; ++p; }
        int width = 0;
        while (*p >= '0' && *p <= '9') width = width * 10 + (*p++ - '0');
        int len = 0;
        for (;;) {
            if (*p == 'h') { len = len == 2 ? 1 : 2; ++p; }
            else if (*p == 'l' || *p == 'j' || *p == 'z' || *p == 't' || *p == 'q') { len = len == 3 ? 5 : 3; ++p; }
            else if (*p == 'L') { len = 4; ++p; }
            else break;
        }
        char conv = *p++;
        if (conv != 'c' && conv != '[' && conv != 'n') skip_ws();
        if (!*s && conv != 'n') return assigned ? assigned : -1;
        char spec[64]; int n = 0;
        if (conv == 'n') {
            if (!suppress) wr<i32>(va.next_int(), i32(s - in));
            continue;
        }
        if (conv == '[') {   // copy the set verbatim
            const char* q = p;
            if (*q == '^') ++q;
            if (*q == ']') ++q;
            while (*q && *q != ']') ++q;
            std::string set(p - 1, size_t(q - p + 2));
            p = *q ? q + 1 : q;
            std::snprintf(spec, sizeof spec, "%%%s%s%%n", width ? std::to_string(width).c_str() : "", set.c_str());
            u64 dst = suppress ? 0 : va.next_int();
            std::string tmp(strlen(s) + 1, '\0');
            if (std::sscanf(s, spec, tmp.data(), &n) != 1) break;
            if (dst) { std::memcpy(H(dst), tmp.c_str(), std::strlen(tmp.c_str()) + 1); ++assigned; }
            s += n; continue;
        }
        std::string w = width ? std::to_string(width) : "";
        switch (conv) {
        case 'd': case 'i': case 'u': case 'x': case 'X': case 'o': {
            long long v = 0;
            char c2 = conv == 'u' ? 'u' : conv;
            std::snprintf(spec, sizeof spec, "%%%sll%c%%n", w.c_str(), c2);
            if (std::sscanf(s, spec, &v, &n) != 1) goto done;
            if (!suppress) {
                u64 dst = va.next_int();
                if (len == 1) wr<i8>(dst, i8(v)); else if (len == 2) wr<i16>(dst, i16(v));
                else if (len >= 3) wr<i64>(dst, i64(v)); else wr<i32>(dst, i32(v));
                ++assigned;
            }
            s += n; break;
        }
        case 'f': case 'e': case 'g': case 'E': case 'G': case 'a': {
            double v = 0;
            std::snprintf(spec, sizeof spec, "%%%slf%%n", w.c_str());
            if (std::sscanf(s, spec, &v, &n) != 1) goto done;
            if (!suppress) {
                u64 dst = va.next_int();
                if (len == 3) wr<double>(dst, v); else if (len == 4) { wr<double>(dst, v); /* rough */ }
                else wr<float>(dst, float(v));
                ++assigned;
            }
            s += n; break;
        }
        case 's': {
            std::string tmp(strlen(s) + 1, '\0');
            std::snprintf(spec, sizeof spec, "%%%ss%%n", w.c_str());
            if (std::sscanf(s, spec, tmp.data(), &n) != 1) goto done;
            if (!suppress) { u64 dst = va.next_int(); std::memcpy(H(dst), tmp.c_str(), std::strlen(tmp.c_str()) + 1); ++assigned; }
            s += n; break;
        }
        case 'c': {
            int cnt = width ? width : 1;
            if (int(strlen(s)) < cnt) goto done;
            if (!suppress) { u64 dst = va.next_int(); std::memcpy(H(dst), s, size_t(cnt)); ++assigned; }
            s += cnt; break;
        }
        case 'p': {
            unsigned long long v = 0;
            std::snprintf(spec, sizeof spec, "%%%sllx%%n", w.c_str());
            if (std::sscanf(s, spec, &v, &n) != 1) goto done;
            if (!suppress) { wr<u64>(va.next_int(), u64(v)); ++assigned; }
            s += n; break;
        }
        default: goto done;
        }
    }
done:
    if (consumed) *consumed = int(s - in);
    return assigned;
}

}  // namespace mb
