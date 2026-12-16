//! ScalePlex 领域模型（Kotlin 版 `core` 模块的 Rust 移植）。
//!
//! 品牌/通讯类型等以字符串落库的枚举，serde 重命名与旧库值**完全一致**
//! （如 `mettler_toledo`、`digi`），保证新旧版本可共用同一份 `scaleplex.db`。

pub mod brand;
pub mod label;
pub mod model;
pub mod util;

pub use brand::*;
pub use label::*;
pub use model::*;
pub use util::*;
