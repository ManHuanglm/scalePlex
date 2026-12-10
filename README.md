# ScalePlex 条码秤管理系统

ScalePlex 是一款基于 Kotlin / Compose Desktop 的跨品牌条码秤管理软件，提供商品（PLU）资料编辑、
多秤批量下发、流水回收、时间同步、标签模板设计与协议级在线检测等能力。驱动层按品牌插件化，
新增品牌只需实现 `IScaleDriver` 并注册到 `ScaleDriverFactory`，UI 与业务层零改动。

## 核心功能

- **设备管理**：添加秤时输入 IP 自动识别品牌与型号（端口指纹 + 协议握手探测）；按品牌自动分组；
  协议级在线检测（间隔可配，5s~600s）；**网段批量发现**（输入 IP 前缀与尾段范围并发探测，
  只列出完成协议握手的秤，勾选后批量入库）。
- **PLU 管理**：商品编辑（名称/条码/价格/部门/保质期/热键等 60+ 字段）、分类管理、Excel/文本导入导出。
- **批量下发**：勾选多台秤并发下发（信号量限流 4 并发），支持按分组一键下发；可选自动下发。
  每次 PLU 下发成功后会**顺带把秤内时钟校准到本机**（机型不支持则跳过，不影响下发结果）。
- **下发/回收交互**：PLU 下发与流水/PLU 回收统一弹窗选择目标秤（全部启用秤/单台，默认第一台在线秤）；
  大华回收结果先表格多选，再按「覆盖导入 / 增量导入 / 重试 / 取消」决定入库方式。
- **流水回收**：读取秤端销售明细并入库（DIGI 8442 族、大华已接入，其余品牌待校准）；
  托利多另提供秤端推送接收器（运维中心启停，TCP+UDP 2305 双栈，实测走 UDP），不依赖 MTScaleKey 服务。
- **交易流水页**：独立页面按设备/日期筛选本地流水，顶部汇总条数与本币合计金额；「读取流水」按
  所选范围整批回读（默认跳过已知离线秤，「全部设备」只读在线秤），支持导出 Excel、清空本地缓存。
  回读采用**整批替换**语义，重复点击不会产生重复行。
- **导航折叠**：左侧导航可收起为纯图标栏（悬停气泡显示页面名），折叠状态随配置持久化；
  窗口宽度低于 900dp 时自动收起。
- **时间同步**：单台/批量对秤校时（支持的品牌见下表）。
- **标签模板**：本地标签设计器 + 托利多原厂编辑器（VisEdit/bLabel/SmartLabel）联动。
- **日志调试**：原始报文抓取、日志窗口（文件位于数据目录 `logs/scaleplex.log`）。
- **抓包调试页**（侧栏「抓包调试」）：独立工作台，四个捕获源汇成一条实时帧流——
  ① 应用内驱动 TX/RX（`CommEventBus` 埋点）；② UDP 多端口监听（默认 2305/5002，
  抓秤端主动推送）；③ TCP 中继（本机端口 → 秤 IP:端口，双向录制，把秤的上位机地址
  临时指向本机即可抓完整会话，无需管理员权限 / pcap）；④ 手动发包（HEX 或文本，
  TCP/UDP，请求与响应都入帧）。列表按方向/来源/类型/关键字筛选，详情提供
  **HEX dump（偏移+ASCII）、UTF-8·GBK 自动文本、结构化解析**（ARTS Publish 字段、
  FTP 应答码含义与命令参数），支持 JSONL 无损导出 / 导入回放、暂停、自动滚动、
  帧数与字节统计。比设置页那个只读快照弹窗更适合现场调秤。
- **写操作安全网**：下发前差异预演（新增/覆盖/未变逐条列出 + 本次快照编号）、写前自动保存
  **秤端** PLU 全量快照、一键回滚并逐条回读校验；清空/删除需显示实时条数并输入设备名确认，
  拿不到快照时直接拒绝执行（2026-11-30 `ClearData` 误清空 976 条事故的防护）。
- **运维中心**：操作审计日志（`operation_log`）、秤端快照历史、下发任务历史
  （持久化到 `deploy_task`，支持失败重试 / 停止当前下发）、托利多流水推送接收器状态、
  原始报文留档与「已发现托利多秤」列表。

## 支持品牌与真机校准状态

| 品牌 | 传输 | 默认端口 | 在线检测 | PLU 下发 | 回收 | 时间同步 | 备注 |
|---|---|---|---|---|---|---|---|
| DIGI 寺冈 | UDP/TCP/FTP | 秤号(1) | ✅ | ✅（8442 族 / b 族） | ✅（8442/b 族；ETP 族仅回收） | ✅（b 族） | 8442 族走 TWS.exe 工具链；b 族走 SMScaleAPI.dll；ETP 族（SM-120）仅 FTP 回收；**秤内固件升级**见下文 |
| 梅特勒-托利多 | TCP | 3001 | ✅ | ✅（Delete+Update） | ✅（ReadAll） | ✅ | 无服务直连：`MTScaleKey.config` 里 `ServerUsed=false`，32 位 PowerShell 桥接 `MTScaleAPI.dll` 直连秤，无需管理员权限/中间件 |
| 顶尖 Aclas | TCP | 5002 | ✅ | ✅ | ✅ | ❌ | 经 AclasSDK.dll（需配置工具目录） |
| 容大 Rongta | UDP | 5001 | ✅ | ✅（真机通过） | ✅（真机通过） | ✅（真机通过） | RLS1000 私有二进制协议（详见下文"协议速览"）；回收走官方 rtslabelscale.dll 桥接 |
| CAS 凯士 | TCP | 20304 | ✅ | ✅（真机通过） | ✅（真机通过） | ✅（读时间✓） | 原厂 Cl5k .NET 库生成协议帧 + 裸 TCP 发送（详见下文） |
| 大华 DAHUA | TCP | 4001 | ✅ | ✅（真机通过） | ✅（真机通过） | ✅（真机通过） | TMA_07 ASCII 协议，裸 Socket 免 DLL；流水回收✓、标签格式表✓；**无远程删除/清空命令**、时钟仅可写 |
| 友声 YouSheng | TCP | **33581** | ✅ | ✅（真机通过＋回读校验） | ✅（真机通过） | ✅（真机通过） | 原生 TXT 协议（零 DLL 依赖）；**33571 只通 TCP 不认协议，会把 PLU 写成"假成功"** |
| 佰伦斯 BLS / 佰仕特 | UDP | **5002** | ✅（真机通过） | ✅（官方 `MUABLS.exe` SDK） | ❌ | ❌ | TLB150A 真机校准 @192.168.0.75；BLS 275B 握手帧→19B ACK；官方 SDK 仅提供下发，无回收/校时/流水；**该秤也开放 TCP 4001，自动识别必须排在大华端口指纹之前** |
| 辉宏 HuiHong | UDP | 1111 | 基础 | 待校准 | ❌ | ❌ | 协议未真机校准 |

> ✅ = 已真机验证；"基础"= 通道可用但协议帧未与实体秤比对；工具链类驱动需在系统设置中配置
> 原厂 DLL/工具目录（`scaleplex.digi.tools`、`scaleplex.mt.dll`、`scaleplex.aclas.tools`、
> `scaleplex.cas.tools`、`scaleplex.yousheng.tools`、`scaleplex.rongta.tools`、
> `scaleplex.bailunsi.tools`）；佰伦斯工具已内置随应用自动释放，无需手工配置。

## 模块结构

