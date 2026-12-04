//! 检查 echo 插件的 **wasm 产物**是否符合 `open_android_intelligence_kernel_v1` 的 ABI 形状。
//!
//! 这是零依赖的手写 WASM 二进制解析器：只读取验证所需的最小信息（类型段、
//! 导入段、函数段、导出段）。不引入 `wasmparser` 之类的依赖，是为了让
//! 插件工具链保持零外部依赖、且验证逻辑本身可被人工审计。
//!
//! 断言：
//!
//! 1. 产物包含支持的 WASM 文件头与 ABI 所需的段；
//! 2. **导入数为 0**——即没有 WASI，也没有任何未知导入
//!    （`docs/contracts/device-plugin-package-v1.md` §5.1）；
//! 3. 导出 `open_android_intelligence_plugin_main`，签名 `(i32, i32) -> i64`；
//! 4. 只导出入口与 `memory`（外加链接器的两个全局），没有多余的攻击面；
//! 5. 导出线性内存 `memory`；
//! 6. **插件数据全部链接在交换区之上**——宿主往 `memory[0 .. 64 KiB)` 写
//!    请求时不会破坏插件的静态数据；
//! 7. 体积在受保护插件的合理范围内（防止误引入 std）。
//!
//! 前置：先构建 wasm 产物
//!
//! ```bash
//! cargo build --target wasm32-unknown-unknown --release --manifest-path plugins/Cargo.toml
//! cargo test --manifest-path plugins/Cargo.toml
//! ```

use std::path::{Path, PathBuf};

#[path = "wasm_abi/sections.rs"]
mod sections;

use sections::{parse, FuncType, EXPORTC_MEMORY, VALTYPE_I32, VALTYPE_I64};

/// 宿主与插件之间的交换区大小，必须与 `KernelAbi.EXCHANGE_SIZE_BYTES` 一致。
const EXCHANGE_SIZE_BYTES: u32 = 65_536;

/// wasm-ld 固定导出的两个链接器全局，宿主可以忽略。
const LINKER_GLOBAL_EXPORTS: [&str; 2] = ["__data_end", "__heap_base"];

/// 产物体积上限。no_std + LTO + strip 的 echo 只有几 KB；
/// 一旦误链 std 或 WASI，体积会明显变化。
const MAX_ARTIFACT_BYTES: u64 = 65_536;

fn artifact_path() -> PathBuf {
    if let Some(explicit) = std::env::var_os("OPEN_ANDROID_INTELLIGENCE_ECHO_WASM") {
        return PathBuf::from(explicit);
    }
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../target/wasm32-unknown-unknown/release/echo.wasm")
}

fn load_artifact() -> Vec<u8> {
    let path = artifact_path();
    let display = path.display().to_string();
    let bytes = std::fs::read(&path).unwrap_or_else(|err| {
        panic!(
            "读不到 wasm 产物 {display}（{err}）。\n\
             请先构建：cargo build --target wasm32-unknown-unknown --release --manifest-path plugins/Cargo.toml"
        );
    });
    let size = bytes.len() as u64;
    assert!(
        size <= MAX_ARTIFACT_BYTES,
        "产物 {display} 体积 {size} 字节超过 {MAX_ARTIFACT_BYTES} 字节上限，\
         可能误引入了 std 或 WASI 运行时"
    );
    bytes
}

#[test]
fn artifact_has_expected_wasm_header_and_exports() {
    let bytes = load_artifact();
    let module = parse(&bytes).expect("产物必须是合法的 wasm 模块");
    assert!(!module.exports.is_empty(), "产物必须至少导出一个符号");
}

#[test]
fn artifact_has_zero_imports() {
    let bytes = load_artifact();
    let module = parse(&bytes).unwrap();
    assert!(
        module.imports.is_empty(),
        "受保护插件必须零导入（不得有 WASI 或任何未知导入），实际导入：{:?}",
        module
            .imports
            .iter()
            .map(|i| format!("{}::{}", i.module, i.name))
            .collect::<Vec<_>>()
    );
}

