# ScalePlex · Tauri v2 + Rust 重写版

本目录是 ScalePlex 的 **Tauri v2 + Rust** 重写工程（与仓库根目录的 Kotlin / Compose Desktop 旧版并存，
可共用同一份 `scaleplex.db`）。

## 结构

```
tauri/
├── Cargo.toml                     # Cargo workspace
├── crates/
│   ├── scaleplex-core/            # 领域模型（品牌/设备/PLU/流水/批量结果）
│   ├── scaleplex-db/              # SQLite（rusqlite bundled）+ Schema V1→V8 迁移 + DAO
│   ├── scaleplex-drivers/         # 驱动 trait + 品牌实现
│   └── scaleplex-service/         # 业务层（设备/PLU/下发/回收/流水/校时/审计）
├── src-tauri/                     # Tauri v2 壳 + 命令层（invoke）
└── src/                           # React 18 + TypeScript + Vite 前端
```

## 当前进度（阶段 1）

| 层 | 状态 |
|---|---|
| core 模型 | ✅ 品牌/设备/PLU/流水/批量结果（serde camelCase，品牌 id 与旧库一致） |
| db | ✅ Schema 迁移到 v8（与原表结构一致，可读旧库）+ 设备/PLU/配置/日志/流水/快照 DAO |
| drivers | ✅ 驱动 trait + **大华 DAHUA（TMA_07）** + **托利多 METTLER_TOLEDO（MTScaleAPI.dll 无服务直连桥接）**；其余品牌按阶段移植 |
| service | ✅ 设备 CRUD、PLU CRUD、在线检测、批量下发（下发后顺带校时 + 审计）、PLU 回收、流水回收（整批替换）、校时 |
| Tauri 命令 | ✅ `list_devices / save_device / delete_device / check_device / list_plus / save_plu / delete_plu / download_plus / upload_plu / sync_time / read_trades / list_trades / list_logs / list_snapshots / save_snapshot` |
| 前端 | ✅ 设备管理 / 商品资料 / 交易流水 / 审计日志 四页（React + Vite） |

**托利多细节**：内置官方工具链（`src-tauri/resources/tools/mettler/`，24 个文件约 12 MB）启动时释放到
`<data_dir>/tools/mettler`；任务经 32 位系统自带的 32 位 shell 通过 P/Invoke 调
`MTScaleAPI.dll ExecuteTaskInFileW`，XML（Task/Devices/Commands/Data）与 Kotlin 版同构；
支持在线检测（3001 ARTS/端口探测）、商品下发（Delete+Update[+Preset]，**下发后回读校验**）、
回收（ReadAll → 分块 Read 回退）、校时。每次执行前自动确保 `MTScaleKey.config` 的
`<GeneralSettings><ServerUsed>false</ServerUsed>`。流水回收不支持（需 MTScaleKey 服务 ReceiveTrade → TCP 2305）。

**尚未迁移（后续阶段）**：其余品牌驱动（寺冈、佰伦斯、容大、友声、CAS、顶尖等——
其中 DLL 桥接类沿用「32 位 PowerShell 调 32 位 DLL」的方案）、固件刷写页（UDP 5001 / ARTS 3001 / FTP）、
标签模板、抓包调试面板、快照回滚 UI、Excel 导入导出等。未迁移的品牌在设备表中会显示「未迁移」，
操作按钮禁用并给出明确提示。

## 开发运行

```bash
cd tauri
npm install
npm run tauri dev        # 开发（Vite + Tauri 窗口）
npm run tauri build      # 打包（NSIS）
cargo test -p scaleplex-core -p scaleplex-db -p scaleplex-drivers
```

数据目录（Windows）：`%APPDATA%\com.scaleplex.desktop\scaleplex.db`
（旧版 Kotlin 的数据在 `D:\Program Files\ScalePlex\data\scaleplex.db`，需要时可复制过来）。

## 需求环境

- Rust stable（MSVC 工具链）+ VS Build Tools 2022
- Node 20+
- WebView2 Runtime（Win10/11 自带）