```
app/            Compose Desktop UI（设备/PLU/流水/标签/设置面板）
core/           领域模型（ScaleDevice/PluItem/LabelTemplate...）+ i18n（中/英）
communication/  TCP/UDP/串口传输抽象（超时重试、报文事件总线）
db/             SQLite（schema 迁移 V1~V8），数据目录 ${scaleplex.data.dir:-~/.scaleplex}
                V7 增加 scale_plu_snapshot / deploy_task / trade_push_raw 三张运维表；
                V8 为 trade_push_raw 增加 proto/frame_type，并新增 arts_device_publish 设备发布表
service/        业务服务（ScaleService 并发下发、PluService、TradeLogService...）
driver-api/     IScaleDriver 驱动契约 + ScaleDriverFactory + ScaleDetection
driver-impl/    各品牌驱动实现 + 自动识别引擎（ScaleAutoDetector）
tools/          现场运维脚本（托利多推送抓包、寺冈固件抓包/`.hey` 转换、便携版部署）
```

## 构建与运行

```bash
# 环境：JDK 21+（本机示例：D:\jdk-21.0.13.1+2）
.\gradlew.bat :app:run                 # 开发运行
.\gradlew.bat :app:createDistributable # 打包（依赖 GitHub 下载 wix，网络受限时不可用）
.\gradlew.bat test                     # 单元测试（*RealMachineIT 为真机测试，秤不可达自动跳过）
```

### 托利多推送抓包（现场补协议）

```bash
python tools/trade_push_capture.py                    # 默认 TCP+UDP 多端口（含 2305），常驻
python tools/trade_push_capture.py --duration 900     # 抓 15 分钟后自动退出
python tools/trade_push_capture.py --tcp-ports 2305 --udp-ports 2305 --out capture.jsonl
```

逐帧写 `app/data/logs/trade_push_capture.jsonl`（协议/来源/长度/HEX/ASCII 视图）。默认**只读监听**，
不回 ACK、不向秤发送任何数据。2026-12-01 用它在 UDP 2305 抓到托利多 ARTS 设备发布帧。

图形化替代方案：侧栏「抓包调试」页。Python 脚本适合无人值守长时抓，GUI 页适合边操作软件边看
实时双向流——特别是 TCP 中继，可把原本要 Wireshark + 管理员权限才能看到的会话直接在软件内录下来。
抓到的帧用「导出」存成 JSONL，回办公室后用「导入」回放，解析视图不依赖现场设备。

> 注意：UDP 监听端口若已被应用内流水推送接收器占用（如 2305），页面会逐端口报占用错误；
> 此时直接看「应用内报文」或先在运维中心停用接收器即可。

## 快速上手

1. **添加秤**：设备管理 → 添加秤 → 输入 IP（新增设备输入停顿 1.2 秒自动识别；也可点「识别」手动触发）。
   识别命中后自动回填品牌/型号/通信方式/端口。
2. **录入商品**：PLU 管理页编辑商品资料（或 Excel 导入）。
3. **下发**：PLU 页勾选商品 → 「下发选中」→ 弹窗选择目标秤（全部/单台，默认第一台在线秤）→ 一次性下发；
   或设备管理勾选目标秤 → 「下发选中设备」，按分组一键下发。
4. **回收**：PLU 页「回收」→ 弹窗选秤；大华秤回收结果表格多选后选择
   「覆盖导入（清空本地商品库）/ 增量导入（合并）/ 重试 / 取消」，其他品牌自动入库。
5. **在线检测**：心跳轮询自动运行，也可侧边栏手动刷新。

## 协议速览（真机校准结论）

### 容大 RLS1000（UDP 5001，已真机验证）

- 会话帧 `0E 01 00 34 12 00` + BCD 时间戳 → 配置帧 `0E 04 00 04 04 04 04` →
  0B 数据帧（每帧 4 条 PLU 子记录）+ 01 名称帧（每 PLU 一帧）→ 结束帧 `0E 02 00 34 12 00`。
- 固定 257 字节帧，**每帧重复发送 8 次**（无应用层 ACK 重传机制），秤端每帧回 1 字节 `0x02`。
- 子记录（64B）字段：品名 GBK 36B（+0）、货号 int24 大端（+36）、部门 BCD（+41）、条码 int8（+42）、
  **价格 4B BCD ×100 大端数字序（+43，如 20.00 → `00 00 20 00`）**、保质期 int8 天（+50）。
- **时间同步** = 单发会话开场帧（BCD 当前时间）×8；**红线：绝不能补发 `0E 02` 结束帧**——
  空会话提交会清空秤端 PLU 表。
- **PLU 回收** = 官方 `rtslabelscale.dll` 桥接（内置 32 位自研桥接 exe，NDJSON 输出）：
  PC 发 `0E 03 00 {slot LE16}{0x80}` 逐槽请求，秤回 64B 记录或 `FF` 空槽填充。
- 注意：原厂 DLL `rtslabelscale.dll` 的 TCP 5001 通道未被 GUI 使用，实际传输为 UDP。

### CAS 凯士 CL 族（TCP 20304，已真机验证）

- 协议帧由原厂 Cl5k .NET 库生成（`Cl5k.Plu.Make4Download` / `ScaleDate.Make4Download|Make4Upload`），
  Kotlin 裸 TCP 发送（×8 连发）；PLU 结构需手动填充 `PluSchema`（23 个 FieldInfo）。
- PLU 回收无需桥接：直接拼请求帧 `R02F{dept:X2}{plu:X6},00\n` 逐号查询，
  按回帧 `F={code:X2}.{type},{len:X}` 解析（**len 为十六进制**）。
- 时间同步/读时间：`W45F01` 帧（DateInfo，arrSystemDate 原始字节非 BCD）。
- 注意：手工逆向帧一律被秤端回 `W02:EFE` 拒绝，必须走原厂库生成。

### 大华 DAHUA TMA_07（TCP 4001，已真机验证）

- 全 ASCII 文本帧（PC 端 CRLF 结尾，秤端应答以 ETX(0x03) 结尾），裸 Socket 免 DLL。
- PLU 下发 `!0V{号}A{73位数字段}{条码段}`（ACK 不区分成败，无效记录前置拦截）；
  回收 `!0U{号}A`（空槽 = `noplu`）；流水 `!0J{记录}A`（结束 = `0j{no}ac`，`!0HA` 清空）；
  校时 `!0P{yyMMddHHmm}`；标签格式表 `!0L{页}A{23×4位}`（4 页 92 格）。
- 73 位数字段：商品代码7 + 单价6(分/kg) + 称重方式1 + 特殊6 + 有效期3 + 店号2 + 部门2 +
  代号13 + 皮重5 + 标签2 + 打折2 + 时段24；条码段 `B{条码}C..D..E`。
- 流水数据 56-58 位：时间10（**月份≥10 编码为 0x10+m 十进制**，27=11月）+ 店号4 + PLU4 +
  重量6(0.1g) + 单价6(0.1分) + 总价6(分) + 折前6(角，不映射) + …
- **秤端行为**：无远程删除/清空命令（官方软件亦无）；时钟仅可写不可读；会话活跃期间
  拒绝新 TCP 连接（驱动已做操作互斥，批量下发每条独立连接）。

### 友声 JH 系列（TCP 33581，原生 TXT 协议，2026-11-30 真机全功能验证）

- **零依赖**：驱动直接实现秤端 TXT 协议（`YouShengTxtProtocol`），不再需要 32 位
  `JHScale.dll` / `YouShengBridge.exe` / 工具目录，Windows 之外也能跑。
- **帧格式**：一行 = 字段 TAB 分隔、以 `\t\r\n` 结尾；命令 `UPL INF/PLU/REP/TIM`（读）、
  `DWL PLU/TIM`（写）、`CLR PLU/REP`（删），应答以 `END <类型>` 收尾。
- **端口**：数据口是 **33581**。33571 能建立 TCP 连接但秤端不解析协议帧，
  会表现为"软件显示下发成功、秤里没有商品"、回收与流水恒为空。老库由 SchemaV6 迁移修正。
- **在线判定**＝真实握手（`UPL INF` → `END INF`），不以 TCP 连通当在线。
- **写操作一律回读校验**：下发后按货号逐条回读（单条 ~70ms，比全量回读快两个数量级），
  删除/清空/校时/清流水同样回读确认，杜绝"假成功"。
