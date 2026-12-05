//! Open Android Intelligence 短信插件，将查询和发送请求交给内核。

#![cfg_attr(all(target_arch = "wasm32", not(test)), no_std)]
#![warn(clippy::all)]

extern crate alloc;

use alloc::vec::Vec;
use open_android_intelligence_sdk::{call_kernel, declare_plugin, PluginError};

pub fn handle_sms_query(request: &[u8]) -> Result<Vec<u8>, PluginError> {
    call_kernel(select_primitive(request), request)
}

fn select_primitive(request: &[u8]) -> &str {
    // 宿主先校验 schema，再生成不含分隔空格的 JSON。字段名必须紧跟冒号，
    // 数组或字符串中的同名值不参与发送路由。
    let has = |field: &[u8]| request.windows(field.len()).any(|w| w == field);
    if has(b"\"recipient\":") && has(b"\"text\":") {
        "kernel.sms.send"
    } else {
        "kernel.sms.read"
    }
}

declare_plugin! { handler = handle_sms_query }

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
    fn send_requires_the_real_host_instead_of_echoing_success() {
        assert_eq!(
            handle_sms_query(
                b"{\"subscriptionId\":1,\"recipient\":\"+15550001\",\"text\":\"secret\"}"
            ),
            Err(PluginError::HandlerFailed),
        );
    }

    #[test]
    fn routes_both_sms_send_forms_and_keeps_query_text_on_the_read_path() {
        let explicit = br#"{"recipient":"+15550001","subscriptionId":1,"text":"message"}"#;
        let default = br#"{"recipient":"+15550001","text":"message"}"#;
        let query = br#"{"query":"\"recipient\":\"test\",\"text\":\"match\"","senders":["sender"]}"#;
        assert_eq!(select_primitive(explicit), "kernel.sms.send");
        assert_eq!(select_primitive(default), "kernel.sms.send");
        assert_eq!(select_primitive(query), "kernel.sms.read");
    }

    #[test]
    fn no_longer_routes_to_the_scheduler() {
        for operation in [
            br#"{"operation":"schedule"}"#.as_slice(),
            br#"{"operation":"job-status"}"#,
            br#"{"operation":"cancel"}"#,
        ] {
            assert_eq!(select_primitive(operation), "kernel.sms.read");
        }
    }
}
