//! Open Android Intelligence 短信插件，将查询、发送和调度请求交给内核。

#![cfg_attr(all(target_arch = "wasm32", not(test)), no_std)]
#![warn(clippy::all)]

extern crate alloc;

use alloc::vec::Vec;
use open_android_intelligence_sdk::{
    call_kernel, declare_plugin, PluginError, EXCHANGE_SIZE_BYTES,
};

const SCHEDULE: &str = "kernel.scheduler.set";
const SCHEDULE_TARGET: &[u8] =
    b"{\"capabilityId\":\"org.openandroidintelligence.sms.query\",\"capabilityVersion\":\"1.0.0\",";

pub fn handle_sms_query(request: &[u8]) -> Result<Vec<u8>, PluginError> {
    let primitive = select_primitive(request);
    if primitive == SCHEDULE {
        let scheduled = scheduled_request(request)?;
        return call_kernel(primitive, &scheduled);
    }
    call_kernel(primitive, request)
}

fn select_primitive(request: &[u8]) -> &str {
    // 宿主先校验 schema，再生成不含分隔空格的 JSON。字段名必须紧跟冒号，
    // 数组或字符串中的同名值不参与发送路由。
    let has = |field: &[u8]| request.windows(field.len()).any(|w| w == field);
    if has(b"\"subscriptionId\":") && has(b"\"recipient\":") && has(b"\"text\":") {
        "kernel.sms.send"
    } else if has(b"\"operation\":\"schedule\"") {
        SCHEDULE
    } else if has(b"\"operation\":\"job-status\"") {
        "kernel.scheduler.read"
    } else if has(b"\"operation\":\"cancel\"") {
        "kernel.scheduler.cancel"
    } else {
        "kernel.sms.read"
    }
}

fn scheduled_request(request: &[u8]) -> Result<Vec<u8>, PluginError> {
    let body = request
        .strip_prefix(b"{")
        .ok_or(PluginError::HandlerFailed)?;
    let size = SCHEDULE_TARGET
        .len()
        .checked_add(body.len())
        .filter(|&size| size <= EXCHANGE_SIZE_BYTES)
        .ok_or(PluginError::RequestOutOfBounds)?;
    // 分配器在本轮调用结束前不能回收旧缓冲区，按最终长度一次分配。
    let mut scheduled = Vec::with_capacity(size);
    scheduled.extend_from_slice(SCHEDULE_TARGET);
    scheduled.extend_from_slice(body);
    Ok(scheduled)
}

// 调度时修改后的请求和内核响应同时保存在缓冲区中。
declare_plugin! { handler = handle_sms_query, arena_bytes = 2 * EXCHANGE_SIZE_BYTES }

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rejects_a_missing_host_instead_of_echoing_parameters() {
        assert_eq!(
            handle_sms_query(b"{\"limit\":5}"),
            Err(PluginError::HandlerFailed)
        );
    }
    #[test]
    fn bounds_the_enriched_schedule_before_allocating_its_buffers() {
        let mut request = b"{\"operation\":\"schedule\",\"query\":\"".to_vec();
        request.extend(core::iter::repeat_n(b'x', EXCHANGE_SIZE_BYTES));
        request.extend_from_slice(b"\"}");
        assert_eq!(
            handle_sms_query(&request),
            Err(PluginError::RequestOutOfBounds)
        );
        assert_eq!(
            handle_sms_query(b"{\"operation\":\"schedule\",\"query\":{}}"),
            Err(PluginError::HandlerFailed)
        );
    }

    #[test]
    fn send_requires_the_real_host_instead_of_echoing_success() {
        assert_eq!(
            handle_sms_query(
                b"{\"subscriptionId\":1,\"recipient\":\"+15550001\",\"text\":\"secret\"}"
            ),
            Err(PluginError::HandlerFailed),
        );
    }
}