- **数值编码**：`<整数>,<小数位数>`（`555,2` = 5.55，`25,3` = 0.025kg），
  不是"逗号＝小数点"——按后者解析会把 5.55 读成 555.2。
- **字符集**：按握手 `INA` 声明收发（本机 UTF-8，老机型 GBK）。中文品名下发/回收
  均原样往返，旧的 GBK 桥接导致的秤面乱码已消除。
- **混合编码老数据**：真机同一台秤上并存三种记录——我们写入的中文是 UTF-8（`E5 A4 A7…`=大白菜）、
  秤里原有 500+ 条老记录是 GBK（`D4 AA C9 FA`=元生）、出厂国际模板的泰文/希伯来文是 UTF-8 且
  有的被固件按字节长度**截断**（`E0 B9 3F`）。回读因此**逐行按"非 ASCII 字节中的非法占比"判定**：
  几乎全过 → UTF-8（容忍截断字节），大面积非法 → GBK。一刀切按 UTF-8 会让老品名变成
  `▪▪▪▪▪▪▪600g/份` 豆腐块，一刀切退回 GBK 会把泰文变成 `喔涑弗`。
- 真机实测：探测 0.35s、校时 3.5s、流水 35 条 2.9s、回收 504 条 23s、单条下发+校验 1.3s。

### 寺冈秤内固件升级（原厂 Mini Programmer 链路）

设备管理 → 选寺冈设备 → 详情面板「固件升级」。功能分三层，只有第 3 层交给原厂工具：

1. **固件包解析**（`DigiFirmwareCatalog`，纯 Kotlin、可离线验证）。扫描原厂「升级文件」目录
   （目录 + zip，zip 中文条目名支持 GBK 兜底），按目录聚合成升级包：
   - `.bin/.txb/.bap` 读容器头，实测有 **3 种变体**：
     `SM101 UPDATESTARTADDENDADDLENVER`（SM 族，头 58B，`len == size`）、
     `RM60UPDATESTARTADDRENDADDRLENVER`（RM 族，魔法无空格）、
     `STARTADDRESSENDADDRESSFILELENGTH`（老 SM100，无型号，头 128B，`len == size - 128`）；
     三者共同约束 `end - start + 1 == len`，解析时交叉校验。
   - `.hex` 按 Motorola S-record 解析：S0 取输出文件名（含型号版本）、S1/S2/S3 累加地址区间、
     逐行校验 checksum、S8/S9 判定结尾。
   - `.hey` 已可还原为 Motorola S-record 并逐行校验（见 §4 `DigiHeyCodec`），
     型号/版本优先取 S0 头里的原厂输出名，文件名兜底；
   - 完整性判定按官方流程：主程序 + 字库 + 设置 + 位图齐全且各一份；引导程序可选
     （官方文档说明 boot 已是新版可跳过）。解压目录与同名 zip 会按内容签名去重。
   - 真机包实测：`E:\Program Files (x86)\MiniProgrammer\升级文件` 扫出 44 个包，
     SM101 最新完整包 v3.08（主/引导/字库/设置/位图 5 件，全部校验通过）。
2. **前置检查**（`DigiFirmwareUpdater.preflight`）。按官方硬性要求逐条拦住失败点：
   机型必须在 `SM100/SM101/SM120/RM40/RM50/RM60` 清单内、固件包型号需与设备匹配
   （忽略 `+`/`-`）、原厂 `MiniProgrammer.exe` 必须存在、**本机 IP 必须落在
   `10.10.10.1~240`**（官方：否则工具直接弹 "IP address is invalid" 拒绝工作）、
   并提示确认秤端已显示 `001 SCALE READY UPDATE`。
3. **启动原厂工具（兜底入口）**。早期只做包校验 + 前置检查 + 启动 + 审计
   （`operation_log` 记 `firmware.launch`），现在软件内已可原生刷写（见 §4），
   该入口保留用于需要原厂私有流程的场景；对话框内给出官方 6 步指引：
   设 IP → 关机按住 `[Re-Zero]+[Preset 22]` 开机 → 屏显 S-OFF 按主板白钮 → 选 `1-ethernet`
   → 工具里 `File→Load` 主程序 `.hey` → `Flash→Program→Run`，之后依次 `.bin/.txb/.bap`
   （`.hex` 不用下传，每次升级前需重新进入以太网升级模式）。

