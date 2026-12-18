//! 本插件仅声明屏幕控制原语，授权与其他屏幕能力独立。

#![cfg_attr(all(target_arch = "wasm32", not(test)), no_std)]
#![warn(clippy::all)]

open_android_intelligence_sdk::declare_plugin! {
    handler = handle_screen, kernel = "kernel.screen.control"
}
