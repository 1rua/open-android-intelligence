//! Open Android Intelligence 受保护插件 Rust SDK，对应内核 ABI `open_android_intelligence_kernel_v1`。
//!
//! # 1. 隔离前提
//!
//! 受保护插件编译到 `wasm32-unknown-unknown`，`no_std` + `panic = "abort"`。
//! 按 `docs/contracts/device-plugin-package-v1.md` §5.1，模块**只能导入
//! `open_android_intelligence_kernel_v1`**，禁止 WASI 的 socket / 文件系统 / 时钟 / 随机数 /
//! 进程接口。
//!
//! 内核能力在 [`kernel`] 模块里声明。**未被引用的导入不会进入产物**：
//! echo 这类不需要内核能力的插件，产物的导入数仍然是 0。
//!
//! # 2. 导出
//!
//! | 导出 | 签名 | 用途 |
//! |---|---|---|
//! | `open_android_intelligence_plugin_main` | `(i32, i32) -> i64` | 唯一入口，即 `.alp` manifest 的 `runtime.entrypoint` |
//! | `memory` | — | Rust 默认导出的线性内存 |
//!
//! 链接器另外会导出 `__data_end` 与 `__heap_base` 两个全局，宿主可以忽略。
//!
//! # 3. 返回值编码（**Kotlin 宿主按此解析**）
//!
//! ```text
//! bits 63..32 = ptr   响应在插件线性内存中的起始偏移
//! bits 31..0  = len   响应字节数
//!
//! value = ((ptr as u64) << 32) | (len as u64)
//! ```
//!
//! 顺序与入参 `(request_ptr, request_len)` 一致：**指针在前，长度在后**。
//! 与 `KernelAbi.packResult` 一致。
//!
//! 唯一保留值：`value == u64::MAX`（`0xFFFF_FFFF_FFFF_FFFF`）表示插件失败。
//! 正常结果永远不可能是该值（受保护插件的缓冲区远小于 4 GiB）。
//! 在 Kotlin 侧它会落成 `pointer == -1 && length == -1`，被 `BAD_RESULT` 拦下。
//!
//! # 4. 调用协议
//!
//! 宿主与插件之间有一块固定的交换区：
//!
//! ```text
//! memory[0 .. EXCHANGE_SIZE_BYTES)   宿主写请求，插件只读
//! memory[交换区之外]                 插件的静态数据、栈与响应缓冲区
//! ```
//!
//! 交换区上限 [`EXCHANGE_SIZE_BYTES`]（64 KiB）与
//! `KernelAbi.EXCHANGE_SIZE_BYTES` 保持一致。构建脚本把插件数据放在交换区之外，
//! 由 `tests/wasm_abi.rs` 检查 echo 产物的布局。
//!
//! ```text
//! 1) 宿主写入 memory[0 .. request_len]，request_len <= 64 KiB
//! 2) packed = open_android_intelligence_plugin_main(0, request_len)
//! 3) packed == u64::MAX → 失败；否则 (rptr, rlen) = unpack(packed)
//! 4) 宿主立刻复制 memory[rptr .. rptr + rlen]
//! ```
//!
//! 响应缓冲区在**每次入口调用开始时自动归还**，所以同一个实例可以无限次
//! 调用，不会累积占用。代价是响应只在第 3 步到第 4 步之间有效：
//! 下一次调用会覆盖它。宿主必须同步复制。
//!
//! 插件 panic、非法内存访问或无法恢复的分配失败会触发 WASM trap，即执行中止。
//! 宿主需要处理 trap 和表示请求或处理失败的 `RESULT_FAILED`。
//!
//! # 5. 用法
//!
//! ```rust,ignore
//! use open_android_intelligence_sdk::{PluginError, declare_plugin};
//! extern crate alloc;
//! use alloc::vec::Vec;
//!
//! fn echo(request: &[u8]) -> Result<Vec<u8>, PluginError> {
//!     let mut out = Vec::with_capacity(request.len());
//!     out.extend_from_slice(request);
//!     Ok(out)
//! }
//!
//! declare_plugin! { handler = echo, arena_bytes = 65_536 }
//! ```