4. **原生刷写**（`DigiFtpFlasher`，协议、目标名、数据通道与镜像格式全部复验通过）。
   2026-12-03 已在升级模式真机抓到完整刷写会话（全程 0 次 `553`、多次
   `150 open data connection.`，见 `tools/digi/stor_capture_report.md`），
   并用 ScalePlex 自己的 PORT 实现做只读 STOR 复验拿到 `150`；
   `.hey` 现已可在软件内直接转换并刷写。
   升级模式下秤在 **TCP 1321** 起一个最小 FTP 服务，实测应答：

   ```
   S: 220 Welcome to rm60 FTP server!
   C: USER ste        → 331 User name okay, need password.
   C: PASS digiscale  → 230 User logged in, proceed.
   C: TYPE I          → 200 TYPE command okay.
   C: PORT 10,10,10,33,232,130 → 200 PORT command okay.（原厂走主动模式）
   C: STOR <sm101>main/program5.hex → 150 open data connection.（真机复验）
   C: <数据连接写 1024K> → 226 transfer complete.
   C: PASV            → 227（boot 也支持，驱动作为回退）
   C: SYST/PWD/SIZE/HELP/FEAT → 502（不支持枚举，路径只能由型号推导）
   ```

   > 早期用 `main/program` / `program6` + PASV 探测一律 `553 File name not allowed.`，
   > 根因是**目标名错 + 传输模式错**，不是写保护。

   **2026-12-02 二进制逆向 + 2026-12-03 运行时抓包**（不再靠猜名字）：
   - 原厂 `MiniProgrammer.exe` 的 Unicode 字符串表（0xBB7C~0xC3A0）给出
     `<sm100|sm101|sm120|rm60>main/program` / `…boot/program` 与本地文件名
     `sm101font.bin` / `sm101const.txb` / `sm101bmap.bap`；
   - 秤端升级模式 boot 固件 `STE48_STD_FLASHv300(SM101+).bin` 内的 FTP 服务端表
     （0xF580~0xFB00）给出白名单 `<sm101>main/program6`、`<sm101>boot/program6`、
     `sm101font`、`sm101const`、`sm101bmap`，后缀白名单 `.hex/.bin/.txb/.bap`，
     以及应答 `150 open data connection.` / `227 Entering Passive Mode (` /
     `425 Can't open data connection.` / `553 File name not allowed.`；
   - **2026-12-03 从工具运行时私有内存抓到真实命令**：`STOR <sm101>main/program5.hex`
     （本次现场是 STE47 单排）与 `PORT 10,10,10,33,209,193`、
     `PORT 10,10,10,33,233,23`（**主动模式 PORT，不是 PASV**）。
     即 `program5` 对应单排 STE47、`program6` 对应双排 STE48——此前只试
     `program6` 一直 553，很可能就是没试到 `program5`。

   驱动把 `program5.hex` 放候选首位，同时保留 `program6` / 无数字 / 带后缀变体，
   逐个 `STOR`、5xx 自动换下一个；数据连接**优先 PORT**（原厂实测路径：本机监听、
   把地址端口告诉秤，STOR 后 accept），被拒回退 PASV，最后才内联写入控制连接。
   全部 553 时提示确认秤是否停在 `001 SCALE READY UPDATE`。

   **2026-12-03 完整会话真机复验**（`tools/digi/watch_stor.py` 只读内存抓包，
   报告 `tools/digi/stor_capture_report.md`、日志 `stor_capture.log`）：
   秤 `10.10.10.221`、PC `10.10.10.33`，11:04~11:07 依次刷主程序 / 字库 / 设置 / 位图：

   | 时间 | 命令 | 应答 |
   |---|---|---|
   | 11:04:51 | `STOR <sm101>main/program5.hex` + `PORT 10,10,10,33,216,9` | `150 open data connection.` |
   | 11:05:28 | `STOR sm101font.bin` + `PORT …,221,193` | `150 open data connection.` |
   | 11:05:56 | 设置 `sm101const.txb` + `PORT …,221,227` | 通道打开 |
   | 11:06:19 | `STOR sm101bmap.bap` + `PORT …,221,234` | `150 open data connection.` |

   **全程无一次 `553`**，刷完 1321 关闭（秤自动重启退出升级模式）。此前连续 553
   确认为目标名错（`program5` vs `program6`）+ 传输模式错（PORT vs PASV）叠加。
   两个落盘镜像均 1,052,672 B、banner `MAIN  VR3.08 B01`，与 v3.08 `.hey` 同源。

   **`.hey` 已彻底逆出（2026-12-03）**：它其实是**标准 Motorola S-record 文本经
   「首尾反转 + 每字节 XOR 0x4A」混淆**（解码后字节集恰好只有
   `0-9 A-F` + `\r` + `\n` + `S` 共 19 种）。`DigiHeyCodec` 还原后逐行校验校验和，
   把主程序/引导程序的 `valid` 做成**真校验**（此前只按文件名识别、恒为真）；
   `toFastFormatImage()` 把 S-record 按地址展开成 1MB（空白填 `0xFF`）——
   与工具内存 dump 出的真实镜像 `0x20..0x100020` 段比对 **1048576/1048576 完全一致**，
   前面 0x20 字节只是缓冲区头、不参与发送（原厂发送量正好 1024K）。
   离线转换：`python tools/digi/hey_to_image.py <包.hey> <输出.img>`，
   同时导出标准 `.hex` 便于比对。

   **2026-12-03 后续（同日）**：用 ScalePlex 自己的 `DigiFtpFlasher` 在
   `10.10.10.221` 做只读 STOR 复验，`PORT 10,10,10,33,232,130` 回 `200`、
   `STOR <sm101>main/program5.hex` 回 `150`，确认目标名与 PORT 通道都被秤接受；
   又用本地模拟 FTP 服务端做了端到端字节验证（PORT 数据连接字节完整、
   `.hey→1024K` 镜像逐字节一致、只读自检零字节），见
   `DigiFtpFlasherIntegrationTest`。因此 **`.hey` 原生刷写已放开**：
   `flash(..., allowHey = true)` 逐行校验 S-record → 转 1024K 镜像 →
   `program5.hex` + PORT 发送；默认仍关闭，须在 UI 确认弹窗点「内置刷写」。
   页面同时保留「用原厂工具刷写」兜底，以及「只读自检」按钮（只发 STOR 看应答，
   不写任何字节）。**2026-12-03 下午用户真机验证：软件内刷写成功**，
   审计 `firmware.flash` 连续 7 条 `ok=true written=1 failed=0`
   （主程序 `.hey`、字库、设置、位图），证明整条链路完全打通。

   > **现场注意**：升级模式有空闲超时，且只发 STOR 不写数据会让秤端服务端卡在
   > 等数据连接，反复探测可能导致秤提前退出升级模式。**进 `001 SCALE READY UPDATE`
   > 后直接刷写，不要先自检/探测**；一次刷不完需断电重启重新进入。

   **机型/族匹配（用户确认，2026-12-02）**：原厂 110 秤有**两种主板**——
   `STE47` = **单排显示**（包名带 `(SM101)`），`STE48` = **双排显示**（包名带 `(SM101+)`）。
   两者都是 110 的固件，靠**看秤屏单排还是双排**来选包。刷错族的表现是：
   秤显示 `SCALE UPDATE OK`、重启后**版本仍是旧的**（bootloader 收下了传输，但镜像不属于该主板）。
   `SM-110P/N` 不在原厂下拉清单里，因此驱动把 `SM110` 与 `SM101` 视为互认，
   界面另加「主板：STE47 单排 / STE48 双排」过滤与每包的族标注。

   审计记 `firmware.flash`（失败时带 `reason=`）。固件升级会清空秤内 PLU 与流水，
   重启后回读为 0 条，需从 PLU 库重下或从刷写前快照（`scale_plu_snapshot`）还原。

   **SM100 / SM100+ 适配（2026-12-03）**：这一系的包**全是明文 `.hex`**
   （`SM100package_CN_v216_ftp`、`SM100+package_CN_v265_ftp` 等，位于
   `升级文件\SM100升级文件`），没有 `.hey`。旧逻辑按「`.hex` 不用下传」把它们
   全过滤掉，会直接报「包内没有可下传的文件」。现在：
   - 仅当包里**存在 `.hey`**（SM101 系）才排除 `.hex`；SM100 系的 `.hex` 就是主程序/引导程序；
   - `.hex`/`.hey` 都先逐行校验 S-record，再按机型展开成**对应尺寸**的 Fast Format 镜像：
     SM101 系 1024K、SM100 主程序 **640K**（见下方 dump 结论）；
   - 目标名由 **S0 输出名中间的槽号**精确生成（`MiniProgrammer.exe` 里的模板是
     `<sm100>main/program?.hex`）：

   | S0 头 | 机型 | 类型 | STOR 名 |
   |---|---|---|---|
   | `SM100_1_Bv200.out` | SM100 单排 | BOOT | `<sm100>boot/program1.hex` |
   | `SM100_3_Mv216.out` | SM100 单排 | MAIN | `<sm100>main/program3.hex` |
   | `SM100_2_Bv200.out` | SM100+ 双排 | BOOT | `<sm100>boot/program2.hex` |
   | `SM100_4_Mv265.out` | SM100+ 双排 | MAIN | `<sm100>main/program4.hex` |
   | `SM101_5_Mv308.out` | SM101 STE47 单排 | MAIN | `<sm101>main/program5.hex`（真机已验证） |

   真实样本：`SM100_CN_Mv216.hex` 7651 行 / 611616 B 载荷（槽 3）、
   `SM100_Bv200.hex` 498 行（槽 1）、`SM100+_CN_Mv265.hex` 8099 行（槽 4），
   校验和全通过，主程序地址一律 `0x10000..0xB0000`。字库/设置/位图候选补了带语言标签的变体
   （如 `sm100font_GB.bin`、`sm100const_CN.txb`），`sm100bmap.bap` 固定。
   单测见 `DigiFtpFlasherSm100Test`、`DigiFtpFlasherIntegrationTest`。

   > 机型切到 SM100 时，页面会**自动把固件目录指到同级的 `SM100升级文件`**、
   > 并放宽遗留的 STE47/STE48 族过滤，否则 SM100 包会被全部隐藏。
   > SM100 字库/设置/位图的确切目标名仍建议现场点一次「只读自检」或抓包确认。

   **2026-12-03 16:05 抓 640K 镜像、确认主程序并放开内置刷写**（秤再次进
   `001 SCALE READY UPDATE`，原厂工具 pid 11516 加载 `SM100+_STD_Mv203.hex`）：
   - `tools/digi/watch_stor.py` 已放宽到 600K~1.4MB、不再依赖 `MAIN VR` banner，
     落盘两个 **659456 B** 缓冲区 `imgdump_02CF9000_659456.bin` /
     `imgdump_0611E000_659456.bin`；同时抓到 `640 / 640 K`、`Successful`、
     `PORT 10,10,10,33,210,72` 完整刷写会话（2110 条命中 / 24 个镜像）。
   - 缓冲区结构与 SM101 完全同构，只差镜像尺寸：
     `0x20 工具头 + 镜像 + 0xFE0 尾部`；SM100=640K(0xA0000)、SM101=1024K(0x100000)。
     头部字段 `00 10 0a 00`=0xA1000(659456)、`00 00 0b 00`=0xB0000(结束地址)。
   - 用 `tools/digi/verify_640k.py` 逐字节比对：
     **S-record `[0x10000:0xB0000]`（减基址 0x10000 展开成 640K）在 dump 的 `0x20`
     起 655360/655360 完全一致，0 差异**；两个 dump 结果相同；自动遍历 13 个本地
     主程序 `.hex`，只有本次加载的 `SM100+_STD_Mv203.hex` 达到 100%，
     其余全部只有 23~26%，排除巧合。报告 `tools/digi/verify_640k_report.md`。
   - 代码落地：`DigiHeyCodec.SM100_IMAGE_SIZE/SM100_BASE`、`hexToSm100Image()`；
     `DigiFtpFlasher` 移除 640K 守卫，SM100 主程序改发 640K 镜像。
     **SM100 的 BOOT** 地址是 `0x0..0xE4C8`（另一套布局）、未 dump 验证，
     仍逐文件跳过并提示用原厂工具（不阻断同包其它文件），避免变砖。

   **扫不到秤时**：升级模式秤的 IP 仍在同一 `10.10.10.x` 段（原厂 exe 亦用此前缀），
   与型号无关。刷完秤会自动重启退出升级模式，`1321` 随即关闭；此时 ARP 表里仍能看到
   秤的 MAC。页面顶部现提供「扫描 / 更换目录 / 打开目录」按钮与**手动指定 IP**
   输入框（多端口探测后加入列表并选中），并显示 ARP 同网段设备作为排查线索。

   **刷写反馈修复（2026-12-03 现场反馈）**：之前 `flashDigiFirmware` 虽是 `suspend`
   却在界面线程同步阻塞，进度条一直停在 0、刷完瞬间隐藏，成功提示又只是下方小字，
   用户看不到。现在刷写切到 `Dispatchers.IO`，进度节流刷新并带「发送中 / 已写入」阶段；
   页面顶部新增**常驻结果横幅**（成功绿色 / 失败红色 + 最终进度），刷完不消失，
   整包与单文件刷写统一显示。

   > 升级模式下 `10.10.10.x` 的 IP 需要扫描才能确定。页面「秤更新软件」会扫
   > `10.10.10.1~254`，用 **1321 端口 + 220 问候语**判定，比原厂工具的
   > `ping 10.10.10.x` 更可靠（ICMP 常被过滤）。

   ### 固件下发抓包怎么操作

   秤停在 `001 SCALE READY UPDATE` 后，按推荐程度选一条：

   **① 网络层 pktmon（最直接，需管理员）** —— 能抓到 `STOR` 命令原文与数据长度。
   以管理员身份打开 PowerShell / CMD：

   ```bat
   pktmon filter remove
   pktmon filter add -p 1321
   pktmon start --etw -m real-time
   ```

   此时在原厂工具里 `File → Load → Flash → Program → Run`，屏幕会实时打出
   TCP 1321 的明文控制命令；跑完 `Ctrl+C`，再 `pktmon stop`。
   留档用 `pktmon start --etw -m real-time > stor.txt`。

   **② 工具内存抓包（无需管理员）** —— `tools/digi/watch_stor.py`。
   **必须在点 Program 之前启动**（工具加载文件后才分配的发送缓冲区，晚启动会漏掉）：

   ```bash
   python tools/digi/watch_stor.py 300
   ```

   然后 `File → Load → Flash → Program → Run`。结果写在
   `tools/digi/stor_capture.log`，命中 1MB 镜像自动落盘 `img_*.bin`。
   脚本每轮重新枚举内存区、同时匹配 ASCII/UTF-16，PID 用进程快照 API 枚举
   （**不能用 `tasklist`**：本项目 Bash 沙箱里它返回 0 行，会导致一直等不到工具）。

   **③ 软件内「抓包调试」页** —— 不抓原厂工具的包，而是用「手动发包」
   逐条重放 FTP 会话（`USER ste` / `PASS digiscale` / `TYPE I` / `PORT ...` /
   `STOR <sm101>main/program5.hex`），请求与应答都入帧、可导出 JSONL，
   适合离线复现和把现场数据发给同事。

   > 2026-12-03 就是用 ② 在工具仍开着的进程（pid 3300）里做一次性只读扫描，抓到
   > 真实 `STOR <sm101>main/program5.hex`、两条 `PORT` 命令与 2 个 1,052,672 B 的
   > Fast Format 镜像，据此把上面的候选名、PORT 模式与 `.hey → 1024K` 转换落地。
   > 抓包只读内存，不改原厂进程、不向秤写任何数据。

