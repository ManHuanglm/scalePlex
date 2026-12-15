// 抑制 release 构建时的控制台窗口
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

fn main() {
    scaleplex_app_lib::run()
}
