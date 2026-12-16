//! 寺冈 DIGI 驱动（SM 系列，三种机型族）：PLU 下发/回收/删除、流水回收、校时。
//!
//! 机型族（[`model::DigiModelFamily`]）：
//! - 8442 族（SM-80/SM-100/SM-110 STE47-）：`TWS.exe` + `SMScale.dll` 官方工具链桥接；
//! - ETP 族（SM-120）：FTP+CSV 接口（`plu0uall.csv`，支持回收）；
//! - b 族（SM-110N STE57+/SM-5100）：`SMScaleAPI.dll`（端口 = 2000 + IP 尾段，LabelPLU 5284B）。
//!
//! 固件刷写相关（FTP 刷主程序/字库/位图/设置、SM5100 DLL 桥接下载）见 [`firmware`]。

pub mod csv;
pub mod driver;
pub mod etp_ftp;
pub mod firmware;
pub mod model;
pub mod plu_codec;
pub mod plu_file;
pub mod receipt;
pub mod sm5100;
pub mod tools_bridge;

pub use driver::DigiDriver;