固件包目录可在设置页「寺冈固件包目录」覆盖，留空则自动探测
`%ProgramFiles(x86)%\MiniProgrammer\升级文件` 与各盘符同路径。

### 托利多 METTLER 网络刷机（UDP 5001，2026-12-05 真机跑通）

原厂「电子秤网络刷新程序」(`UDPFlashCHS.exe`) 走 **UDP 5001**，纯请求-应答：

```
请求：[seq 2 字节小端][1024 字节数据]     UDP 负载 1026 / IP 总长 1054
应答：[06][seq 2 字节小端]                固定 3 字节，纯回显无状态码
帧数：ceil(文件大小 / 1024)              2,016,256 B → 1969 帧
帧数据：seq n → file[n*1024 .. +1024]    整片 1KB 块，不是稀疏格式
```

实测（`192.168.0.66`，`3610E+\F72206396S`）：**1969 帧 / 90.7 秒 / 46.1 ms 每帧**，
与原厂 91.7 秒持平；中间有 33 帧等应答超时被自动重发，最终仍完整写入。

**三条必须遵守的约束**（都踩过坑）：

1. **帧长必须 1026 字节**。曾因 `pktmon` 抓包 snaplen 截断，把负载误判成 84 字节发出去，
   秤直接 `stack overflow`（屏幕报错、服务停摆，必须断电恢复）。
   → 抓包统计一律看 IP `total length` 与 UDP `length` 字段，别数抓到的字节。
2. **绝不能向 5001 发短包/空包**。IP 范围检测曾对 5001 盲发 1 字节 `0x00`，同样把固件
   打成 `stack overflow`。现在 `DigiUpgradeDiscovery.UDP_PROBE_PORTS` 保持为空，
   并有单测锁死。
3. **必须串行（窗口 1）**。试过 2 帧在途，秤在第 35 帧就停止应答——它要写完当前 1KB
   块才接收下一帧。数据帧首超 400ms、重发按 400→4000ms 阶梯退避（详见下一段）。

**超时与停顿（2026-12-07 bCom 复盘）**：`pktmon` 对 3.5MB 固件（`常用72203777_bCom230_dotmatrix.dat`，
3467 块）的抓包显示，原厂会话在 seq 49、2674 各**整段停顿 7.87 / 7.89 秒**（秤在做 Flash 擦除），
它只是等 7.9 秒后重发一次即恢复。我们原来固定 250ms×12（≈3s）撑不过这种停顿，会在 40% 处整场放弃。
现在改成分级退避 `400 / 800 / 1600 / 3200 / 4000 / 4000 / 4000`（约 18 秒/s 块），并且
- 首次超时取 400ms：刷满 **64KB** 时秤擦下一页要 ~262ms，250ms 会卡在临界值、每个边界都白重发一帧；
- 重发过的块会多出迟到应答，bCom 的 1 字节 `06` 分不清序号，必须 `drainStaleAcks` 清掉，
  否则会被当成下一块的应答，整条流错位。

### 托利多 bPlus 下位机刷机（ARTS / XML over TCP 3001，2026-12-08 真机跑通）

bPlus **不走** UDP 5001，而是 ARTS 协议：一条 `SystemTransaction ActionCode="Write"` 里塞整片
`<Firmware>`（S-record 文本，`.mot` 原样，CRLF→LF + XML 转义），秤边收边写 Flash，收完回
`<Message><ARTSCommonHeader MessageType="Response"/></Message>`。

