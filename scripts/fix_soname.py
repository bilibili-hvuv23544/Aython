#!/usr/bin/env python3
"""把 ELF 的 DT_SONAME 就地改成指定名字。

为什么需要它：CPython 的 Makefile 在链接 libpython 时自己塞了一个
`-Wl,-soname,libpython3.11.so.1.0`，命令行里后出现的那个说了算，
所以在 LDFLAGS 里写 `-Wl,-soname,libarmv8a.so` 会被覆盖。
这里直接改 .dynamic 里 DT_SONAME 指向的字符串（新名字必须不更长），
这样 libaython.so 记录的 NEEDED 就是 libarmv8a.so，和 APK 里的文件名对上。

用法：fix_soname.py <file.so> <new-soname>
"""
import struct
import sys


def main():
    if len(sys.argv) != 3:
        print("用法: fix_soname.py <file.so> <new-soname>", file=sys.stderr)
        return 2
    path, new = sys.argv[1], sys.argv[2]
    if "\0" in new:
        raise SystemExit("soname 里不能有 NUL")

    data = bytearray(open(path, "rb").read())
    if data[:4] != b"\x7fELF":
        raise SystemExit("不是 ELF: %s" % path)
    is64 = data[4] == 2
    end = "<" if data[5] == 1 else ">"

    if is64:
        e_shoff, = struct.unpack_from(end + "Q", data, 0x28)
        e_shentsize, e_shnum = struct.unpack_from(end + "HH", data, 0x3A)
    else:
        e_shoff, = struct.unpack_from(end + "I", data, 0x20)
        e_shentsize, e_shnum = struct.unpack_from(end + "HH", data, 0x2E)

    secs = []
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        if is64:
            sh_type, = struct.unpack_from(end + "I", data, off + 4)
            sh_offset, sh_size = struct.unpack_from(end + "QQ", data, off + 0x18)
            sh_link, = struct.unpack_from(end + "I", data, off + 0x28)
        else:
            sh_type, = struct.unpack_from(end + "I", data, off + 4)
            sh_offset, sh_size = struct.unpack_from(end + "II", data, off + 0x10)
            sh_link, = struct.unpack_from(end + "I", data, off + 0x18)
        secs.append((sh_type, sh_offset, sh_size, sh_link))

    dyn = next(((o, sz) for (t, o, sz, _l) in secs if t == 6), None)
    if not dyn:
        raise SystemExit("没有 .dynamic")
    dyn_link = next(l for (t, _o, _sz, l) in secs if t == 6)

    step = 16 if is64 else 8
    soname_off = None
    for p in range(dyn[0], dyn[0] + dyn[1], step):
        tag, = struct.unpack_from(end + ("q" if is64 else "i"), data, p)
        if tag == 0:
            break
        if tag == 14:  # DT_SONAME（32 位上 d_val 紧跟 d_tag，在 +4）
            soname_off, = struct.unpack_from(end + ("Q" if is64 else "I"), data,
                                             p + (8 if is64 else 4))
            break
    if soname_off is None:
        raise SystemExit("没有 DT_SONAME（链接时没写 soname）")

    st = secs[dyn_link]
    if st[0] != 3:
        raise SystemExit(".dynamic 的 sh_link 不是字符串表")
    str_off = st[1]

    abs_off = str_off + soname_off
    old_end = data.index(b"\0", abs_off)
    old = bytes(data[abs_off:old_end])
    if len(new.encode()) > len(old):
        raise SystemExit("新 soname 比旧的更长：%r > %r" % (new, old))

    data[abs_off:old_end] = new.encode() + b"\0" * (len(old) - len(new.encode()))
    open(path, "wb").write(data)
    print("  SONAME: %s → %s" % (old.decode(errors="replace"), new))
    return 0


if __name__ == "__main__":
    sys.exit(main())
