"""Disassemble exported functions of an arm64 .so, naming bl/b targets (PLT -> import name)."""
import sys
from elftools.elf.elffile import ELFFile
from elftools.elf.relocation import RelocationSection
from capstone import Cs, CS_ARCH_ARM64, CS_MODE_ARM

path, names = sys.argv[1], sys.argv[2:]
f = open(path, 'rb'); elf = ELFFile(f)
dynsym = elf.get_section_by_name('.dynsym')
syms = {s.name: s for s in dynsym.iter_symbols()}
addr2name = {s['st_value']: s.name for s in dynsym.iter_symbols() if s['st_value']}
# PLT: map GOT slot -> import name, then decode PLT entries (adrp/ldr/add/br x17)
got2name = {}
for sec in elf.iter_sections():
    if isinstance(sec, RelocationSection) and sec.name == '.rela.plt':
        for r in sec.iter_relocations():
            got2name[r['r_offset']] = dynsym.get_symbol(r['r_info_sym']).name
plt = elf.get_section_by_name('.plt')
md = Cs(CS_ARCH_ARM64, CS_MODE_ARM); md.detail = True
pdata, paddr = plt.data(), plt['sh_addr']
ins = list(md.disasm(pdata, paddr))
for i in range(len(ins) - 2):
    a, b = ins[i], ins[i + 1]
    if a.mnemonic == 'adrp' and b.mnemonic == 'ldr':
        page = a.operands[1].imm
        off = b.operands[1].mem.disp
        slot = page + off
        if slot in got2name:
            addr2name[a.address] = got2name[slot] + '@plt'
text = elf.get_section_by_name('.text')
tdata, taddr = text.data(), text['sh_addr']
for n in names:
    s = syms[n]; start = s['st_value']; size = s['st_size'] or 0x200
    code = tdata[start - taddr:start - taddr + size]
    print(f'== {n} @ {start:#x} size {size}')
    for i in md.disasm(code, start):
        extra = ''
        if i.mnemonic in ('bl', 'b') and i.operands and i.operands[0].type == 2:
            extra = '  ; ' + addr2name.get(i.operands[0].imm, hex(i.operands[0].imm))
        print(f'  {i.address:#x}: {i.mnemonic} {i.op_str}{extra}')
