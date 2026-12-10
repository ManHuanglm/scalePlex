#!/usr/bin/env python3
"""监视原厂 MiniProgrammer.exe 的私有内存，抓真实 STOR 命令与 Fast Format 镜像。

## 固件下发抓包的三条路线

① **网络层 pktmon（推荐，最直接）** —— 需管理员，能抓到 STOR 命令原文与数据长度。
   在「以管理员身份运行」的 PowerShell / CMD 中执行：

       pktmon filter remove
       pktmon filter add -p 1321
       pktmon start --etw -m real-time          # 留档可重定向 > stor.txt
       # 此时在原厂工具里 File -> Load -> Flash -> Program -> Run
       # 跑完 Ctrl+C，再执行 pktmon stop

   秤在升级模式是 TCP 1321 的 FTP 服务端，控制连接上的 USER/PASS/TYPE/PORT/STOR
   全是明文，pktmon 会逐包打印，比任何内存扫描都可靠。

② **本脚本（无需管理员，只读进程内存）** —— 秤停在 `001 SCALE READY UPDATE`、
   原厂工具「加载 SM100 主程序 .hex」之前/之后启动均可：

       python tools/digi/watch_stor.py 900
       # 再在原厂工具 File -> Load -> Flash -> Program -> Run
       # 结果写在 tools/digi/stor_capture.log；命中镜像自动落盘 imgdump_*.bin

   注意：必须在工具「加载文件之前」启动最稳——旧版只在附加时取一次内存快照，
   工具后面动态分配的发送缓冲区完全没被扫到，曾导致 15 分钟零命中。
   本版每轮重新枚举内存区，已加载状态也能扫到。

③ **ScalePlex 软件内「抓包调试」页** —— 用「手动发包」逐条重放 FTP 会话
   （USER ste / PASS digiscale / TYPE I / PORT / STOR ...），请求与响应都入帧、
   可导出 JSONL；适合离线复现和把现场数据发给同事，不抓原厂工具的包。

## 2026-12-03 15:50 改造：支持 SM100 640K 镜像

原版只落盘 `900K~1.4MB` 且含 `MAIN  VR` / `BOOT  VR` banner 的块，因此
**抓不到 SM100 的 640K 镜像**（SM100 缓冲区没有 MAIN VR banner）。
真机证据：`Buffer Format: Fast Format … 640 / 640 K`，缓冲区 659456 B。

结构对比（两者完全同构，只差镜像尺寸）：

    SM101: 1052672 B = 0x20 工具头 + 1024K (0x100000) 镜像 + 0xFE0 尾部
    SM100:  659456 B = 0x20 工具头 +  640K (0x0A0000) 镜像 + 0xFE0 尾部

本版：
- 尺寸窗口放宽到 600K~1.4MB，落盘所有具备固件特征的候选块（最多 24 个）；
- 不再依赖 banner，改用 0xFF 填充占比 / 精确结构尺寸 / 关键字命中判定；
- 每个落盘块打印结构画像（0xFF 尾段、banner、结构推断），便于离线挑选；
- KEYWORDS 增加 640K / Buffer Format / SM100_ / program4 等现场线索。

落盘后运行 `python tools/digi/verify_640k.py` 与本地 SM100 `.hex` 逐字节比对，
即可确认主程序镜像的基址与尺寸，决定是否放开软件内 SM100 内置刷写。

仅做只读内存采样，不修改原厂进程、不向秤写入任何数据。
"""
import ctypes
import ctypes.wintypes as wt
import os
import sys
import time
import zlib

k32 = ctypes.WinDLL("kernel32", use_last_error=True)
PQI, PVR = 0x0400, 0x0010
MEM_COMMIT = 0x1000
NOACCESS, GUARD = 0x01, 0x100
MAX_REGION = 8 * 1024 * 1024

HERE = os.path.dirname(os.path.abspath(__file__))


