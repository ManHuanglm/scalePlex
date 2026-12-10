#!/usr/bin/env python3
"""把寺冈 `.hey` 固件还原成原厂发送的 1024K Fast Format 镜像（纯离线，只输出文件）。

用法：

    python tools/digi/hey_to_image.py <input.hey> [output.img]

默认输出 `<input>.img`；同时导出 `<input>.hex`（标准 S-record 文本），便于比对。

## 原理（2026-12-03 逆向 + 原厂工具内存 dump 逐字节验证）

`.hey` 不是私有二进制，而是标准 Motorola S-record 文本经过两层可逆变换：

1. 整个文件按字节**首尾反转**；
2. 每个字节与 `0x4A` **异或**。

解码后逐行校验 S-record 校验和，再把 S1/S2/S3 记录的数据按地址展开到 1MB
缓冲区，未覆盖处填 `0xFF`（Flash 擦除态）。这就是原厂 Flash→Program 界面
显示并发送的 `1024K` 数据。

实测：原厂 MiniProgrammer 内存中 dump 出的真实镜像（1,052,672 B，
banner `MAIN  VR3.08 B01`）其 `0x20..0x100020` 段与本脚本输出
**1048576/1048576 字节完全一致（0 差异）**；前面 0x20 字节只是工具缓冲区头，
不参与发送。

本脚本只读文件、只写本地输出，不连接秤、不向任何设备写入数据。
"""
import os
import sys

XOR_KEY = 0x4A
IMAGE_SIZE = 0x100000  # 1024K
LEGAL_BYTES = {ord(c) ^ XOR_KEY for c in "0123456789ABCDEF"}
LEGAL_BYTES |= {0x0A ^ XOR_KEY, 0x0D ^ XOR_KEY, ord("S") ^ XOR_KEY}


def decode(raw: bytes):
    """返回 (文本, 是否像 .hey)。"""
    if len(raw) < 32:
        return "", False
    head = raw[:4096]
    if any(b not in LEGAL_BYTES for b in head):
        return "", False
    plain = bytes(b ^ XOR_KEY for b in reversed(raw))
    text = plain.decode("latin-1")
    return text, True


def parse(text: str):
    """逐行校验，返回 (记录信息, 地址→数据列表)。"""
    records = []
    bad = 0
    header = ""
    terminated = False
    total = 0
    min_addr, max_addr = None, None
    for raw_line in text.split("\r\n"):
        line = raw_line.strip()
        if len(line) < 4 or not line.startswith("S"):
            continue
        try:
            body = bytes.fromhex(line[2:])
        except ValueError:
            bad += 1
            continue
        if len(body) < 2 or sum(body) & 0xFF != 0xFF:
            bad += 1
            continue
        kind = line[1]
        if kind == "0":
            header = body[1:-1].decode("latin-1", "replace").strip()
        elif kind in ("7", "8", "9"):
            terminated = True
        elif kind in ("1", "2", "3"):
            addr_len = {"1": 2, "2": 3, "3": 4}[kind]
            if len(body) < 1 + addr_len + 1:
                bad += 1
                continue
            addr = int.from_bytes(body[1:1 + addr_len], "big")
            payload = body[1 + addr_len:-1]
            if payload:
                records.append((addr, payload))
                total += len(payload)
                lo, hi = addr, addr + len(payload)
                min_addr = lo if min_addr is None else min(min_addr, lo)
                max_addr = hi if max_addr is None else max(max_addr, hi)
    info = {
        "lines": len([l for l in text.split("\r\n") if l.strip().startswith("S")]),
        "bad": bad,
        "header": header,
        "terminated": terminated,
        "payload": total,
        "min_addr": min_addr,
        "max_addr": max_addr,
    }
    return info, records


def build_image(records):
    img = bytearray(b"\xff" * IMAGE_SIZE)
    for addr, payload in records:
        if addr + len(payload) <= IMAGE_SIZE:
            img[addr:addr + len(payload)] = payload
    return bytes(img)


def main():
    if len(sys.argv) < 2:
        print("用法: python hey_to_image.py <input.hey> [output.img]")
        return 2
    src = sys.argv[1]
    raw = open(src, "rb").read()
    text, looks = decode(raw)
    if not looks:
        print("错误：不是 .hey 编码（字节集不匹配）")
        return 1

    info, records = parse(text)
    print(f"输入        : {src}  ({len(raw)} B)")
    print(f"S0 原厂输出名: {info['header']}")
    print(f"S-record 行数: {info['lines']}  校验失败: {info['bad']}  结束记录: {info['terminated']}")
    print(f"数据记录    : {len(records)} 条 / {info['payload']} B")
    if info["min_addr"] is not None:
        print(f"地址区间    : 0x{info['min_addr']:X} - 0x{info['max_addr'] - 1:X}")
    if info["bad"] or not info["terminated"] or not records:
        print("错误：校验未通过，拒绝生成镜像")
        return 1

    img = build_image(records)
    out = sys.argv[2] if len(sys.argv) > 2 else src + ".img"
    open(out, "wb").write(img)
    hex_out = os.path.splitext(out)[0] + ".hex"
    open(hex_out, "wb").write(("\r\n".join(
        l for l in text.split("\r\n") if l.strip().startswith("S")
    ) + "\r\n").encode("latin-1"))
    j = img.find(b"MAIN  VR")
    print(f"输出镜像    : {out}  ({len(img)} B = 1024K)")
    print(f"输出 S-record: {hex_out}")
    print(f"版本 banner : {img[j:j + 24]!r}" if j >= 0 else "版本 banner : 未找到")
    print("完成：镜像可直接与原厂工具发送缓冲区的 0x20..0x100020 段比对。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
