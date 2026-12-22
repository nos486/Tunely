#!/usr/bin/env python3
"""Writes the glue that makes bionic.c a stand-in for Android's libc.so.

Keyhan's libraries ask for functions by the names and versions of Android's libc. Most of them mean
the same in glibc and are passed on; those defined as c_<name> in bionic.c are answered there.

usage: bionic.py <nm> <bionic.c> <out dir> <library>...
"""
import re
import subprocess
import sys

nm, source, out = sys.argv[1:4]
wanted = {}
for library in sys.argv[4:]:
    for line in subprocess.check_output([nm, "-D", "-u", library], text=True).splitlines():
        name, _, version = line.split()[-1].partition("@")
        if version:
            wanted[name] = version

own = set(re.findall(r"^c_(\w+) \(", open(source).read(), re.M)) | {"__sF"}
passed = sorted(set(wanted) - own)

with open(f"{out}/bionic-symbols.h", "w") as f:
    for name in sorted(own & set(wanted)):
        f.write(f'__asm__ (".symver c_{name}, {name}@{wanted[name]}");\n')

with open(f"{out}/bionic-stubs.S", "w") as f:
    f.write(".text\n")
    for i, name in enumerate(passed):
        f.write(f".globl p_{name}\n.type p_{name}, %function\np_{name}:\n"
                f"    adrp x16, bionic_table\n    add x16, x16, :lo12:bionic_table\n"
                f"    ldr x16, [x16, #{8 * i}]\n    br x16\n"
                f".symver p_{name}, {name}@{wanted[name]}\n")
    f.write(f".bss\n.balign 8\n.globl bionic_table\n.hidden bionic_table\nbionic_table: .skip {8 * len(passed)}\n")
    f.write(".section .rodata\n.globl bionic_names\n.hidden bionic_names\nbionic_names:\n")
    f.writelines(f'    .asciz "{name}"\n' for name in passed)
    f.write("    .byte 0\n.section .note.GNU-stack,\"\",%progbits\n")

with open(f"{out}/bionic.map", "w") as f:
    for version in sorted(set(wanted.values())):
        names = " ".join(f"{n};" for n in sorted(wanted) if wanted[n] == version)
        f.write(f"{version} {{ global: {names} }};\n")
