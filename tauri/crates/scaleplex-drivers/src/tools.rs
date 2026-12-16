//! 各品牌官方工具链的定位与释放（对应旧 `ToolsDeployer`）。
//!
//! 资源目录 `src-tauri/resources/tools/<brand>/`（打包后为 exe 同级 `resources/tools/<brand>`）
//! 启动时释放到 `<data_dir>/tools/<brand>/`；用户可用环境变量覆盖：
//! `SCALEPLEX_RONGTA_TOOLS` / `SCALEPLEX_CAS_TOOLS` / `SCALEPLEX_DIGI_TOOLS` /
//! `SCALEPLEX_ACLAS_TOOLS` / `SCALEPLEX_BAILUNSI_TOOLS`。

use std::fs;
use std::path::{Path, PathBuf};

/// 数据目录：`SCALEPLEX_DATA_DIR` → `%LOCALAPPDATA%\ScalePlex` → 系统临时目录。
pub fn data_dir() -> PathBuf {
    if let Some(v) = std::env::var_os("SCALEPLEX_DATA_DIR") {
        return PathBuf::from(v);
    }
    if let Some(local) = std::env::var_os("LOCALAPPDATA") {
        return PathBuf::from(local).join("ScalePlex");
    }
    std::env::temp_dir().join("ScalePlex")
}

/// 资源根 `resources/tools` 候选目录（按优先级）。
pub fn resource_sources() -> Vec<PathBuf> {
    let mut out = Vec::new();
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            out.push(dir.join("resources").join("tools"));
            out.push(dir.join("tools"));
        }
    }
    out.push(
        PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("..")
            .join("..")
            .join("src-tauri")
            .join("resources")
            .join("tools"),
    );
    out
}

/// 某品牌已释放的工具目录（`<data_dir>/tools/<brand>`），不存在返回 None。
pub fn tools_dir(brand: &str) -> Option<PathBuf> {
    let env_key = format!("SCALEPLEX_{}_TOOLS", brand.to_uppercase());
    if let Some(v) = std::env::var_os(&env_key) {
        let p = PathBuf::from(v);
        if p.is_dir() {
            return Some(p);
        }
    }
    let p = data_dir().join("tools").join(brand);
    if p.is_dir() {
        return Some(p);
    }
    // 开发期回退：资源源目录
    for src in resource_sources() {
        let cand = src.join(brand);
        if cand.is_dir() {
            return Some(cand);
        }
    }
    None
}

/// 把 `resources/tools/<brand>/` 全部释放到 `<data_dir>/tools/<brand>/`（内容不同才覆盖）。
pub fn deploy_all(data_dir: &Path) {
    let target_root = data_dir.join("tools");
    for src_root in resource_sources() {
        if !src_root.is_dir() {
            continue;
        }
        let Ok(entries) = fs::read_dir(&src_root) else {
            continue;
        };
        for e in entries.flatten() {
            let brand_src = e.path();
            if !brand_src.is_dir() {
                continue;
            }
            let Some(brand) = brand_src.file_name() else {
                continue;
            };
            copy_tree(&brand_src, &target_root.join(brand));
        }
        break; // 用最高优先级的源
    }
    // 托利多：保证无服务直连配置（MTScaleKey 运行时可能改写）
    let mettler = target_root.join("mettler");
    if mettler.is_dir() {
        crate::mettler::bridge::ensure_direct_mode(&mettler);
    }
}

fn copy_tree(src: &Path, dst: &Path) {
    let Ok(entries) = fs::read_dir(src) else {
        return;
    };
    let _ = fs::create_dir_all(dst);
    for e in entries.flatten() {
        let from = e.path();
        let Some(name) = from.file_name() else {
            continue;
        };
        let to = dst.join(name);
        if from.is_dir() {
            copy_tree(&from, &to);
            continue;
        }
        // MTScaleKey.config 由运行时改写：只在缺失时复制
        if name == "MTScaleKey.config" && to.exists() {
            continue;
        }
        let same = match (fs::read(&from), fs::read(&to)) {
            (Ok(a), Ok(b)) => a == b,
            _ => false,
        };
        if !same {
            let _ = fs::copy(&from, &to);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resource_sources_exist_in_dev() {
        let root = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("..")
            .join("..")
            .join("src-tauri")
            .join("resources")
            .join("tools");
        assert!(root.join("mettler").is_dir(), "托利多工具链资源应存在：{}", root.display());
        assert!(root.join("rongta").is_dir());
        assert!(root.join("cas").join("config").join("plustruct.str").is_file());
    }
}