```
请求：<Message><ARTSCommonHeader MessageType="Request"/>
        <SystemTransaction ActionCode="Write"><Firmware>
          $Firmware for LPSOne 30232593F, version "AP1.3.2 …"
          S315…（2 万多行 S-record）
          S705800000007A
        </Firmware></SystemTransaction></Message>

应答：<Message><ARTSCommonHeader MessageType="Response"/></Message>
```

**界面上是独立页签**：侧栏「固件」→ 品牌页签 **「bPlus 下位机」**（Ethernet · ARTS 3001），
和托利多 bCom/RL00 的批量页（UDP 5001）分开，避免现场混用。页面自带 IP 段生成 / 单台增加 /
读版本（当前固件 + 镜像版本）/ 逐台串行刷写 / 逐行进度，列表与固件包路径都持久化。

**与原厂一样直接选 zip 整包**，并按原厂顺序完成整套写事务（每条一个 TCP 连接）：

```
1 写 C:/CONFIG/DEFAULT.INI      （zip 的 C/CONFIG/DEFAULT.INI，base64）
2 写 C:/CONFIG/OPTIONS.INI      （同上）
3 写固件                        （Firmware/ 下 .mot，约 65s）
4 写 C:/CONFIG/COUNTRY/CN.INI    （按秤当前 CountryCode 从 CO COUNTRY/ 里挑）
5 改 Platform.ImageVersion      （zip 的 .Config/ImageVersion，如 bPlus_CN_SEG_190218）
```

字体/标签/位图不下发（原厂抓包里也没写）。单独给一个 `.mot` 时只写固件（第 3 条）。

实测（`192.168.0.233`，原厂 `bplus通用1.3.zip` → `Firmware/CaesarAppR38173.mot`，5,788,646 B）：
**约 65 秒/台**，期间只回 TCP ACK（无应用层分块应答）；刷完 `ModuleInformation` 从
`30232593K| AP1.0.0 … [44336]` 变为 `30232593F| AP1.3.2 … [38173]`，`ActivePartition` 0→1。

**不需要「进入刷机模式」**。软件里按**文件内容**自动分流：首行 `$Firmware for` → ARTS 3001 整片写；
二进制 `.dat` → UDP 5001 分块。刷完自动回读模块信息确认新版本（9s 后重试 4 次），
界面显示 `成功(xx.xs)`，版本进「在线状态」列。bPlus 行的「进入刷机模式」按钮自动禁用。

⚠ 抓包统计陷阱：`pktmon` 会把**同一个 UDP 包重复记 6 次**（IP ID、校验和一致，时间戳差 <1µs）。
统计块数必须按唯一 seq 去重，否则 3467 块会被数成 20814 包。

**远程进刷机模式（TCP 3001，18 字节命令）**：命令**按机型区分**，秤只认自己那条（2026-12-07 逐台抓包）：

```
… e5 03 20 08 … 86 36   bCom230 点阵   → 以太网更新模式（tld2.pcap）
… e5 03 80 07 … 02 e7   bCom 数字版    → 以太网更新模式（tld3.pcap）
… e5 03 c0 03 … e1 f1   RL00 3610E+    → RS232 串口更新模式（mode.pcap）
```

末 2 字节是私有校验（不是常见 CRC16，CCITT/XMODEM/MODBUS/ARC/X25 都对不上），只能整条照抄。
界面上「进入刷机模式」弹出**点阵版 / 数字版 / 串口**三个按钮，由操作员按秤的显示屏类型选：
只发对应那一条命令，3 秒后自动开始刷该行。**不做自动挨个试**——发错版本只会让秤重启、
不会进刷机模式，反而把一次机会浪费掉（2026-12-07 现场实测）。

2026-12-07 bCom230（`192.168.0.223`）真机结果：3467 块 / **77.1 秒**跑完（原厂 86.3 秒），
全程仅 1 次重发（seq 49 处秤停 5.3 秒，退避策略接住），刷完 3001 恢复应答。

刷写前请确认本机没有 `UDPFlashCHS.exe` 与 `MTScaleKey.exe`
（`C://Program Files (x86)\ScaleKey`），两者都会绑定本机 UDP 5001 抢走会话。

**批量列表页**（侧栏「固件」→ 托利多）按原厂 `UDPFlashCHS` 的列表形态实现，并做了四处增强：

- 「默认刷新程序文件名」带**历史下拉**（`▾`）：最近用过的固件路径按新旧排序，选中即回填，
  可一键清空；历史存 `ScaleConfig.mettlerFirmwareHistory`（换行分隔，最多 12 条）。
- 每行「称内程序」可**单独选文件**（行内 `…`）：该行的文件优先于默认文件，可一页里给
  不同型号（bCom / 3610E+）刷不同包；行内为空则回落到默认文件。
- 「在线状态」后面带**进入刷机模式**按钮：调用 TCP 3001 的 18 字节命令让秤重启进更新模式，
  默认走**以太网通道**（`… 20 08 …`，重启后直接可刷、不用按键），成功后**停 3 秒自动接着刷这一行**；
  另备串口通道，网络刷写用不到。
- 进度列按原厂样式：百分比**画在进度条中间**，满进度转绿；「刷新状态」成功时带耗时（`成功(77.1s)`）。

列表（IP/端口/每行文件/勾选）与工具条输入都写入 `config` 表，重启后保留。

#### 寺冈 SM100 主程序必须是 640K（2026-12-07）

`STE16_STD_Mv271(SM100_SM110_SM80CS).hey` 这类厂商包，文件名以 **`STE16`** 开头（也常含 `SM100`），
是 100 系列主程序。SM100 的 Fast Format 缓冲区只有 **640K**，若按 `.hey` 的默认 1024K 展开，
会发到 704KB 左右被秤 `Connection reset by peer`。

判定顺序：机型 `SM100`，或**文件名以 `STE16` 开头 / 含 `SM100`** → 主程序走
`DigiHeyCodec.heyToSm100Image()`（`.hey` 解码后用基址 `0x10000` 展开成 655,360 B）；
地址越过 `0xB0000` 直接判失败，绝不悄悄写进 1024K 缓冲。

#### 寺冈 SM100「64K 设置区」刷写（`.txb`，2026-12-09 抓包确认）

现场 `C://temp//digi//set.pcap`（10.10.10.241，pktmon 默认只抓包头）确认流程与主程序一致，
只是目标文件不同：

```
控制口 1021：USER/PASS/TYPE/PORT/STOR sm100const.txb
数据口 1020：1024 字节块 × 64 ≈ 64KB，只发数据区（跳过 .txb 的 128 字节地址头）
```

`SM100const_CN_v216.txb` = 128 B 头 + **65,536 B**：头里 `0x20`=起始 `0x001F0000`、
`0x28`=长度 `0x00010000`，与 `DigiFtpFlasher.readAddrHeader` 的解析完全一致；
`FirmwareFileKind.SETTING` 的目标名 `sm100const.txb` 也与抓包 `STOR sm1…` 对得上。

#### PORT 主动模式的两个坑（2026-12-09 现场 `set.pcap`）

同一台秤（10.10.10.241）先由原厂刷成功、紧接着我们用软件刷失败，抓包对比出两个独立问题：

1. **PORT 应答会被当成 STOR 的应答读掉**。原厂那次秤对 `PORT` 一声不响，8ms 后直接回
   `150`；但这台秤对我们的 `PORT` 回了 19 字节 `200 Command okay.`。旧代码发完 `PORT`
   就发 `STOR` 并只读一行，读到的其实是 PORT 的 200 → 白等 15s 超时。
   现在 `PORT` 后先用 **400ms 短超时**消费应答（有就吃掉，没有就按原厂行为继续），
   再隔 15ms 发 `STOR`（原厂实测 8~18ms）。
