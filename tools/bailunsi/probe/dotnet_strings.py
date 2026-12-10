"""解析 .NET PE 的 #US（用户字符串）/ #Strings 堆，用于分析佰伦斯 SDK 能力面。

不依赖 dnfile（对该文件解析失败），手工走 PE -> CLI header -> metadata root -> stream headers。
"""
import struct
import sys


def read_u16(d, o):
    return struct.unpack_from("<H", d, o)[0]


def read_u32(d, o):
    return struct.unpack_from("<I", d, o)[0]


def sec_map(pe, rva):
    """RVA -> 文件偏移。"""
    e_lfanew = read_u32(pe, 0x3C)
    coff = e_lfanew + 4
    nsec = read_u16(pe, coff + 2)
    opt_size = read_u16(pe, coff + 16)
    opt_off = coff + 20
    sec_off = opt_off + opt_size
    for i in range(nsec):
        base = sec_off + i * 40
        vsize = read_u32(pe, base + 8)
        vaddr = read_u32(pe, base + 12)
        rawsize = read_u32(pe, base + 16)
        rawptr = read_u32(pe, base + 20)
        if vaddr <= rva < vaddr + max(vsize, rawsize):
            return rawptr + (rva - vaddr)
    return None


def cli_meta_root(d):
    e_lfanew = read_u32(d, 0x3C)
    assert d[e_lfanew:e_lfanew + 4] == b"PE\0\0", "not PE"
    coff = e_lfanew + 4
    opt_off = coff + 20
    magic = read_u16(d, opt_off)
    if magic == 0x10B:
        dd_off = opt_off + 96
    elif magic == 0x20B:
        dd_off = opt_off + 112
    else:
        raise SystemExit(f"unknown optional header magic 0x{magic:x}")
    cli_rva = read_u32(d, dd_off + 14 * 8)
    if not cli_rva:
        raise SystemExit("no CLI header (native binary?)")
    cli_off = sec_map(d, cli_rva)
    md_rva = read_u32(d, cli_off + 8)
    md_off = sec_map(d, md_rva)
    return md_off


def streams(d, md_off):
    assert d[md_off:md_off + 4] == b"BSJB", "bad metadata signature"
    ver_len = read_u32(d, md_off + 12)
    p = md_off + 16 + ver_len
    p += 2  # flags
    nstreams = read_u16(d, p)
    p += 2
    out = {}
    for _ in range(nstreams):
        off = read_u32(d, p)
        size = read_u32(d, p + 4)
        p += 8
        end = d.index(b"\0", p)
        name = d[p:end].decode("ascii", "replace")
        p = end + 1
        p = (p + 3) & ~3
        out[name] = (md_off + off, size)
    return out


def read_compressed_uint(d, o):
    b = d[o]
    if b & 0x80 == 0:
        return b, 1
    if b & 0xC0 == 0x80:
        return ((b & 0x3F) << 8) | d[o + 1], 2
    return (((b & 0x1F) << 24) | (d[o + 1] << 16) | (d[o + 2] << 8) | d[o + 3]), 4


def user_strings(d, off, size):
    """#US 堆：每项 = 压缩长度(含末尾 flag 字节) + UTF-16LE + 1 字节。"""
    out = []
    p = off + 1  # 首字节恒 0
    end = off + size
    while p < end:
        try:
            ln, n = read_compressed_uint(d, p)
        except IndexError:
            break
        if ln == 0:
            p += n
            continue
        s_off = p + n
        if s_off + ln > end:
            break
        raw = d[s_off:s_off + ln - 1]  # 去掉末尾 flag
        try:
            s = raw.decode("utf-16-le")
        except UnicodeDecodeError:
            s = raw.decode("utf-16-le", "replace")
        if s:
            out.append(s)
        p = s_off + ln
    return out


def cli_strings(d, off, size):
    """#Strings 堆：null 结尾的 UTF-8 标识符。"""
    blob = d[off:off + size]
    return [x.decode("utf-8", "replace") for x in blob.split(b"\0") if x]


def main(path):
    d = open(path, "rb").read()
    md = cli_meta_root(d)
    st = streams(d, md)
    print(f"=== {path} ({len(d)} bytes) ===")
    print("streams:", {k: v[1] for k, v in st.items()})
    if "#US" in st:
        off, size = st["#US"]
        us = user_strings(d, off, size)
        print(f"\n--- #US user strings: {len(us)} ---")
        for s in us:
            print("  U|", s.replace("\r", "\\r").replace("\n", "\\n"))
    if "#Strings" in st:
        off, size = st["#Strings"]
        ids = cli_strings(d, off, size)
        print(f"\n--- #Strings identifiers: {len(ids)} ---")
        for s in ids:
            print("  S|", s)


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "MUABLS.exe")
