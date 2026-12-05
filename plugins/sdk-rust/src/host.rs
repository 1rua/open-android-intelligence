use crate::{PluginError, EXCHANGE_SIZE_BYTES};
use alloc::vec::Vec;

/// 调用内核原语。身份、账号和权限由内核的调用上下文决定。
pub fn call_kernel(primitive: &str, request: &[u8]) -> Result<Vec<u8>, PluginError> {
    if request.len() > EXCHANGE_SIZE_BYTES || primitive.len() > 256 {
        return Err(PluginError::RequestOutOfBounds);
    }
    #[cfg(target_arch = "wasm32")]
    {
        let mut response = alloc::vec![0u8; EXCHANGE_SIZE_BYTES];
        let length = unsafe {
            kernel::kernel_call(
                primitive.as_ptr() as u32,
                primitive.len() as u32,
                request.as_ptr() as u32,
                request.len() as u32,
                response.as_mut_ptr() as u32,
                response.len() as u32,
            )
        };
        // 内核返回长度，负值或超出容量都不是可用的响应。
        if length < 0 || length as usize > response.len() {
            return Err(PluginError::HandlerFailed);
        }
        response.truncate(length as usize);
        Ok(response)
    }
    #[cfg(not(target_arch = "wasm32"))]
    {
        Err(PluginError::HandlerFailed)
    }
}

/// 平台内核导出给受保护插件的能力。
///
/// 函数签名与 `KernelAbi.FUNCTIONS` 一一对应。插件通过这些函数向宿主请求
/// 能力、记录日志或取得随机数和时钟。特权操作由沙箱外的内核代理。
///
/// 未被引用的函数不会进入产物的导入段，所以引用 [`kernel`] 并不会让
/// 不需要内核能力的插件产生导入。
pub mod kernel {
    #[link(wasm_import_module = "open_android_intelligence_kernel_v1")]
    extern "C" {
        pub fn kernel_call(
            name_ptr: u32,
            name_len: u32,
            input_ptr: u32,
            input_len: u32,
            output_ptr: u32,
            capacity: u32,
        ) -> i32;
        /// 写一条结构化日志。参数：级别、缓冲区指针、字节数。
        /// 超过宿主上限的日志会被静默丢弃，不影响调用结果。
        pub fn kernel_log(level: u32, ptr: u32, len: u32);

        /// 用宿主提供的随机数填满 `[ptr, ptr + len)`。
        /// 受保护插件看不到 WASI 的随机源，只能用这个。
        pub fn kernel_random_fill(ptr: u32, len: u32);

        /// 宿主单调时钟的毫秒数。禁止插件自己取时，是为了让执行时间预算
        /// 成为宿主单方面的判断。
        pub fn kernel_now_millis() -> u64;
    }
}
