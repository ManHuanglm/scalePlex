pub mod dahua;
pub mod mettler;

use async_trait::async_trait;
use scaleplex_core::{BatchResult, PluItem, ScaleBrand, ScaleDevice, ScaleStatus, TradeRecord};
use std::sync::Arc;

/// 驱动统一错误（对应旧 Kotlin 的 `Result<T>` / `Exception`）。
#[derive(Debug, thiserror::Error)]
pub enum DriverError {
    #[error("不支持的品牌/能力：{0}")]
    Unsupported(String),
    #[error("连接失败：{0}")]
    Connect(String),
    #[error("通讯超时：{0}")]
    Timeout(String),
    #[error("协议错误：{0}")]
    Protocol(String),
    #[error("IO 错误：{0}")]
    Io(String),
}

impl From<std::io::Error> for DriverError {
    fn from(e: std::io::Error) -> Self {
        DriverError::Io(e.to_string())
    }
}

/// 所有品牌驱动实现的契约（对齐旧 `IScaleDriver`）。
#[async_trait]
pub trait ScaleDriver: Send + Sync {
    fn brand(&self) -> ScaleBrand;

    /// 是否支持「上传类」命令（回收 PLU / 读流水）。
    fn supports_upload(&self) -> bool {
        true
    }

    async fn status(&self, device: &ScaleDevice) -> Result<ScaleStatus, DriverError>;

    async fn download_batch(
        &self,
        device: &ScaleDevice,
        plus: &[PluItem],
    ) -> Result<BatchResult, DriverError>;

    async fn upload_plu(&self, device: &ScaleDevice) -> Result<Vec<PluItem>, DriverError>;

    async fn read_trade_log(&self, device: &ScaleDevice) -> Result<Vec<TradeRecord>, DriverError>;

    async fn sync_time(&self, device: &ScaleDevice) -> Result<(), DriverError>;
}

/// 已实现（Rust）的品牌驱动注册表。
///
/// 已迁移：DAHUA（TMA_07）、METTLER_TOLEDO（MTScaleAPI.dll 桥接）。其余品牌按阶段补齐，未迁移的品牌 `driver_for` 返回 None，
/// 服务层会给出「该品牌驱动尚未迁移到 Tauri 版」的明确错误。
pub fn driver_for(brand: ScaleBrand) -> Option<Arc<dyn ScaleDriver>> {
    match brand {
        ScaleBrand::Dahua => Some(Arc::new(dahua::DahuaDriver)),
        ScaleBrand::MettlerToledo => Some(Arc::new(mettler::MettlerToledoDriver)),
        _ => None,
    }
}

pub fn supported_brands() -> Vec<ScaleBrand> {
    ScaleBrand::ALL
        .iter()
        .copied()
        .filter(|b| driver_for(*b).is_some())
        .collect()
}