#[test]
fn artifact_does_not_import_wasi() {
    let bytes = load_artifact();
    let module = parse(&bytes).unwrap();
    for import in &module.imports {
        assert_ne!(
            import.module, "wasi_snapshot_preview1",
            "禁止 WASI 导入：{:?}",
            import.name
        );
        assert_ne!(
            import.module, "wasi_unstable",
            "禁止 WASI 导入：{:?}",
            import.name
        );
    }
}

#[test]
fn artifact_exports_the_kernel_entrypoint() {
    let bytes = load_artifact();
    let module = parse(&bytes).unwrap();
    let export = module
        .export("open_android_intelligence_plugin_main")
        .expect("必须导出 open_android_intelligence_plugin_main");
    let signature = module
        .exported_func_type(export)
        .expect("open_android_intelligence_plugin_main 必须是函数导出");
    assert_eq!(
        signature,
        &FuncType {
            params: vec![VALTYPE_I32, VALTYPE_I32],
            results: vec![VALTYPE_I64],
        },
        "open_android_intelligence_plugin_main 的签名必须是 (i32, i32) -> i64"
    );
}

#[test]
fn artifact_exports_nothing_beyond_the_entrypoint_and_memory() {
    let bytes = load_artifact();
    let module = parse(&bytes).unwrap();

    let unexpected: Vec<String> = module
        .exports
        .iter()
        .map(|e| e.name.clone())
        .filter(|name| {
            name != "open_android_intelligence_plugin_main"
                && name != "memory"
                && !LINKER_GLOBAL_EXPORTS.contains(&name.as_str())
        })
        .collect();

    assert!(
        unexpected.is_empty(),
        "受保护插件不得导出入口、memory 与链接器全局之外的符号，实际多出：{unexpected:?}"
    );
}

#[test]
fn artifact_keeps_its_data_out_of_the_exchange_region() {
    let bytes = load_artifact();
    let module = parse(&bytes).unwrap();

    assert!(
        !module.data_offsets.is_empty(),
        "解析不到数据段，无法验证内存布局"
    );
    for offset in &module.data_offsets {
        assert!(
            *offset >= EXCHANGE_SIZE_BYTES,
            "插件数据段起始于 {offset}，落在宿主写入请求的交换区 [0, {EXCHANGE_SIZE_BYTES}) 内；\
             宿主写请求会破坏插件的静态数据"
        );
    }
}

#[test]
fn artifact_declares_enough_memory_for_the_exchange_region() {
    let bytes = load_artifact();
    let module = parse(&bytes).unwrap();

    assert_eq!(module.memories.len(), 1, "受保护插件必须只声明一块线性内存");
    let (initial_pages, _) = module.memories[0];

    // 交换区必须真实存在：SDK 不再用 memory.size 做运行期边界检查
    // （LTO 会把 memory.size 折叠成 0），这条静态断言是它唯一的保证。
    let initial_bytes = u64::from(initial_pages) * 65_536;
    assert!(
        initial_bytes >= u64::from(EXCHANGE_SIZE_BYTES),
        "初始内存 {initial_bytes} 字节小于交换区 {EXCHANGE_SIZE_BYTES} 字节"
    );

    // 宿主给受保护插件的默认预算是 1 MiB（16 页），超了会被直接拒绝加载。
    assert!(
        initial_pages <= 16,
        "初始内存 {initial_pages} 页超过宿主 16 页预算，模块会被 ChicoryPluginRuntime 拒绝"
    );
}

#[test]
fn artifact_declares_no_start_function() {
    let bytes = load_artifact();
    let module = parse(&bytes).unwrap();
    assert!(
        module.start_function.is_none(),
        "受保护插件的产物不得包含实例化时运行的 start 段"
    );
    assert!(
        module.export("_start").is_none(),
        "受保护插件不得导出 _start：实例化阶段不允许在附加预算之前执行任何代码"
    );
}

#[test]
fn artifact_exports_linear_memory() {
    let bytes = load_artifact();
    let module = parse(&bytes).unwrap();
    let memory = module
        .export("memory")
        .expect("必须导出线性内存，宿主才能读写请求与响应");
    assert_eq!(memory.kind, EXPORTC_MEMORY, "memory 必须是 memory 导出");
}