#![cfg_attr(all(target_arch = "wasm32", not(test)), no_std)]
#![warn(clippy::all)]
#![warn(unsafe_op_in_unsafe_fn)]

extern crate alloc;

mod arena;
mod entry;
mod host;

pub use arena::Bump;
pub use core::alloc::{GlobalAlloc, Layout};
pub use core::panic::PanicInfo;
#[cfg(target_arch = "wasm32")]
pub use entry::trap;
pub use entry::{dispatch, dispatch_with_response, read_request};
pub use host::{call_kernel, kernel};

/// ABI 版本，与 `.alp` manifest 的 `runtime.abiVersion` 对应。
pub const ABI_VERSION: &str = "1.0";

/// 宿主导入模块名。受保护插件只允许导入这个模块。
pub const KERNEL_ABI_MODULE: &str = "open_android_intelligence_kernel_v1";

/// `.alp` manifest 的 `runtime.entrypoint` 必须填这个名字。
pub const ENTRYPOINT: &str = "open_android_intelligence_plugin_main";

/// 交换区大小：宿主写请求的固定区域 `memory[0 .. 64 KiB)`。
///
/// 必须与 `KernelAbi.EXCHANGE_SIZE_BYTES` 保持一致，否则两侧的边界判断
/// 会对不上。插件的所有静态数据都链接在这块区域之上。
pub const EXCHANGE_SIZE_BYTES: usize = 65_536;

/// 返回值的失败哨兵。见模块文档第 3 节。
pub const RESULT_FAILED: u64 = u64::MAX;

/// 把响应地址与长度打包成入口的返回值。
///
/// 布局：`((ptr as u64) << 32) | (len as u64)`。
#[must_use]
pub const fn pack(ptr: u32, len: u32) -> u64 {
    ((ptr as u64) << 32) | (len as u64)
}

/// 拆包入口返回值。失败哨兵返回 [`None`]。
#[must_use]
pub const fn unpack(value: u64) -> Option<(u32, u32)> {
    if value == RESULT_FAILED {
        return None;
    }
    Some(((value >> 32) as u32, (value & 0xFFFF_FFFF) as u32))
}

/// 插件可以返回的失败原因。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PluginError {
    /// 请求指针/长度不在插件线性内存范围内。
    RequestOutOfBounds,
    /// 插件缓冲区不足。
    OutOfMemory,
    /// 插件自身处理失败。
    HandlerFailed,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pack_round_trips_pointer_and_length() {
        assert_eq!(pack(0x1234_5678, 0x9abc_def0), 0x1234_5678_9abc_def0);
        assert_eq!(
            unpack(0x1234_5678_9abc_def0),
            Some((0x1234_5678, 0x9abc_def0))
        );
    }

    #[test]
    fn pack_puts_pointer_in_high_bits_and_length_in_low_bits() {
        // 指针在前、长度在后，与入参顺序一致。
        let packed = pack(1, 2);
        assert_eq!(packed >> 32, 1);
        assert_eq!(packed & 0xFFFF_FFFF, 2);
    }

    #[test]
    fn unpack_rejects_failure_sentinel() {
        assert_eq!(unpack(RESULT_FAILED), None);
        assert_eq!(RESULT_FAILED, u64::MAX);
    }

    #[test]
    fn empty_result_is_pointer_zero_length_zero() {
        assert_eq!(pack(0, 0), 0);
        assert_eq!(unpack(0), Some((0, 0)));
    }

    #[test]
    fn exchange_size_matches_the_kotlin_kernel_abi() {
        assert_eq!(EXCHANGE_SIZE_BYTES, 65_536);
    }
}
