"""Rename DT_NEEDED / DT_SONAME (and the verneed file names that share them) in an ELF's .dynstr, in place.

A replacement must not be longer than the name it replaces; the rest is padded with NULs. Android packages only
`lib*.so` files from jniLibs, so Termux's versioned sonames (libssl.so.3) get plain names (libssl3.so).

usage: rename_needed.py <elf> old=new [old=new ...]
"""
import struct
import sys


def patch(path, renames):
    b = bytearray(open(path, "rb").read())
    assert b[:4] == b"\x7fELF" and b[4] == 2, f"{path}: not a 64-bit ELF"
    phoff, = struct.unpack_from("<Q", b, 32)
    phentsize, phnum = struct.unpack_from("<HH", b, 54)
    loads, dyn = [], None
    for i in range(phnum):
        p_type, _, p_off, p_vaddr, _, p_filesz, _, _ = struct.unpack_from("<IIQQQQQQ", b, phoff + i * phentsize)
        if p_type == 1:
            loads.append((p_off, p_vaddr, p_filesz))
        if p_type == 2:
            dyn = (p_off, p_filesz)
    assert dyn, f"{path}: no dynamic section"

    def v2o(v):
        for off, va, sz in loads:
            if va <= v < va + sz:
                return v - va + off
        raise ValueError(hex(v))

    strtab = strsz = None
    for i in range(0, dyn[1], 16):
        t, v = struct.unpack_from("<qQ", b, dyn[0] + i)
        if t == 0:
            break
        if t == 5:
            strtab = v2o(v)
        if t == 10:
            strsz = v
    table = bytes(b[strtab:strtab + strsz])
    changed = []
    for old, new in renames:
        o, n = old.encode() + b"\0", new.encode()
        assert len(n) <= len(old), f"{new} is longer than {old}"
        at = 0
        while (at := table.find(o, at)) != -1:
            # Only whole strings: the byte before must end the previous string.
            if at == 0 or table[at - 1] == 0:
                b[strtab + at:strtab + at + len(o)] = n + b"\0" * (len(o) - len(n))
                changed.append(old)
            at += len(o)
    open(path, "wb").write(b)
    return changed


if __name__ == "__main__":
    elf = sys.argv[1]
    pairs = [a.split("=", 1) for a in sys.argv[2:]]
    print(elf.split("/")[-1], "->", patch(elf, pairs) or "nothing")