2. **数据端口必须紧邻控制端口，且 `p1 ≤ 249`**。原厂 `控制 63738 → 数据 63740`，
   我们历史两次成功是 `53209→53210`、`62562→62563`；这次用的随机端口落到 `p1=251`，
   秤收下 `PORT` 后**连 STOR 都不 ACK**（控制通道连同 TCP 栈停摆，只能断电恢复）。
   旧实现用 `ServerSocket(0)` 重试到 ≤ 64511，但 Windows 临时端口是**顺序分配**的，
   指针爬到 64xxx 后重试几十次也回不到低段 —— 现在优先 `ctrlPort+1..+8`，兜底在
   49152..63999 里主动挑端口。

3. **命令行尾必须是单字节 `\n`，设置文件名必须原样**（2026-12-09 第二次抓包 `set1.pcap`）。
   原厂 `PORT` 25/26 字节、`STOR` 28 字节，只有「`\n` + 22 字符本地文件名
   `SM100const_CN_v216.txb`」能同时对上；我们发 `\r\n` + `sm100const.txb`（21 字节），
   秤把 `\r` 留在名字里 → **屏显 `EB01 ERROR LOAD FILE`**、也不回连数据端口。
   现在 SM100 用 `\n`，设置文件按本地文件名下发（字库/位图仍用带地址段的名字，
   SM101 仍用 `sm101font.bin` 这类固定名）。

另：失败信息过去只回 `failed=0`，现在会带「第 N 轮 / PORT:xxxxx / STOR 目标名 / 秤端应答」，
日志也打全量 perFile 明细。

界面：固件页 → 寺冈 → 第 2 步顶部 **「选择单个文件…」**，选 `.txb` 即弹确认直接刷
（`.bin` 字库 / `.bap` 位图 / `.hey`、`.hex` 主程序同一条路径），不必把整包都放进来。

### DIGI 寺冈 / 托利多 / 顶尖

- DIGI：8442 族 `TWS.exe RDR 25` 在线探测、`SMScale.dll` CSV 下发；b 族 `SMScaleAPI.dll`
  （端口 = 2000 + IP 尾段，写成功码 0x06）；ETP 族仅 FTP（admin/admin）回收 `plu0uall.csv`。
  **b 族在线判定走纯 Kotlin TCP 端口探测（2055）**，不再调用 `Mode.PROBE`——后者会经
  32 位 DLL 读第 1 条商品，在 SM-110N 上稳定触发 `0xC0000005` native 崩溃
  （2026-12-01 长时复核：7h 内 343 次探测 0 次成功，界面假在线）。下发/回收/删除/清空/
  校时才用 32 位桥接；网段自动发现的 b 族判定同样改用 TCP 探测。
- 托利多：**无服务直连模式**。`MTScaleKey.config` 中 `<ServerUsed>false</ServerUsed>` 时，
  `MTScaleAPI.dll` 在自己的 32 位进程里直接连秤 3001 端口，**不需要** `MTScaleKey.exe`
  （requireAdministrator 的常驻服务），也无需管理员权限。前提是整套依赖 DLL 齐全
  （`MTScalebCom/MTScalebTwin/MTScaleRL00/CheckOnline/DeviceExplore/TransferData/TransferEth` …），
  缺任一只会回 `ServiceError / ConnectServer Error`（早期误判为"必须装中间件"）。
  **在线判定分快慢两条路径**：心跳只走纯 Kotlin ARTS/端口探测（毫秒级，`ARTS` / `ARTS-TCP`），
  绝不调用 20s 超时的 DLL `CheckOnline`——否则必然撞上心跳 8s 上限，出现"结果算出来了
  但协程已取消"的假离线。只有用户手动扫描才经 `DeepStatusProbe.probeDeep()` 做完整
  `DLL(CheckOnline)` 深度探测，用于确认无服务直连主通道是否恢复。所有状态都带
  `channel` 标注，在设备详情面板可见；下发/回收/删除/清空/校时/读时间均已在
  .233(bCom) / .231 / .66 真机验证。
  **覆盖已有 PLU 必须用「同一 Task 内 Item Delete + Item Update（ClearData=false）」**：
  `ClearData=true` 的语义是「下发前清空秤内该命令字的**全部**数据」，会清掉整张 PLU 表；
  而单独 `Update` 不会覆盖已存在记录。删不存在的 PLU 不会报错，所以 Delete 可以无条件带上。
- 托利多流水：秤端**主动推送**（ARTS XML，PC 侧端口可配；现场实测走 **UDP 2305**）。
  2026-12-01 现场抓包（`tools/trade_push_capture.py`，25 分钟共 99 帧）确认：秤端每 10~30 秒
  向本机 UDP 2305 推送 594 字节的
  `<Message><ARTSCommonHeader MessageType="Publish"/><NetworkExploration ActionCode="Publish">…`
  ——即**设备发布帧**（含 MAC/型号/序列号/秤号/IP/秤端时间）；**当前未出现交易明细帧**，
  需在秤端开启「保存流水并主动上传」后做一笔交易才会推送。
  无服务直连 DLL 不含 ReceiveTrade 组件，因此新增**自研推送接收器**：
  - **TCP + UDP 双栈**同端口监听（旧实现只监听 TCP，实测一帧都收不到）；
  - 设备发布帧结构化落 `arts_device_publish`（每台只留最新一条），运维中心「已发现托利多秤」可见；
  - 交易明细帧按接口文档 `Details` 字段（FlowNo/TicketNo/TradeTime/PluNo/PluName/
    Weight/UnitPrice/TotalPrice/OperatorNo…）解析后增量写入本地流水库；
  - 无法识别的二进制帧以十六进制留档到 `trade_push_raw`（最多 500 帧，含 proto/frame_type）。
  解析器为可插拔接口（默认 `CompositeTradePushParser`），替换不影响接收循环。
  GUI「读流水」按钮仍会提示服务模式的三步配置。
