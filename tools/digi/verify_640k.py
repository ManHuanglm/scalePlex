#!/usr/bin/env python3
"""把原厂工具内存里 dump 出的 640K 镜像，与本地 SM100 明文 `.hex` 逐字节比对，
确认 SM100 主程序镜像的真实尺寸与基址，决定 ScalePlex 能否放开内置刷写。

## 背景

- SM101（.hey）：1024K Fast Format 镜像，`0x20 工具头 + 0x100000 镜像 + 0xFE0 尾`
  = 1052672 B，已与 `DigiHeyCodec.toFastFormatImage()` 逐字节 100% 一致。
- SM100（.hex）：原厂显示 `Buffer Format: Fast Format … 640 / 640 K`，
  缓冲区 659456 B = `0x20 + 0xA0000 + 0xFE0`，与 SM101 同构，只差镜像尺寸。
- 疑问：SM100 的 S-record 地址从 `0x010000` 起、跨度 640K（到 0x0B0000），
  原厂到底发送哪一种映射？必须 dump + 比对才能确定。

## 用法

    # 无 dump 时：自检，列出本地所有 SM100 主程序 .hex 的地址区间/槽号/候选画像
    python tools/digi/verify_640k.py

    # 有 dump 时：自动遍历 SM100 升级目录下所有主程序 .hex，找最佳匹配
    python tools/digi/verify_640k.py tools/digi/imgdump_XXXXXXXX_659456.bin

    # 指定单个 .hex（加快比对）
    python tools/digi/verify_640k.py <dump.bin> "<SM100升级文件>/SM100_CN_Mv216.hex"

输出 `tools/digi/verify_640k_report.md`。

## 候选映射（对每个 .hex 都生成）

| 代号 | 含义 | 长度 |
|---|---|---|
| A | 1MB 展开镜像的前 640K `[0 : 0xA0000]` | 640K |
| B | 1MB 展开镜像跳过前 64K `[0x10000 : 0xB0000]` | 640K |
| C | 1MB 展开镜像整体 `[0 : 0x100000]` | 1024K |
| D | 地址减基址 0x10000 后展开成 640K | 640K |
| E | 有效数据区间（首个非 FF → 末个非 FF，按 64K 对齐） | 变长 |
| F | 直接展开到 640K（相对地址，不做基址平移） | 640K |

只读分析，不修改任何固件文件、不向秤写入任何数据。
"""
import glob
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_FW_DIR = r"E:\Program Files (x86)\MiniProgrammer\升级文件\SM100升级文件"
REPORT = os.path.join(HERE, "verify_640k_report.md")

IMAGE_1M = 0x100000
IMAGE_640K = 0xA0000
HEADER = 0x20
# 原厂 S0 把 "SM" 当作 2 字节地址，data 实际是 "100_4_Mv265.out" 这类串
SLOT_RE = re.compile(r"(?:SM)?100\+?_(\d)_[MB]v", re.I)


def parse_srecord(text, size, addr_bias=0):
    """复刻 Kotlin DigiHeyCodec.srecordToImage：按绝对地址展开，空白填 0xFF。"""
    img = bytearray([0xFF]) * size
    records = 0
    payload_len = 0
    lo, hi = None, None
    for raw in text.replace("\r\n", "\n").split("\n"):
        line = raw.strip()
        if len(line) < 4 or line[0] != "S":
            continue
        t = line[1]
        if t not in "123":
            continue
        try:
            body = bytes.fromhex(line[2:])
        except ValueError:
            return None
        if (sum(body) & 0xFF) != 0xFF:
            return None
        addr_len = {"1": 2, "2": 3, "3": 4}[t]
        if len(body) < 1 + addr_len + 1:
            continue
        addr = int.from_bytes(body[1:1 + addr_len], "big") - addr_bias
        payload = body[1 + addr_len:-1]
        if addr < 0 or addr + len(payload) > size:
            return None
        img[addr:addr + len(payload)] = payload
        records += 1
        payload_len += len(payload)
        a, b = addr, addr + len(payload)
        lo = a if lo is None else min(lo, a)
        hi = b if hi is None else max(hi, b)
    if records == 0:
        return None
    return {"img": bytes(img), "records": records, "payload": payload_len,
            "lo": lo, "hi": hi}


