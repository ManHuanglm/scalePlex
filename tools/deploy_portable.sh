#!/usr/bin/env bash
# ScalePlex 便携版 jar 替换部署（加固版）
#
# 背景：2026-12-03 曾出现「GUI 正在运行时被原地覆盖 app jar」，JVM 缓存的 zip
# 索引与新文件错位，用户切到设置页时抛 NoClassDefFoundError: SettingsPanelKt。
# 因此本脚本在替换前【强制检查目标 GUI 未运行】，并在替换后校验 jar 完整性。
#
# 用法：
#   ./deploy_portable.sh                       # 默认部署到 D:/Program Files/ScalePlex
#   ./deploy_portable.sh "E:/other/target"    # 指定便携版根目录
#   FORCE=1 ./deploy_portable.sh              # 跳过进程检查（仅在确认无 GUI 时使用）
#
# 前提：先在项目根执行 gradlew jar（或 gradlew build），生成各模块 build/libs/*.jar。

set -euo pipefail

SRC="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DST="${1:-D:/Program Files/ScalePlex}"
CFG="$DST/app/ScalePlex.cfg"

echo "项目源码 : $SRC"
echo "便携版   : $DST"

# ---- 0. 基本检查 ----
[ -f "$CFG" ] || { echo "错误：找不到 $CFG（目标不是便携版目录）" >&2; exit 1; }
for f in "$DST/ScalePlex.exe" "$DST/runtime/release"; do
  [ -f "$f" ] || { echo "错误：缺少 $f" >&2; exit 1; }
done

# ---- 1. 关键：目标 GUI 绝对不能正在运行 ----
# 注意：Bash 沙箱里 `tasklist` 会返回 0 行（不可用），必须用 Windows API 直接枚举进程快照。
# 2026-12-03 的 NoClassDefFoundError 就是因为误判「无进程」、在 GUI 运行时覆盖了 app jar。
if [ "${FORCE:-0}" != "1" ]; then
  RUNNING="$(python - <<'PY'
import ctypes, ctypes.wintypes as wt

class PROCESSENTRY32W(ctypes.Structure):
    _fields_ = [
        ("dwSize", wt.DWORD), ("cntUsage", wt.DWORD), ("th32ProcessID", wt.DWORD),
        ("th32DefaultHeapID", ctypes.c_void_p), ("th32ModuleID", wt.DWORD),
        ("cntThreads", wt.DWORD), ("th32ParentProcessID", wt.DWORD),
        ("pcPriClassBase", ctypes.c_long), ("dwFlags", wt.DWORD),
        ("szExeFile", ctypes.c_wchar * 260),
    ]

try:
    k = ctypes.windll.kernel32
    k.CreateToolhelp32Snapshot.restype = ctypes.c_void_p
    k.Process32FirstW.restype = ctypes.c_int
    k.Process32NextW.restype = ctypes.c_int
    snap = k.CreateToolhelp32Snapshot(0x2, 0)  # TH32CS_SNAPPROCESS
    pe = PROCESSENTRY32W()
    pe.dwSize = ctypes.sizeof(pe)
    ok = k.Process32FirstW(ctypes.c_void_p(snap), ctypes.byref(pe))
    hits = []
    while ok:
        if "scaleplex" in pe.szExeFile.lower():
            hits.append((pe.th32ProcessID, pe.szExeFile))
        ok = k.Process32NextW(ctypes.c_void_p(snap), ctypes.byref(pe))
    k.CloseHandle(ctypes.c_void_p(snap))
    print(len(hits))
    for pid, name in hits:
        print("  pid=%s %s" % (pid, name))
except Exception as e:
    print(-1)  # 检测失败 -> 保守拒绝部署
    print("  detect error: %s" % e)
PY
)"
  if [ "${RUNNING%%$'\n'*}" != "0" ]; then
    echo "错误：便携版 GUI 正在运行（或进程检测失败），禁止替换 jar！" >&2
    echo "      运行中覆盖 app jar 会导致 JVM zip 索引错位，切页时报 NoClassDefFoundError。" >&2
    echo "      请先完全关闭 ScalePlex（含托盘），再重新执行本脚本。" >&2
    echo "      检测结果：" >&2
    echo "$RUNNING" >&2
    exit 1
  fi
  echo "进程检查 : OK（无运行中的 ScalePlex.exe）"
else
  echo "进程检查 : 已跳过（FORCE=1）"
fi

# ---- 2. 从 cfg 解析 7 个自研模块 jar 名（hash 变化无需改脚本）----
MAP="$(grep -o '[A-Za-z0-9_-]*-0\.1\.0-[a-f0-9]*\.jar' "$CFG" | sort -u)"
COUNT="$(echo "$MAP" | grep -c . || true)"
if [ "$COUNT" -lt 7 ]; then
  echo "错误：从 cfg 只解析到 $COUNT 个模块 jar，期望 7 个" >&2; exit 1
fi
echo "模块 jar : $COUNT 个"

# ---- 3. 校验构建产物齐全 ----
for n in $MAP; do
  mod="${n%%-0.1.0-*}"
  src="$SRC/$mod/build/libs/$mod-0.1.0.jar"
  [ -f "$src" ] || { echo "错误：缺少构建产物 $src（先跑 gradlew jar）" >&2; exit 1; }
done

# ---- 4. 备份 ----
STAMP="$(date +%Y%m%d_%H%M%S)"
BK="$DST/_backup_$STAMP"
mkdir -p "$BK/app"
for n in $MAP; do
  if [ -f "$DST/app/$n" ]; then cp -p "$DST/app/$n" "$BK/app/$n"; fi
done
echo "备份     : $BK/app/"

# ---- 5. 替换 ----
for n in $MAP; do
  mod="${n%%-0.1.0-*}"
  cp "$SRC/$mod/build/libs/$mod-0.1.0.jar" "$DST/app/$n"
  printf "  %-70s <- %-16s %8s bytes\n" "$n" "$mod" "$(stat -c%s "$DST/app/$n")"
done

# ---- 6. 完整性校验：zip CRC + 关键类 ----
python - "$DST/app" <<'PY'
import sys, os, zipfile, glob
d = sys.argv[1]
app = glob.glob(os.path.join(d, "app-0.1.0-*.jar"))[0]
checks = [
    (app, ["com/scaleplex/app/ui/SettingsPanelKt.class",
           "com/scaleplex/app/ui/ContentTabsKt.class",
           "com/scaleplex/app/ui/PacketDebugPanelKt.class",
           "com/scaleplex/app/capture/PacketCapture.class"]),
    (glob.glob(os.path.join(d, "core-0.1.0-*.jar"))[0],
     ["com/scaleplex/core/model/CaptureFrame.class"]),
]
bad = 0
for jar, keys in checks:
    z = zipfile.ZipFile(jar)
    crc = z.testzip()
    print("  %s : CRC=%s entries=%d" % (os.path.basename(jar), "OK" if crc is None else "BAD:" + crc, len(z.namelist())))
    if crc is not None: bad += 1
    for k in keys:
        ok = k in z.namelist()
        print("    %-60s %s" % (k, "OK" if ok else "*** MISSING ***"))
        if not ok: bad += 1
if bad:
    print("校验失败：%d 项，请用 _backup_ 回滚" % bad, file=sys.stderr)
    sys.exit(2)
PY

echo "完成：部署成功。请重新启动 ScalePlex 使新 jar 生效（不要在运行中替换）。"