class MBI(ctypes.Structure):
    _fields_ = [
        ("BaseAddress", ctypes.c_void_p),
        ("AllocationBase", ctypes.c_void_p),
        ("AllocationProtect", wt.DWORD),
        ("RegionSize", ctypes.c_size_t),
        ("State", wt.DWORD),
        ("Protect", wt.DWORD),
        ("Type", wt.DWORD),
    ]


class PROCESSENTRY32W(ctypes.Structure):
    _fields_ = [
        ("dwSize", wt.DWORD),
        ("cntUsage", wt.DWORD),
        ("th32ProcessID", wt.DWORD),
        ("th32DefaultHeapID", ctypes.c_void_p),
        ("th32ModuleID", wt.DWORD),
        ("cntThreads", wt.DWORD),
        ("th32ParentProcessID", wt.DWORD),
        ("pcPriClassBase", ctypes.c_long),
        ("dwFlags", wt.DWORD),
        ("szExeFile", ctypes.c_wchar * 260),
    ]


k32.OpenProcess.restype = wt.HANDLE
k32.VirtualQueryEx.argtypes = [wt.HANDLE, ctypes.c_void_p, ctypes.POINTER(MBI), ctypes.c_size_t]
k32.ReadProcessMemory.argtypes = [
    wt.HANDLE, ctypes.c_void_p, ctypes.c_void_p, ctypes.c_size_t, ctypes.POINTER(ctypes.c_size_t)
]
k32.CreateToolhelp32Snapshot.restype = ctypes.c_void_p
k32.Process32FirstW.restype = ctypes.c_int
k32.Process32FirstW.argtypes = [ctypes.c_void_p, ctypes.POINTER(PROCESSENTRY32W)]
k32.Process32NextW.restype = ctypes.c_int
k32.Process32NextW.argtypes = [ctypes.c_void_p, ctypes.POINTER(PROCESSENTRY32W)]

LOG = os.path.join(HERE, "stor_capture.log")

# 两种已知的原厂发送缓冲区尺寸：0x20 头 + 镜像 + 0xFE0 尾
STRUCT_SIZES = {659456: "640K (SM100)", 1052672: "1024K (SM101)"}
# BOOT 的缓冲区尺寸未知（S-record 只到 0xE4C8），放宽到 32K~1.4MB
MIN_DUMP = 32_000
MAX_DUMP = 1_400_000
MAX_DUMPS = 60
# 同一块结构缓冲区（MAIN→BOOT 切换时内容会变）最多留几个内容版本
# 原厂刷 MAIN/BOOT 会复用同一块 640K 缓冲，上限太小会把 BOOT 版本挡掉
MAX_STRUCT_VERSIONS = 20


def log(msg):
    line = f"[{time.strftime('%H:%M:%S')}] {msg}"
    print(line, flush=True)
    with open(LOG, "a", encoding="utf-8") as fh:
        fh.write(line + "\n")


def pids():
    """枚举 MiniProgrammer.exe 的 PID（Toolhelp32 进程快照，不依赖 tasklist）。"""
    snap = k32.CreateToolhelp32Snapshot(0x2, 0)  # TH32CS_SNAPPROCESS
    if not snap or snap in (-1, 0xFFFFFFFFFFFFFFFF):
        return []
    pe = PROCESSENTRY32W()
    pe.dwSize = ctypes.sizeof(pe)
    ok = k32.Process32FirstW(ctypes.c_void_p(snap), ctypes.byref(pe))
    found = []
    try:
        while ok:
            if pe.szExeFile.lower() == "miniprogrammer.exe":
                found.append(pe.th32ProcessID)
            ok = k32.Process32NextW(ctypes.c_void_p(snap), ctypes.byref(pe))
    finally:
        k32.CloseHandle(ctypes.c_void_p(snap))
    return found


