use crate::{pack, PluginError, EXCHANGE_SIZE_BYTES, RESULT_FAILED};
use alloc::vec::Vec;

/// 取出宿主写入的请求字节。
///
/// 请求必须完整落在交换区 `[0, EXCHANGE_SIZE_BYTES)` 与线性内存之内。
/// 超出交换区返回 [`None`]。请求字节只在当前 WASM 入口调用中有效。
/// 原生宿主只支持空请求，
/// 测试其他请求请使用 [`dispatch_with_response`] 直接传入切片。
#[must_use]
pub fn read_request<'a>(request_ptr: u32, request_len: u32) -> Option<&'a [u8]> {
    if request_len == 0 {
        return Some(&[]);
    }
    if !request_in_bounds(request_ptr, request_len) {
        return None;
    }
    #[cfg(target_arch = "wasm32")]
    {
        if request_ptr == 0 {
            // WebAssembly 的地址 0 可读，但 Rust 切片要求非空指针。
            // 宿主串行执行入口，副本在本轮调用读完后才会被下一轮覆盖。
            static mut REQUEST_COPY: [u8; EXCHANGE_SIZE_BYTES] = [0; EXCHANGE_SIZE_BYTES];
            unsafe {
                let target = core::ptr::addr_of_mut!(REQUEST_COPY).cast::<u8>();
                for index in 0..request_len as usize {
                    target
                        .add(index)
                        .write(core::ptr::read_volatile(index as *const u8));
                }
                return Some(core::slice::from_raw_parts(target, request_len as usize));
            }
        }
        // 安全性：宿主保证 [ptr, ptr+len) 可读，且范围已通过交换区检查。
        unsafe {
            Some(core::slice::from_raw_parts(
                request_ptr as *const u8,
                request_len as usize,
            ))
        }
    }
    #[cfg(not(target_arch = "wasm32"))]
    {
        None
    }
}

/// 请求是否完整落在交换区内。
///
/// 用 64 位算，避免 u32 加法溢出把越界请求算成合法。
///
/// 这里**不用** `memory.size` 查询线性内存：受保护插件的内存大小在链接期
/// 才确定，`memory.size` 在 LTO 下会被折叠成 0，运行期查询反而会误判。
/// 交换区大小是宿主与插件的固定契约，插件初始内存一定不小于它——这一点由
/// `tests/wasm_abi.rs` 对 memory section 的断言静态保证。
fn request_in_bounds(request_ptr: u32, request_len: u32) -> bool {
    (request_ptr as u64) + (request_len as u64) <= EXCHANGE_SIZE_BYTES as u64
}

/// 入口的真正实现：读请求 → 调插件 → 打包响应。
///
/// 由 [`crate::declare_plugin!`] 生成的 `open_android_intelligence_plugin_main` 调用。
pub fn dispatch<F>(request_ptr: u32, request_len: u32, handler: F) -> u64
where
    F: FnOnce(&[u8]) -> Result<Vec<u8>, PluginError>,
{
    let Some(request) = read_request(request_ptr, request_len) else {
        return RESULT_FAILED;
    };
    dispatch_with_response(request, handler).0
}

/// 去掉线性内存寻址的同一套入口逻辑。
///
/// 返回 `(入口返回值, 响应内容)`。wasm 产物只使用第一个值；第二个值让
/// 64 位宿主上的单元测试也能读到响应内容——在 64 位进程里，真实地址无法
/// 塞进 u32，打包出来的 `ptr` 是不可解引用的。
///
/// 受保护插件的分配器不做单块回收，所以这里返回的 `Vec` 被丢弃后，
/// wasm 线性内存中的字节依旧有效，直到下一次入口调用。
#[must_use]
pub fn dispatch_with_response<F>(request: &[u8], handler: F) -> (u64, Option<Vec<u8>>)
where
    F: FnOnce(&[u8]) -> Result<Vec<u8>, PluginError>,
{
    let Ok(response) = handler(request) else {
        // ABI v1 只保留一个失败值，具体 Rust 错误在此收敛。
        return (RESULT_FAILED, None);
    };

    let len = response.len();
    if len == 0 {
        return (pack(0, 0), Some(response));
    }
    if len > u32::MAX as usize {
        return (RESULT_FAILED, None);
    }
    // `dispatch` 只在 wasm32 上以真实地址运行，那里的 usize 就是 u32，
    // 下面的截断无损。64 位宿主只走单元测试，打包出的 ptr 不可解引用，
    // 响应内容通过第二个返回值取用。
    let ptr = response.as_ptr() as u32;
    (pack(ptr, len as u32), Some(response))
}

/// 立即 trap。插件 panic 与不可恢复错误的唯一出口。
#[cfg(target_arch = "wasm32")]
pub fn trap() -> ! {
    // wasm 的 unreachable 指令，宿主看到的是 trap。
    core::arch::wasm32::unreachable()
}

