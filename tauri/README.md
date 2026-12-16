# ScalePlex · Tauri v2 + Rust 重写版

本目录是 ScalePlex 的 **Tauri v2 + Rust** 重写工程（与仓库根目录的 Kotlin / Compose Desktop 旧版并存，
可共用同一份 `scaleplex.db`）。

## 结构

```
tauri/
├── Cargo.toml                     # Cargo workspace
├── crates/
│   ├── scaleplex-core/            # 领域模型（品牌/设备/PLU/流水/批量结果/标签模板）
│   ├── scaleplex-db/              # SQLite（rusqlite bundled）+ Schema V1→V8 迁移 + DAO
│   ├── scaleplex-drivers/         # 驱动 trait + 9 个品牌驱动 + 三类固件刷写 + 工具链释放
│   └── scaleplex-service/         # 业务层（设备/PLU/下发/回收/流水/校时/审计/固件/抓包/识别）
├── src-tauri/                     # Tauri v2 壳 + 命令层（invoke）+ 各品牌官方工具链资源
└── src/                           # React 18 + TypeScript + Vite 前端（7 个页面）
```

## 功能完成度

| 模块 | 状态 |
|---|---|
| 驱动（`scaleplex-drivers`） | ✅ **9 个品牌全部迁移**：DAHUA、METTLER_TOLEDO（MTScaleAPI.dll 桥接）、YOUSHENG（原生 TXT）、HIHONG（UDP）、RONGTA（UDP 5001）、BAILUNSI（UDP 5002 + MUABLS.exe）、DINGTOP（AclasSDK.dll 桥接）、CAS（CL-Works 桥接 + TCP 20304）、DIGI（8442 TWS / ETP FTP / b 族 SMScaleAPI.dll） |
| 固件刷写 | ✅ 托利多 **UDP 5001**（bCom / RL00，超时阶梯 400ms→4s）、托利多 **bPlus ARTS 3001**（zip 整包：配置→固件→国家配置→镜像版本）、寺冈 **升级模式 FTP**（SM100=1021 / 其余=1321，PORT 主动模式、`.hey/.hex`→Fast Format 镜像、固件包扫描） |
| 服务层 | ✅ 设备/PLU CRUD、批量下发（顺带校时）、PLU 回收、流水整批替换、校时、审计、快照保存/恢复、CSV 导入导出、固件刷写（进度回调）、自动识别品牌、网段扫描、抓包（UDP 监听 / TCP 中继） |
| 工具链 | ✅ `resources/tools/{mettler,digi,aclas,cas,rongta,bailunsi}` 启动时释放到 `<data_dir>/tools/<brand>`；每次托利多任务前自动修补 `MTScaleKey.config` 的 `GeneralSettings/ServerUsed=false` |
| 前端页面 | ✅ 设备管理（含自动识别/网段扫描）、商品资料（含 CSV 导入导出/快照恢复）、交易流水、固件刷写、标签模板（设计器+预览）、抓包调试、审计日志 |
| 待补 | ⏳ 托利多推送接收器（TCP/UDP 2305）、标签模板下发到秤、流水推送留档等高级运维项 |

**真机验证要点**

- 托利多：无服务直连（`ServerUsed=false`），bCom 1 字节 ACK / RL00 带序号 ACK 都兼容；bPlus 整包 5 条事务；
- 寺冈：SM100 设置文件按本地文件名下发（`SM100const_CN_v216.txb`），数据 1024B/段，写完 `shutdownOutput` 再等 226；`PORT` 数据口优先 `控制口+1..+8` 且 `p1 ≤ 249`；
- 友声/大华/凯士/容大/佰伦斯等保持与 Kotlin 版逐字节一致（含回读校验、校验和、BCD/GBK 细节）。

## 开发运行

```bash
cd tauri
npm install
npm run tauri dev        # 开发（Vite + Tauri 窗口）
npm run tauri build      # 打包（NSIS）
cargo test --workspace   # Rust 测试（core/db/drivers/service，共 114+ 条）
```

> ⚠ 本机 E 盘空间紧张时，构建请指定：`CARGO_TARGET_DIR=C:\cargo-target-sp`（或其它大空间磁盘）。

数据目录（Windows）：`%LOCALAPPDATA%\ScalePlex\scaleplex.db`（旧版 Kotlin 数据可复制到此）。

## 需求环境

- Rust stable（MSVC 工具链）+ VS Build Tools 2022
- Node 20+
- WebView2 Runtime（Win10/11 自带）

## 版本记录

- 阶段 1：core/db/大华驱动/4 页面；
- 阶段 2：托利多 MTScaleAPI 桥接；
- 阶段 3：友声、辉宏、容大、佰伦斯、顶尖、凯士、寺冈全部驱动；
- 阶段 4：固件刷写（托利多 UDP/bPlus、寺冈 FTP）+ 前端固件页 + 进度事件；
- 阶段 5：快照恢复、CSV 导入导出、自动识别/网段扫描、抓包调试页、标签模板设计器。
