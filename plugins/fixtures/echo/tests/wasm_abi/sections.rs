//! 读取 echo ABI 检查需要的 WASM 二进制段。

const WASM_MAGIC: [u8; 4] = [0x00, 0x61, 0x73, 0x6D];
const WASM_VERSION: [u8; 4] = [0x01, 0x00, 0x00, 0x00];

pub(super) const VALTYPE_I32: u8 = 0x7F;
pub(super) const VALTYPE_I64: u8 = 0x7E;

const SECTION_TYPE: u8 = 1;
const SECTION_IMPORT: u8 = 2;
const SECTION_FUNCTION: u8 = 3;
const SECTION_MEMORY: u8 = 5;
const SECTION_EXPORT: u8 = 7;
const SECTION_START: u8 = 8;
const SECTION_DATA: u8 = 11;

const EXPORTC_FUNC: u8 = 0x00;
pub(super) const EXPORTC_MEMORY: u8 = 0x02;

const IMPORT_DESC_FUNC: u8 = 0x00;
const IMPORT_DESC_TABLE: u8 = 0x01;
const IMPORT_DESC_MEMORY: u8 = 0x02;
const IMPORT_DESC_GLOBAL: u8 = 0x03;

#[derive(Debug, PartialEq, Eq)]
pub(super) struct FuncType {
    pub(super) params: Vec<u8>,
    pub(super) results: Vec<u8>,
}

#[derive(Debug)]
pub(super) struct Import {
    pub(super) module: String,
    pub(super) name: String,
}

#[derive(Debug)]
pub(super) struct Export {
    pub(super) name: String,
    pub(super) kind: u8,
    index: u32,
}

#[derive(Debug, Default)]
pub(super) struct Module {
    types: Vec<FuncType>,
    pub(super) imports: Vec<Import>,
    func_types: Vec<u32>,
    pub(super) exports: Vec<Export>,
    /// 每个数据段在内存 0 中的起始偏移。
    pub(super) data_offsets: Vec<u32>,
    /// `(initial_pages, maximum_pages)`，maximum 未声明时为 [`None`]。
    pub(super) memories: Vec<(u32, Option<u32>)>,
    pub(super) start_function: Option<u32>,
}

impl Module {
    pub(super) fn export(&self, name: &str) -> Option<&Export> {
        self.exports.iter().find(|e| e.name == name)
    }

    /// 由导出得到函数签名。导入为空，函数索引空间与 `func_types` 一一对应。
    pub(super) fn exported_func_type(&self, export: &Export) -> Option<&FuncType> {
        if export.kind != EXPORTC_FUNC {
            return None;
        }
        let imported_funcs = 0; // 断言过导入数为 0
        let idx = export.index.checked_sub(imported_funcs)? as usize;
        let type_idx = *self.func_types.get(idx)? as usize;
        self.types.get(type_idx)
    }
}

struct Reader<'a> {
    bytes: &'a [u8],
    pos: usize,
}

type Parsed<T> = Result<T, String>;

impl<'a> Reader<'a> {
    fn new(bytes: &'a [u8]) -> Self {
        Self { bytes, pos: 0 }
    }

    fn done(&self) -> bool {
        self.pos >= self.bytes.len()
    }

    fn take(&mut self, n: usize) -> Parsed<&'a [u8]> {
        let end = self.pos.checked_add(n).ok_or("读取越界")?;
        let slice = self.bytes.get(self.pos..end).ok_or("读取超出模块末尾")?;
        self.pos = end;
        Ok(slice)
    }

    fn byte(&mut self) -> Parsed<u8> {
        Ok(self.take(1)?[0])
    }

    /// 无符号 LEB128。
    fn var_u32(&mut self) -> Parsed<u32> {
        let mut result = 0;
        for shift in (0..32).step_by(7) {
            let byte = self.byte()?;
            let payload = u32::from(byte & 0x7F);
            if payload > (u32::MAX >> shift) {
                return Err("LEB128 数值超出 u32".to_string());
            }
            result |= payload << shift;
            if byte & 0x80 == 0 {
                return Ok(result);
            }
        }
        Err("LEB128 编码过长".to_string())
    }

    /// 有符号 LEB128，用于数据段的 `i32.const` 偏移。
    fn var_s32(&mut self) -> Parsed<u32> {
        let mut result: i64 = 0;
        let mut shift = 0;
        let mut byte;
        loop {
            byte = self.byte()?;
            result |= i64::from(byte & 0x7F) << shift;
            shift += 7;
            if byte & 0x80 == 0 {
                break;
            }
            if shift > 35 {
                return Err("LEB128 编码过长".to_string());
            }
        }
        if shift < 64 && byte & 0x40 != 0 {
            result |= -1i64 << shift;
        }
        // 将具体的数值转换失败附到段错误。
        u32::try_from(result).map_err(|error| format!("数据段偏移不是合法 u32：{error}"))
    }

    fn name(&mut self) -> Parsed<String> {
        let len = self.var_u32()? as usize;
        let raw = self.take(len)?;
        // 保留 UTF-8 错误的字节偏移。
        String::from_utf8(raw.to_vec()).map_err(|error| format!("名称不是 UTF-8：{error}"))
    }

    fn vector<T>(&mut self, mut read: impl FnMut(&mut Self) -> Parsed<T>) -> Parsed<Vec<T>> {
        let count = self.var_u32()?;
        (0..count).map(|_| read(self)).collect()
    }

    fn limits(&mut self) -> Parsed<()> {
        let flags = self.byte()?;
        self.var_u32()?;
        if flags & 0x01 != 0 {
            self.var_u32()?;
        }
        Ok(())
    }
}