/// 生成一个符合 `open_android_intelligence_kernel_v1` 的受保护插件模块。
///
/// - `kernel` 可将入口直接绑定到单个内核原语，请求透传且不接受运行时改写原语名。
/// - `handler`：`fn(&[u8]) -> Result<Vec<u8>, PluginError>`。
/// - `arena_bytes`：响应缓冲区容量，默认 1 MiB。请求在交换区，不占它，
///   内核调用的响应和处理函数的临时分配同时使用这块缓冲区。
///
/// 宏展开在**调用方 crate 内**，会定义全局分配器、panic handler 和入口导出。
/// 一个 crate 只能调用一次。
#[macro_export]
macro_rules! declare_plugin {
    (handler = $handler:ident, kernel = $primitive:literal) => {
        extern crate alloc;

        pub fn $handler(request: &[u8]) -> Result<alloc::vec::Vec<u8>, $crate::PluginError> {
            $crate::call_kernel($primitive, request)
        }

        $crate::declare_plugin!(handler = $handler, arena_bytes = 2 * $crate::EXCHANGE_SIZE_BYTES);

        #[cfg(test)]
        mod tests {
            use super::*;

            #[test]
            fn rejects_a_missing_host_instead_of_echoing_parameters() {
                assert_eq!($handler(b"{}"), Err($crate::PluginError::HandlerFailed));
            }

            #[test]
            fn rejects_oversized_input_before_entering_the_host() {
                let request = alloc::vec![b'x'; $crate::EXCHANGE_SIZE_BYTES + 1];
                assert_eq!($handler(&request), Err($crate::PluginError::RequestOutOfBounds));
            }
        }
    };
    (handler = $handler:path) => {
        $crate::declare_plugin!(handler = $handler, arena_bytes = 1_048_576);
    };
    (handler = $handler:path, arena_bytes = $arena:expr) => {
        mod __open_android_intelligence_plugin {
            use super::*;

            // 所有目标都校验容量表达式，只有 WASM 产物持有缓冲区。
            #[cfg(not(all(target_arch = "wasm32", not(test))))]
            const _: usize = $arena;

            #[cfg(all(target_arch = "wasm32", not(test)))]
            const ARENA_BYTES: usize = $arena;

            #[cfg(all(target_arch = "wasm32", not(test)))]
            #[global_allocator]
            static OPEN_ANDROID_INTELLIGENCE_ARENA: $crate::Bump<ARENA_BYTES> = $crate::Bump::new();

            /// 插件入口。返回 `((ptr as u64) << 32) | (len as u64)`，
            /// 或 `u64::MAX` 表示失败。见 SDK 模块文档第 3 节。
            ///
            /// 每次进入都先归还上一轮的响应缓冲区，它位于交换区之外。
            #[no_mangle]
            pub extern "C" fn open_android_intelligence_plugin_main(
                request_ptr: u32,
                request_len: u32,
            ) -> u64 {
                #[cfg(all(target_arch = "wasm32", not(test)))]
                OPEN_ANDROID_INTELLIGENCE_ARENA.reset();
                $crate::dispatch(request_ptr, request_len, $handler)
            }

            #[cfg(all(target_arch = "wasm32", not(test)))]
            #[panic_handler]
            fn __open_android_intelligence_panic(_info: &$crate::PanicInfo) -> ! {
                $crate::trap()
            }
        }
    };
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::unpack;

    fn echo_handler(request: &[u8]) -> Result<Vec<u8>, PluginError> {
        let mut out = Vec::with_capacity(request.len());
        out.extend_from_slice(request);
        Ok(out)
    }

    #[test]
    fn dispatch_returns_failure_sentinel_for_handler_error() {
        let (packed, response) =
            dispatch_with_response(b"ignored", |_| Err(PluginError::HandlerFailed));
        assert_eq!(packed, RESULT_FAILED);
        assert!(response.is_none(), "失败时不得返回响应");
    }

    #[test]
    fn dispatch_returns_failure_sentinel_for_out_of_memory() {
        let (packed, response) =
            dispatch_with_response(b"ignored", |_| Err(PluginError::OutOfMemory));
        assert_eq!(packed, RESULT_FAILED);
        assert!(response.is_none());
    }

    #[test]
    fn dispatch_packs_handler_output_length() {
        let request = b"hello open-android-intelligence";
        let (packed, response) = dispatch_with_response(request, echo_handler);
        let (_, len) = unpack(packed).expect("成功路径必须返回可解析的 (ptr, len)");
        assert_eq!(len as usize, request.len());
        assert_eq!(response.expect("成功路径必须带回响应"), request);
    }

    #[test]
    fn dispatch_reports_zero_length_for_empty_response() {
        let (packed, response) = dispatch_with_response(b"x", |_| Ok(Vec::new()));
        assert_eq!(unpack(packed), Some((0, 0)));
        assert_eq!(response.expect("空响应仍然是成功"), Vec::<u8>::new());
    }

    #[cfg(not(target_arch = "wasm32"))]
    #[test]
    fn native_dispatch_never_dereferences_an_exchange_address() {
        assert_eq!(read_request(1, 1), None);
        assert_eq!(
            dispatch(1, 1, |_| panic!("原生宿主不得读取 WASM 交换区")),
            RESULT_FAILED
        );
    }

    #[test]
    fn dispatch_accepts_zero_length_request_with_a_null_pointer() {
        // 空请求允许传空指针，不能拿它去构造切片。
        let packed = dispatch(0, 0, echo_handler);
        assert_eq!(unpack(packed), Some((0, 0)));
    }

    #[test]
    fn read_request_returns_empty_slice_for_zero_length() {
        // 空请求允许传空指针，不能构造零长度的非空切片。
        assert_eq!(read_request(0, 0), Some([].as_slice()));
    }

    #[test]
    fn read_request_rejects_requests_beyond_the_exchange_region() {
        // 交换区之外是插件的静态数据和栈：宿主不得借入口读到那里。
        // 这些用例都必须在构造切片之前被拒绝——宿主是 64 位进程，
        // 拿 u32 地址去解引用本身就是未定义行为。
        assert_eq!(read_request(0, EXCHANGE_SIZE_BYTES as u32 + 1), None);
        assert_eq!(read_request(1, EXCHANGE_SIZE_BYTES as u32), None);
        assert_eq!(read_request(0, u32::MAX), None);
        assert_eq!(read_request(u32::MAX, 1), None);
    }
}