def regions(handle):
    """每轮重新枚举：加载固件后新分配的缓冲区才不会被漏掉。"""
    out = []
    addr = 0
    mbi = MBI()
    while addr < 0x7FFFFFFF:
        if not k32.VirtualQueryEx(handle, ctypes.c_void_p(addr), ctypes.byref(mbi), ctypes.sizeof(mbi)):
            break
        size = mbi.RegionSize or 0x1000
        if (mbi.State == MEM_COMMIT and 0 < size <= MAX_REGION
                and not (mbi.Protect & NOACCESS) and not (mbi.Protect & GUARD)):
            out.append((mbi.BaseAddress, size))
        addr += size
    return out


def readable(data):
    return "".join(chr(c) if 32 <= c < 127 else "." for c in data)


# 关键词同时覆盖 ASCII 与 UTF-16LE；目标是抓到 `STOR <...>` 的完整原文
KEYWORDS = [
    "STOR ", "USER ste", "PASS digi", "TYPE I", "PASV", "PORT ",
    "main/program", "boot/program", "program4", "program5", "program6",
    "<sm101>", "<sm100>", "sm100font", "sm100const", "sm100bmap",
    "sm101font", "sm101const", "sm101bmap", ".hey", ".hex", ".txb", ".bap",
    "Fast Format", "Buffer Format", "640 / 640 K", "640 K", "1024 / 1024 K",
    "Sending Hex File", "Successful", "SM100_", "SM100+_", "Mv216", "Mv265",
    "Bv200", "升级文件", "220 Welcome", "150 open", "226 transfer",
    "227 Entering", "553 File name", "550 No such",
]
PATS = []
for kw in KEYWORDS:
    PATS.append((kw, kw.encode("utf-8", "replace")))
    PATS.append((kw + "/U", kw.encode("utf-16le", "replace")))

# 镜像内可能出现的 banner / 版本串
BANNERS = [b"MAIN  VR", b"BOOT  VR", b"SM100", b"SM101", b"VR3.", b"VR2.", b"Mv2", b"Bv2"]


def image_profile(data):
    """给一个内存块做固件镜像结构画像：0xFF 尾段、banner、结构推断、缓冲区头字段。"""
    n = len(data)
    tail = 0
    i = n - 1
    while i >= 0 and data[i] == 0xFF:
        tail += 1
        i -= 1
    ff = data.count(0xFF)
    banner = ""
    for kw in BANNERS:
        p = data.find(kw)
        if p >= 0:
            banner = f"{kw.decode('ascii', 'replace')}@0x{p:X}:{data[p:p + 24]!r}"
            break
    hint = STRUCT_SIZES.get(n, "")
    if not hint:
        for s, label in STRUCT_SIZES.items():
            if abs(n - s) <= 0x2000:
                hint = f"≈{label} 结构（size=0x{n:X}, 偏差 {n - s:+d}）"
                break
    # 工具缓冲区头：0x10 = 缓冲区总长，0x14 = 本次数据结束地址
    # （MAIN 实测 0xB0000；BOOT 预期 0x0..0x10000，可据此区分）
    buf_len = int.from_bytes(data[0x10:0x14], "little") if n >= 0x18 else 0
    end_addr = int.from_bytes(data[0x14:0x18], "little") if n >= 0x18 else 0
    return {
        "size": n, "tailFF": tail, "ff": ff, "ffPct": 100.0 * ff / max(n, 1),
        "banner": banner, "hint": hint, "head": data[:0x20].hex(" "),
        "bufLen": buf_len, "endAddr": end_addr,
    }


def looks_like_image(prof):
    """精确结构尺寸 / banner / 明显 0xFF 填充。
    BOOT 尺寸未知，只能靠「大量擦除态 0xFF」识别，故阈值放宽到 20%。"""
    if prof["hint"] or prof["banner"]:
        return True
    return prof["ffPct"] >= 20.0