- 顶尖：`AclasSDK GetDevicesInfo` 设备探测（设备名即型号）+ `Sync_ExecTaskA` 上下行。
- 佰伦斯 / 佰仕特 BLS（TLB150A，2026-12-01 真机标定 @192.168.0.75）：
  - **传输 UDP 5002**（TCP 5002 不开放；官方 SDK bind 本机 `0.0.0.0:5002` 后向秤 IP:5002 发帧等应答，
    收银软件文档所说「佰伦斯无端口」指无需在软件里填端口，端口由 SDK 硬编码）。
    该秤同时开放 25/110/143/3001/4001，其中 **4001 会被大华端口指纹误命中**，因此
    `ScaleAutoDetector` 把 BLS 握手探测排在大华之前。
  - **在线探测**：纯 Kotlin 发 275B 开场控制帧
    `03 00 00 00 00 00 0A 90 A1 00 00 00 00 01 02 3E 04 00 10 01` + 0 填充 + CRC16(7118)，
    秤回 19B `03 … 0A 90 A1 … 3B 04 00 10` 判在线。只读、毫秒级、不依赖工具，可进心跳。
  - **PLU 下发**：BLS 531B 数据帧（货号/品名/单价/条码编号/保质期/标签号/皮重 + CRC16）
    的完整 ACK 握手未公开，因此走官方 `MUABLS.exe` SDK 桥接：生成 `BLSConfig.ini`、
    ANSI(GBK) 的 `BLSPLUFile/PLUData.txt`（10 列 TAB 分隔）与 `hk.txt`，运行 SDK 并读回
    `[RESULT]`（0 成功）。工具由 `ToolsDeployer` 释放到 `<dataDir>/tools/bailunsi/`。
  - **回收那几项：SDK 补不上，但官方另有 COM 组件**（2026-12-01 专项核查）。
    SDK `MUABLS.exe` 的定位就是「下载 PLU 数据到佰伦斯标签秤」（官方说明书首句），
    只有 `DownloadPlu` / `ScaleToClientHotkey`，不含任何读取路径，所以回收/清空/校时/
    流水/标签在 SDK 层面无从补。
    官方上位机（PLS30E）另带 Delphi 写的 **`blcDevice.dll`（32 位 COM）**，类型库
    `{DDE16172-DDAF-489B-8006-26665FFBB767}` 暴露了完整接口：`ITInterfaceBase`
    （`Read`/`Write`/`Clear`/`Add`/`First`/`Next`/`Count`/`CheckStatus`/`Ping`/`Abort`/
    **`SyncDateTime`**）、`ITPLU`、`ITReceipt`（小票格式）、`ITDanRe`（单笔）、`ITDayRe`
    （日）、`ITHourRe`/`ITWeekRe`/`ITMonthRe`/`ITBuRe`/`ITZuRe`/`ITTotalRe`、
    `ITXcLabel`（标签）、`ITTaretable`、`ITHotKey`、`ITDepartment`。即**协议层本身支持
    回收、流水、校时、标签**——上位机的「上载商品资料」「上载报表」走的就是这套接口。
    但**实测无法在独立宿主进程中可靠驱动**（探针：`BlsComProbeRealMachineIT` +
    `tools/bailunsi/probe/com_probe*.ps1`）：32 位 PowerShell 能
    `New-Object -ComObject blcDevice.TPLU`，PLU 字段（name1/price）可读写、
    `TDayRe.Clear()` 可调用；而连接类属性 `Host/Port/Mode/TimeOut` 仅在 `AddDevice(ip)`
    之后偶发可写，多数抛 `E_UNEXPECTED (0x8000FFFF)`，且对象状态在两次调用间不一致
    （同一序列 `MacId` 一次返回 IP、一次返回空），`CheckStatus`/`Ping`/`Read` 恒 False。
    判断是该组件依赖上位机进程内的全局初始化状态，故驱动仍按「不支持」处理；
    需要回收时用官方上位机 PLUManager（同一台机器已安装）。
  - 官方 SDK 只做下发，**回收 PLU / 校时 / 读时间 / 流水 / 标签 / 删除 / 清空均不支持**，
    驱动 `supportsUpload=false` 并明确报错，避免把「0 条」误读成秤上没数据。
  - 抓帧原始数据与 SDK 包见 `tools/bailunsi/`（本地假秤代理抓包，现场秤只读、零写入）。

## 已知限制与待办

- 容大：PLU 删除/清空、标签格式下发/回收的帧类型未标定；时间同步/下发/回收已实现。
- 凯士：删除 PLU（`Make4DeleteOne`）未接入；流水回收未接入。
- DIGI：b 族流水已接入（`ReadReceiptDetail` 读 0x51 明细，366 字节紧凑结构解析，
  逐条 `DelReceiptDetail` 清空）；现场 SM-110N 当前无交易记录，待有真实流水后复核金额/时间/品名。
  8442 族走 TWS.exe 工具链；b 族走 SMScaleAPI.dll；ETP 族（SM-120）仅 FTP 回收。
  b 族只能写入秤端 **已分配的 PLU 槽位**：新货号超出文件记录数时 ACK 后不落秤，驱动会回读校验并提示
  「在秤端系统设置中增大 PLU 文件记录数」（真机 SM-110N 当前仅 3 个槽位）。
  **回读桥接 native 崩溃已容错**（2026-12-01）：32 位 `SMScaleAPI.dll` 读完秤端最后一个有效
  槽位后再调 `RDPluFAsLabel` 会 `0xC0000005`；UP 脚本逐条 `Flush()`，桥接把崩溃前已落盘的完整
  LabelPLU 结构转成 `up-partial` 部分结果，下发按实际落秤条数统计（现场 8 条实为 4 条落秤），
  不再把整次回读当空列表而全部误报「成功 0 / 失败 8」。
- 大华：型号口径待确认（TMA_07 版协议）；流水折前金额（角粒度）与未确认字段未映射。
- 友声：全部功能（探测/下发/回收/删除/流水/校时）已真机通过，原生协议实现。
  大批量下发回读改为一次 `readPlu(0)` 全量比对（≥24 条），把 N 次往返压成 1 次；
  **不做同一 socket 内的并发请求**——TXT 协议是严格请求-应答，并发会串包。
- 辉宏：协议帧基于行业通用设计，待实体秤抓包校准。
- 佰伦斯：官方 SDK 下发的**真机端到端验收**待现场授权（会向 192.168.0.75 写入 1 条 PLU，
  见 `BailunsiDeployRealMachineIT`，默认排除且需二次开关）；BLS 数据帧的私有 ACK 未公开，
  故未实现原生收发；SDK 运行时独占本机 UDP 5002，同一时刻仅允许一个下发会话（驱动已串行化）。
  回收/清空/校时/流水/标签：协议层有（`blcDevice.dll` COM，见上），但该组件需上位机进程内
  的初始化状态，独立进程驱动实测不稳定；**要落地只剩两条路**——向厂商索取 COM 初始化说明
  或 BLS 指令集文档，或由现场用官方 PLUManager 人工回收。
- 托利多流水推送：已在现场抓到真实 ARTS 设备发布帧（UDP 2305，bComS/bPlus 各 594 字节），
  据此实现专用解析器与 TCP+UDP 双栈接收器；**交易明细帧尚未抓到**——需在秤端开启
  「保存流水并主动上传」后做一笔交易，用 `tools/trade_push_capture.py` 补抓。
  若真实交易帧字段与 `Details` 别名有出入，只需在 `MettlerArtsPushParser` 补别名，
  接收/落库链路无需改动。
- 工具链部署：`ToolsDeployer` 按 **SHA-256 内容哈希**判断是否需要释放（此前按文件长度，
  不同版本 DLL 可能同样大小，混用曾导致 `0x8007007F`）；`MTScaleKey.config` 例外，只在
  缺失或明显损坏时恢复，不覆盖运行时改动。
- 心跳：单台探测 8s 超时截断（慢秤不会拖住整轮 `coroutineScope`），已离线设备 30s 退避；
  **超时/异常也算一次真实失败**，连续失败达阈值即判离线（此前超时只保留旧状态，会形成
  "从未探测成功却一直显示在线"的假在线）；设备详情显示最近一次在线判定通道与说明，
  便于区分"真的探到秤"与"降级兜底"。下发任务统一登记到 AppState，可在下发任务页「停止当前下发」。
- 打包任务依赖 GitHub 下载 Wix，网络受限环境建议以 jar 替换方式部署
  （替换安装目录同名 jar 即可，cfg classpath 不变）。

### 便携版 jar 替换部署（务必先关闭 GUI）

用 `tools/deploy_portable.sh` 一键完成：把项目各模块 `build/libs/*.jar` 替换到
`D:\Program Files\ScalePlex\app` 下 cfg 引用的同名 jar，自动备份旧 jar 到
`_backup_<时间戳>/app/`，并校验 zip CRC 与关键类是否齐全。

```bash
./gradlew jar
bash tools/deploy_portable.sh                 # 默认目标 D:/Program Files/ScalePlex
bash tools/deploy_portable.sh "D:/other"     # 指定便携版根目录
```

**必须先完全关闭 ScalePlex（含托盘）再部署。** 2026-12-03 曾在 GUI 运行期间原地覆盖
`app-*.jar`，JVM 缓存的 zip 索引与新文件错位，随后切到「设置」页抛
`NoClassDefFoundError: com/scaleplex/app/ui/SettingsPanelKt`（冷启动不复现，
jar 本身完整）。脚本会用 Windows 进程快照强制检查，有进程时直接拒绝部署。
注意 Bash 沙箱里 `tasklist` 会返回 0 行，所以检测走 `CreateToolhelp32Snapshot`
纯 API，**不要改回 `tasklist`**。部署后重新启动软件生效。

## 许可证

见 [LICENSE](LICENSE)。
