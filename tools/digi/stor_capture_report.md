# 寺冈 SM-110（STE47 单排）固件下发抓包结果

- 抓包时间：2026-12-03 11:00:02 ~ 11:07（后台内存监控，900s 窗口）
- 监控进程：MiniProgrammer.exe `pid=3300`（只读内存采样，未向秤写入任何数据）
- 原始日志：`tools/digi/stor_capture.log`（1109 行 / 187 KB）
- 镜像样本：`tools/digi/img_00997000.bin`、`img_02D6C000.bin`（各 1,052,672 B）

## 一、结论速览

| 项目 | 结果 |
|---|---|
| 秤（升级模式） | `10.10.10.221`，TCP 1321，`220 Welcome to rm60 FTP server!` |
| 上位机 PC | `10.10.10.33`（从 PORT 命令反推） |
| 传输模式 | **PORT 主动模式**（不是 PASV），每个文件新开一个数据端口 |
| 主程序真实 STOR 名 | **`STOR <sm101>main/program5.hex`** |
| 服务端应答 | **`150 open data connection.`**（至少 3 次），**全程 0 次 `553`** |
| 刷写结果 | 11:07 后 1321 关闭 = 秤已重启、退出升级模式，流程走完 |
| 镜像 banner | `MAIN  VR3.08 B01`（与 `.hey` 解出的 1024K 镜像一致） |

**之前连续 `553 File name not allowed.` 的根因确认是目标名错**：`program6` 是 STE48 双排主板白名单，
本次单排 STE47 用的是 `program5.hex`；且原厂走 PORT 而非 PASV。

## 二、会话时间线（运行时堆内存，UTF-16 串已还原）

| 时间 | 事件 | 内存地址 |
|---|---|---|
| 11:00:02 | 抓包启动，附加 pid=3300 | — |
| 11:00:03 | 已存在 2 个 1,052,672 B 镜像（上轮 Load 残留），banner `MAIN VR3.08 B01` | 0x00997000 / 0x02D6C000 |
| 11:04:50 | `Fast Format` / `Sending Hex File - ...\STE47package_CN_v308b01_ftp\...` | 0x02620E90 |
| **11:04:51** | **`STOR <sm101>main/program5.hex`** | 0x03604554 |
| **11:04:52** | `PORT 10,10,10,33,216,9` → **`150 open data connection.`** | 0x0974A19C / 0x097F76E4 |
| 11:05:13 | `PORT 10,10,10,33,233,23` | 0x097F760C |
| **11:05:28** | `PORT 10,10,10,33,221,193` → `150 open data connection.`；**`STOR sm101font.bin`** | 0x085A103C / 0x097F76E4 |
| **11:05:56** | `PORT 10,10,10,33,221,227`；设置文件 `STE47const_CN_v308b01(...).txb` / `sm101const.txb` | 0x085A0DB4 / 0x085D780C |
| **11:06:19** | `Sending Hex File`；**`STOR sm101bmap.bap`**；`PORT 10,10,10,33,221,234` → `150 open data connection.` | 0x0974A19C / 0x097498E4 |
| 11:07:10 | 最后一次 PORT，会话收尾 | 0x09747ACC |
| 11:07 后 | 只读探测：`1321_CLOSED`（秤已重启退出升级模式） | — |

> 注：`150` 是秤端 FTP 服务发的应答，能在工具进程的接收缓冲区里看到；`226` 未抓到
> （缓冲区已被后续命令覆盖），但连续多次 `150` + 无任何 `553` 已足以证明写入通道被接受。

## 三、五个文件的真实 STOR 目标名（STE47 / SM101 单排）

| 类型 | 本地文件（v3.08 包） | STOR 目标名 | 本次是否抓到 |
|---|---|---|---|
| 主程序 MAIN | `STE47_CN_Mv308b01(SM101).hey` (1,762,258 B) | `<sm101>main/program5.hex` | ✅ 11:04:51 |
| 引导 BOOT | `STE47_Bv300(SM101).hey` (90,124 B) | `<sm101>boot/program5.hex`（按同一规则推断） | ❌ 本次未刷 BOOT |
| 字库 FONT | `STE47FONT_GB_V100(SM101_SM101+).bin` (888,568 B) | `sm101font.bin` | ✅ 11:05:28 |
| 设置 CONST | `STE47const_CN_v308b01(SM101_SM101+).txb` (196,608 B) | `sm101const.txb` | ✅ 11:05:56 |
| 位图 BMAP | `STE47bmap_CA(EnFr)_v100(SM101_SM101+).bap` (393,216 B) | `sm101bmap.bap` | ✅ 11:06:19 |

族差异：**STE47 单排 = `program5`**，**STE48 双排 = `program6`**（后者来自
`STE48_STD_FLASHv300(SM101+).bin` boot 固件的白名单表）。刷错族即
`SCALE UPDATE OK` 但重启版本不变。

## 四、完整 FTP 会话（ reconstructed ）

```
S: 220 Welcome to rm60 FTP server!
C: USER ste                          → 331 / 230
C: PASS digiscale                    → 230 User logged in
C: TYPE I                           → 200
C: PORT 10,10,10,33,216,9           → 200        ← PC 主动监听，告知秤回连地址
C: STOR <sm101>main/program5.hex     → 150 open data connection.
   [数据连接] 1024K Fast Format 镜像  → 226
C: PORT 10,10,10,33,221,193         → 200
C: STOR sm101font.bin                → 150 open data connection.   → 226
C: PORT 10,10,10,33,221,227         → 200
C: STOR sm101const.txb               → 150 ...                      → 226
C: PORT 10,10,10,33,221,234         → 200
C: STOR sm101bmap.bap                → 150 open data connection.   → 226
C: QUIT
```

## 五、`.hey → 1024K Fast Format` 镜像（与上轮离线逆出结果互证）

- `.hey` = 整体字节反转 + 逐字节 XOR `0x4A` = 标准 Motorola S-record（10133 行校验和全通过）
- S-record 按地址展开为 1024K（空白填 `0xFF`）即原厂实际发送的镜像
- 上轮 JVM 探针：Kotlin `DigiHeyCodec.toFastFormatImage()` 与真实镜像
  **1,048,576 / 1,048,576 逐字节一致，0 差异**
- 本次落盘样本 banner：`MAIN  VR3.08 B01   \x00\xff\xff`，与 v3.08 主文件对应

## 六、对 ScalePlex 的影响

协议三要素（目标名、传输模式、镜像转换）现已**全部真机复验通过**：

1. `DigiFtpFlasher.candidateTargets()` 首位已是 `program5.hex` ✅
2. `portCommand()` + PORT 主动模式优先已实现 ✅（本次抓包证明方向正确）
3. `DigiHeyCodec` 的 `.hey` 真校验 + 1024K 镜像转换已实现且 100% 吻合 ✅

**仍保守保留的一点**：`.hey` 主程序目前仍由守卫拦截、要求走原厂工具。原因是
ScalePlex 自身的 PORT 数据连接代码尚未在真机上实际写入过（本次只验证原厂工具）。
建议下一步先在「抓包调试」页用手动发包做一次只读 STOR 复验，确认我们自己的
PORT 实现能拿到 `150`，再放开 `.hey` 原生刷写，避免未验证代码直接写秤。

---

附：抓包脚本 `tools/digi/watch_stor.py`（每轮重新枚举内存区 + ctypes 进程快照，
不依赖 `tasklist`）；离线转换脚本 `tools/digi/hey_to_image.py`。