/// 读取 ABI 断言需要的段。代码指令及其语义由 WASM 运行时验证。
pub(super) fn parse(bytes: &[u8]) -> Parsed<Module> {
    let mut reader = Reader::new(bytes);
    if reader.take(4)? != WASM_MAGIC {
        return Err("不是 wasm 模块（magic 不匹配）".to_string());
    }
    if reader.take(4)? != WASM_VERSION {
        return Err("不支持的 wasm 版本".to_string());
    }

    let mut module = Module::default();
    while !reader.done() {
        let id = reader.byte()?;
        let size = reader.var_u32()? as usize;
        module.parse_section(id, &mut Reader::new(reader.take(size)?))?;
    }
    Ok(module)
}

impl Module {
    fn parse_section(&mut self, id: u8, section: &mut Reader<'_>) -> Parsed<()> {
        match id {
            SECTION_TYPE => self.types.extend(section.vector(parse_func_type)?),
            SECTION_IMPORT => self.imports.extend(section.vector(parse_import)?),
            SECTION_FUNCTION => self.func_types.extend(section.vector(Reader::var_u32)?),
            SECTION_MEMORY => self.memories.extend(section.vector(parse_memory)?),
            SECTION_EXPORT => self.exports.extend(section.vector(parse_export)?),
            SECTION_START => self.start_function = Some(section.var_u32()?),
            SECTION_DATA => self.data_offsets.extend(section.vector(parse_data_offset)?),
            _ => return Ok(()),
        }
        if !section.done() {
            return Err(format!("段 {id} 包含未解析的尾部数据"));
        }
        Ok(())
    }
}

fn parse_func_type(section: &mut Reader<'_>) -> Parsed<FuncType> {
    let form = section.byte()?;
    if form != 0x60 {
        return Err(format!("未知 functype 前缀 {form:#04x}"));
    }
    let params = section.vector(Reader::byte)?;
    let results = section.vector(Reader::byte)?;
    Ok(FuncType { params, results })
}

fn parse_import(section: &mut Reader<'_>) -> Parsed<Import> {
    let module = section.name()?;
    let name = section.name()?;
    match section.byte()? {
        IMPORT_DESC_FUNC => {
            section.var_u32()?;
        }
        IMPORT_DESC_TABLE => {
            section.byte()?;
            section.limits()?;
        }
        IMPORT_DESC_MEMORY => section.limits()?,
        IMPORT_DESC_GLOBAL => {
            section.byte()?;
            section.byte()?;
        }
        other => return Err(format!("未知导入类型 {other:#04x}")),
    }
    Ok(Import { module, name })
}

fn parse_memory(section: &mut Reader<'_>) -> Parsed<(u32, Option<u32>)> {
    let flags = section.byte()?;
    let initial = section.var_u32()?;
    let maximum = (flags & 0x01 != 0).then(|| section.var_u32()).transpose()?;
    Ok((initial, maximum))
}

fn parse_export(section: &mut Reader<'_>) -> Parsed<Export> {
    let name = section.name()?;
    let kind = section.byte()?;
    let index = section.var_u32()?;
    Ok(Export { name, kind, index })
}

fn parse_data_offset(section: &mut Reader<'_>) -> Parsed<u32> {
    section.var_u32()?; // 内存索引
    let opcode = section.byte()?;
    if opcode != 0x41 {
        return Err(format!(
            "数据段使用未知的偏移表达式 {opcode:#04x}，无法静态验证布局"
        ));
    }
    let offset = section.var_s32()?;
    if section.byte()? != 0x0B {
        return Err("数据段偏移表达式缺少 end 指令".to_string());
    }
    let len = section.var_u32()?;
    section.take(len as usize)?;
    Ok(offset)
}

#[test]
fn parser_rejects_overflow_and_trailing_bytes_in_known_sections() {
    let overflow = b"\0asm\x01\0\0\0\x07\x81\x80\x80\x80\x10\x00";
    let trailing = b"\0asm\x01\0\0\0\x07\x02\x00\x00";
    assert!(parse(overflow).is_err());
    assert!(parse(trailing).is_err());
}

#[test]
fn parser_detects_a_start_section_without_an_export() {
    let prefix = b"\0asm\x01\0\0\0\x08\x01\x00";
    let module = parse(prefix).unwrap();
    assert_eq!(module.start_function, Some(0));
    assert!(module.export("_start").is_none());
}