def s0_header(text):
    for raw in text.replace("\r\n", "\n").split("\n"):
        line = raw.strip()
        if line.startswith("S0"):
            try:
                body = bytes.fromhex(line[2:])
                return body[3:-1].decode("latin-1").strip("\x00 ")
            except Exception:
                return ""
    return ""


def candidates(text):
    """生成 A~F 六种候选镜像。"""
    full = parse_srecord(text, IMAGE_1M)
    out = {}
    if full is None:
        return out, None
    img, lo, hi = full["img"], full["lo"], full["hi"]
    out["A 前640K [0:0xA0000]"] = img[0:IMAGE_640K]
    out["B 跳前64K [0x10000:0xB0000]"] = img[0x10000:0x10000 + IMAGE_640K]
    out["C 整体1024K [0:0x100000]"] = img
    shifted = parse_srecord(text, IMAGE_640K, addr_bias=0x10000)
    if shifted:
        out["D 减基址0x10000→640K"] = shifted["img"]
    # E：有效区间，按 64K 向下/向上对齐
    if lo is not None and hi is not None:
        s = (lo // 0x10000) * 0x10000
        e = ((hi + 0xFFFF) // 0x10000) * 0x10000
        e = min(e, IMAGE_1M)
        out[f"E 有效区间 [0x{s:X}:0x{e:X}]"] = img[s:e]
    rel = parse_srecord(text, IMAGE_640K)
    if rel:
        out["F 直接展开640K"] = rel["img"]
    return out, full


def probe_window(cand):
    """找一个非 0xFF 的 64 字节窗口做定位探针，返回 (探针, 窗口在候选中的偏移)。"""
    n = len(cand)
    for j in range(0, min(n - 64, 0x20000)):
        if cand[j] != 0xFF and any(x != 0xFF for x in cand[j:j + 64]):
            return cand[j:j + 64], j
    return cand[:64], 0


def compare(dump, cand):
    """在 dump 里定位候选镜像并逐字节比对，返回 (匹配数, 总数, 起点, 覆盖率)。"""
    probe, off = probe_window(cand)
    starts = []
    idx = dump.find(probe)
    while idx >= 0 and len(starts) < 8:
        start = idx - off
        if start >= 0:
            starts.append(start)
        idx = dump.find(probe, idx + 1)
    # 兜底：按已知结构起点试 0x20 / 0 / 0x1000
    for s in (HEADER, 0, 0x1000):
        if s not in starts:
            starts.append(s)
    best = (0, len(cand), -1)
    for start in starts:
        seg = dump[start:start + len(cand)]
        if len(seg) < len(cand):
            continue
        if seg == cand:
            return len(cand), len(cand), start, 100.0
        match = sum(1 for a, b in zip(seg, cand) if a == b)
        if match > best[0]:
            best = (match, len(cand), start)
    m, total, start = best
    return m, total, start, 100.0 * m / total if total else 0.0


def hex_files(explicit):
    if explicit:
        return [explicit] if os.path.isfile(explicit) else []
    pats = [
        os.path.join(DEFAULT_FW_DIR, "**", "*.hex"),
        os.path.join(DEFAULT_FW_DIR, "**", "*.HEX"),
    ]
    found = []
    for p in pats:
        found += glob.glob(p, recursive=True)
    # 只取主程序（Mv），排除引导（Bv）；去重
    seen, out = set(), []
    for p in sorted(found):
        name = os.path.basename(p)
        if "Mv" not in name and "MV" not in name:
            continue
        key = (name, os.path.getsize(p))
        if key in seen:
            continue
        seen.add(key)
        out.append(p)
    return out


def main():
    dump_path = sys.argv[1] if len(sys.argv) > 1 and sys.argv[1].lower().endswith(".bin") else None
    explicit = sys.argv[2] if len(sys.argv) > 2 else None
    dump = open(dump_path, "rb").read() if dump_path else b""
    files = hex_files(explicit)

    lines = ["# SM100 640K 主程序镜像比对报告", ""]
    lines.append(f"- dump：`{dump_path or '（无，仅自检）'}`"
                 + (f"，{len(dump)} B / 0x{len(dump):X}" if dump else ""))
    lines.append(f"- 本地主程序 `.hex` 候选：{len(files)} 个")
    lines.append(f"- 结论见文末「比对结论」")
    lines.append("")
    lines.append("## 本地 `.hex` 自检（S-record 地址区间 / 槽号）")
    lines.append("")
    lines.append("| 文件 | 大小 | 行数 | 载荷 B | 地址区间 | S0 输出名 | 槽 |")
    lines.append("|---|---:|---:|---:|---|---|---:|")

    results = []
    for p in files:
        text = open(p, "r", encoding="latin-1", errors="replace").read()
        cands, full = candidates(text)
        if full is None:
            lines.append(f"| `{os.path.basename(p)}` | 解析失败 | | | | | |")
            continue
        hdr = s0_header(text)
        slot = SLOT_RE.search(hdr)
        lines.append(
            f"| `{os.path.basename(p)}` | {os.path.getsize(p):,} | {full['records']:,} | "
            f"{full['payload']:,} | 0x{full['lo']:X}..0x{full['hi']:X} | `{hdr}` | "
            f"{slot.group(1) if slot else '-'} |")
        if dump:
            for label, cand in cands.items():
                m, total, start, pct = compare(dump, cand)
                results.append((pct, m, total, start, label, os.path.basename(p), len(cand)))

    lines.append("")
    if dump:
        lines.append("## 与 dump 的逐字节比对（按匹配率降序）")
        lines.append("")
        lines.append("| 匹配率 | 匹配/总数 | dump 内起点 | 候选映射 | .hex | 长度 |")
        lines.append("|---:|---:|---:|---|---|---:|")
        for pct, m, total, start, label, name, clen in sorted(results, reverse=True)[:20]:
            lines.append(f"| {pct:.4f}% | {m:,}/{total:,} | 0x{start:X} | {label} | `{name}` | {clen:,} |")
        lines.append("")
        lines.append("## 比对结论")
        lines.append("")
        if results:
            best = max(results)
            pct = best[0]
            if pct >= 99.999:
                lines.append(f"- ✅ **逐字节吻合**：`{best[5]}` 的 **{best[4]}** 与 dump "
                             f"在 `0x{best[3]:X}` 起完全一致（{best[1]:,}/{best[2]:,}）。")
                lines.append(f"- SM100 主程序镜像 = 该映射，长度 {best[6]:,} B "
                             f"(0x{best[6]:X})；`DigiFtpFlasher` 需按此尺寸/基址生成镜像。")
            else:
                lines.append(f"- ⚠️ 最高匹配率仅 **{pct:.4f}%**（`{best[5]}` / {best[4]}），"
                             "尚未找到完全一致映射。")
                lines.append("- 可能原因：dump 不是主程序镜像、原厂对镜像做了额外封装/压缩、"
                             "或本地 `.hex` 版本与本次刷写不一致。")
                lines.append("- 建议：确认原厂工具本次加载的 `.hex` 文件名，"
                             "并用 `--hex` 指定单一文件重跑；同时检查 `[STRUCT]` 日志里的结构推断。")
        else:
            lines.append("- 未产生任何比对结果（没有可用的本地 `.hex` 或解析失败）。")
    else:
        lines.append("## 比对结论")
        lines.append("")
        lines.append("- 当前为**自检模式**：尚未提供 dump 文件。")
        lines.append("- 现场步骤：秤进 `001 SCALE READY UPDATE` → 启动 `watch_stor.py 900` → "
                     "原厂工具加载/刷写 SM100 主程序 `.hex` → 用落盘的 `imgdump_*.bin` 重跑本脚本。")

    out = "\n".join(lines) + "\n"
    print(out)
    with open(REPORT, "w", encoding="utf-8") as fh:
        fh.write(out)
    print(f"report -> {REPORT}")


if __name__ == "__main__":
    main()