def main():
    secs = float(sys.argv[1]) if len(sys.argv) > 1 else 300
    deadline = time.time() + secs
    seen = set()
    dumped = set()
    struct_versions = {}
    current_pid = None
    log(f"start, watching {secs:.0f}s; log={LOG}")
    log("目标：SM100 640K 镜像（MAIN / BOOT 均可）。请现在在原厂工具里加载/刷写 .hex")
    log("（只读内存，不写秤；落盘 imgdump_*.bin 后用 verify_640k.py 比对）")

    while time.time() < deadline:
        ps = pids()
        if not ps:
            if current_pid is not None:
                log("MiniProgrammer 已关闭，继续等待重新启动")
                current_pid = None
            time.sleep(0.5)
            continue
        pid = ps[0]
        if pid != current_pid:
            current_pid = pid
            handle = k32.OpenProcess(PQI | PVR, False, pid)
            log(f"attached pid={pid} handle={bool(handle)}")
            if not handle:
                current_pid = None
                time.sleep(0.5)
                continue
        else:
            handle = k32.OpenProcess(PQI | PVR, False, pid)

        regs = regions(handle) if handle else []
        for base, size in regs:
            buf = ctypes.create_string_buffer(size)
            read = ctypes.c_size_t(0)
            if not k32.ReadProcessMemory(handle, ctypes.c_void_p(base), buf, size, ctypes.byref(read)):
                continue
            data = buf.raw[:read.value]

            for label, pat in PATS:
                pos = data.find(pat)
                while pos >= 0:
                    ctx = readable(data[max(0, pos - 24): pos + 120])
                    key = (label, ctx)
                    if key not in seen:
                        seen.add(key)
                        log(f"[{label}] @0x{base + pos:08X} {ctx}")
                    pos = data.find(pat, pos + 1)

            # 600K~1.4MB 且具固件特征的块：结构尺寸按**内容 CRC** 抓多版本
            # （原厂从 MAIN 切到 BOOT 时同一块缓冲区内容会变，只按 base 去重会漏掉 BOOT）。
            if MIN_DUMP <= size <= MAX_DUMP and len(dumped) < MAX_DUMPS:
                prof = image_profile(data)
                if looks_like_image(prof):
                    crc = zlib.crc32(data) & 0xFFFFFFFF
                    structural = bool(prof["hint"])
                    if structural:
                        if struct_versions.get(base, 0) >= MAX_STRUCT_VERSIONS:
                            continue
                        key = (base, crc)
                    else:
                        key = (base, 0)
                    if key in dumped:
                        continue
                    dumped.add(key)
                    if structural:
                        struct_versions[base] = struct_versions.get(base, 0) + 1
                    suffix = f"_{crc:08X}" if structural else ""
                    out = os.path.join(HERE, f"imgdump_{base:08X}_{size}{suffix}.bin")
                    with open(out, "wb") as fh:
                        fh.write(data)
                    log(f"[IMG] {os.path.basename(out)} size={prof['size']} crc={crc:08X} "
                        f"ff={prof['ffPct']:.1f}% tailFF=0x{prof['tailFF']:X} "
                        f"banner={prof['banner'] or '-'}")
                    if prof["hint"]:
                        log(f"[STRUCT] {prof['hint']} bufLen=0x{prof['bufLen']:X} "
                            f"endAddr=0x{prof['endAddr']:X} head={prof['head']}")
                        # 结束地址可区分 MAIN / BOOT：MAIN 实测 0xB0000，BOOT 预期 ≤0x10000
                        if 0 < prof["endAddr"] <= 0x20000:
                            log("[GUESS] 结束地址 ≤0x20000 → 疑似 **BOOT** 镜像，请用 BOOT .hex 比对")
                        elif prof["endAddr"] >= 0x80000:
                            log("[GUESS] 结束地址 ≥0x80000 → 疑似 **MAIN** 镜像")
                        log(f"[IMG-MIRROR] 0x20..0x{0x20 + (0xA0000 if size < 900_000 else 0x100000):X} "
                            f"→ 用 verify_640k.py 提取")

        k32.CloseHandle(handle)
        time.sleep(0.03)

    log(f"end, hits={len(seen)} images={len(dumped)}")


if __name__ == "__main__":
    main()
