//! DEX (Dalvik Executable) reader: Rust port of `app/.../dex/DexFileParser.kt`.
//!
//! The whole format surface used by the app lives here: header validation, string table (MUTF-8),
//! type/field/method tables, `class_defs`, `class_data_item`, the `code_item` instruction walk
//! that records API references, the on-demand class member listing, and the two string-table
//! scans (fixed keyword needles and a search by substring / regular expression).
//!
//! Everything is bounded by [`Limits`]: a dex header is written by whoever built the APK, so
//! `class_defs_size = 0xFFFFFFFF` is a legal value to read and an impossible one to allocate.
//! When a cap is hit the result is flagged `truncated`, never silently shortened.
//!
//! Strings are decoded as MUTF-8 (CESU-8 surrogate pairs become one scalar), not as raw bytes:
//! reading one byte per char turned every Chinese or emoji string into mojibake that no keyword
//! could ever match.

use std::collections::HashMap;

use crate::pcap::json_string;
use crate::regex::{self, CompiledRegex, Outcome, Runner};

/// Size of the fixed header, and the smallest buffer that can hold a complete dex.
pub const HEADER_SIZE: usize = 0x70;

/// The adler32 checksum covers everything after the magic and the 20 byte signature.
const CHECKSUM_COVERED_FROM: usize = 12;

const ENDIAN_CONSTANT: i32 = 0x1234_5678;
const REVERSE_ENDIAN_CONSTANT: i32 = 0x7856_3412;
const NO_INDEX: i32 = -1;

/// A `class_data_item` listing more entries than this is not a dex, it is garbage.
const MAX_CLASS_DATA_ENTRIES: i32 = 65_536;

/// Callers kept per reference: the index is an example list, not a call graph.
const MAX_CALLERS_PER_KEY: usize = 32;

/// Cap of the per-index resolution caches; they only make repeats cheap.
const INDEX_CACHE_ENTRIES: usize = 20_000;

const MAX_PARSER_NOTES: usize = 64;
const MAX_NOTE_CHARS: usize = 200;

/// Characters of an example string kept in a keyword hit.
pub const EXAMPLE_LENGTH: usize = 160;

/// Instruction width in 16 bit code units, indexed by opcode.
///
/// A wrong width does not crash anything: it desynchronises the walk, and from there every
/// reference of that method is read out of the middle of another instruction - a plausible
/// looking but completely invented API name. So the widths are spelled out rather than derived.
fn build_insn_widths() -> [u8; 256] {
    let mut widths = [1u8; 256];

    // 2 code units
    for opcode in [0x02u16, 0x05, 0x08, 0x13, 0x15, 0x16, 0x19, 0x1a, 0x1c, 0x1f, 0x20, 0x22, 0x23, 0x29] {
        widths[opcode as usize] = 2;
    }
    for opcode in 0x32..=0x3d {
        widths[opcode] = 2;
    }
    for opcode in 0x52..=0x6d {
        widths[opcode] = 2;
    }
    for opcode in 0xd0..=0xe2 {
        widths[opcode] = 2;
    }
    widths[0xfe] = 2;
    widths[0xff] = 2;

    // 3 code units
    for opcode in [0x03u16, 0x06, 0x09, 0x14, 0x17, 0x1b, 0x24, 0x25, 0x26, 0x2a, 0x2b, 0x2c, 0xfc, 0xfd] {
        widths[opcode as usize] = 3;
    }
    for opcode in 0x6e..=0x72 {
        widths[opcode] = 3;
    }
    for opcode in 0x74..=0x78 {
        widths[opcode] = 3;
    }

    // 4 code units
    widths[0xfa] = 4;
    widths[0xfb] = 4;

    // 5 code units
    widths[0x18] = 5;

    widths
}

fn insn_width(opcode: u8) -> i32 {
    static WIDTHS: std::sync::OnceLock<[u8; 256]> = std::sync::OnceLock::new();

    WIDTHS.get_or_init(build_insn_widths)[opcode as usize] as i32
}

/// Hard caps applied to one parse run (mirrors `DexLimits` on the Kotlin side).
#[derive(Clone, Debug)]
pub struct Limits {
    pub max_dex_files: i32,
    pub max_bytes_per_dex: i32,
    pub max_total_bytes: i32,
    pub max_strings_per_dex: i32,
    pub max_strings_decoded: i32,
    pub max_string_chars: i32,
    pub max_classes: i32,
    pub max_methods: i32,
    pub max_fields: i32,
    pub max_insns_per_method: i32,
    pub max_api_keys: i32,
    pub max_api_edges: i32,
    pub max_members_per_class: i32,
}

impl Default for Limits {
    fn default() -> Self {
        Limits {
            max_dex_files: 16,
            max_bytes_per_dex: 16 * 1024 * 1024,
            max_total_bytes: 24 * 1024 * 1024,
            max_strings_per_dex: 200_000,
            max_strings_decoded: 600_000,
            max_string_chars: 4096,
            max_classes: 40_000,
            max_methods: 600_000,
            max_fields: 400_000,
            max_insns_per_method: 20_000,
            max_api_keys: 40_000,
            max_api_edges: 200_000,
            max_members_per_class: 4_000,
        }
    }
}

impl Limits {
    /// Reads the limits from the `IntArray` the Kotlin side sends. Fixed field order:
    /// maxDexFiles, maxBytesPerDex, maxTotalBytes, maxStringsPerDex, maxStringsDecoded,
    /// maxStringChars, maxClasses, maxMethods, maxFields, maxInsnsPerMethod, maxApiKeys,
    /// maxApiEdges, maxMembersPerClass.
    pub fn from_array(values: &[i32]) -> Limits {
        let defaults = Limits::default();

        let read = |index: usize, fallback: i32| values.get(index).copied().unwrap_or(fallback);

        Limits {
            max_dex_files: read(0, defaults.max_dex_files),
            max_bytes_per_dex: read(1, defaults.max_bytes_per_dex),
            max_total_bytes: read(2, defaults.max_total_bytes),
            max_strings_per_dex: read(3, defaults.max_strings_per_dex),
            max_strings_decoded: read(4, defaults.max_strings_decoded),
            max_string_chars: read(5, defaults.max_string_chars),
            max_classes: read(6, defaults.max_classes),
            max_methods: read(7, defaults.max_methods),
            max_fields: read(8, defaults.max_fields),
            max_insns_per_method: read(9, defaults.max_insns_per_method),
            max_api_keys: read(10, defaults.max_api_keys),
            max_api_edges: read(11, defaults.max_api_edges),
            max_members_per_class: read(12, defaults.max_members_per_class),
        }
    }
}

#[derive(Clone, Debug)]
pub struct Header {
    pub magic: String,
    pub version: String,
    pub checksum: i32,
    pub file_size: i32,
    pub header_size: i32,
    pub map_off: i32,
    pub string_ids_size: i32,
    pub string_ids_off: i32,
    pub type_ids_size: i32,
    pub type_ids_off: i32,
    pub proto_ids_size: i32,
    pub proto_ids_off: i32,
    pub field_ids_size: i32,
    pub field_ids_off: i32,
    pub method_ids_size: i32,
    pub method_ids_off: i32,
    pub class_defs_size: i32,
    pub class_defs_off: i32,
}

#[derive(Clone, Debug)]
pub struct ClassInfo {
    pub java_name: String,
    pub dex_name: String,
    pub access_flags: i32,
    pub superclass: Option<String>,
    pub source_file: Option<String>,
    pub method_count: i32,
    pub field_count: i32,
    pub class_data_off: i32,
}

#[derive(Clone, Debug)]
pub struct MethodInfo {
    pub name: String,
    pub owner: String,
    pub signature: String,
    pub access_flags: i32,
    pub code_off: i32,
}

#[derive(Clone, Debug)]
pub struct FieldInfo {
    pub name: String,
    pub owner: String,
    pub r#type: String,
    pub access_flags: i32,
}

#[derive(Clone, Debug)]
pub struct Members {
    pub methods: Vec<MethodInfo>,
    pub fields: Vec<FieldInfo>,
    pub truncated: bool,
}

#[derive(Clone, Debug)]
pub struct Scan {
    pub dex_name: String,
    pub header: Header,
    pub classes: Vec<ClassInfo>,
    pub api_refs: Vec<(String, Vec<String>)>,
    pub method_count: i32,
    pub field_count: i32,
    pub string_count: i32,
    pub truncated: bool,
    pub notes: Vec<String>,
}

#[derive(Clone, Debug)]
pub struct StringScan {
    pub decoded: i32,
    /// `(needle, count, example)` for the needles that matched, in first-seen order.
    pub hits: Vec<(String, u32, String)>,
}

#[derive(Clone, Debug)]
pub struct SearchMatch {
    pub value: String,
    pub index: i32,
}

#[derive(Clone, Debug)]
pub struct SearchResult {
    pub decoded: i32,
    pub matches: Vec<SearchMatch>,
}

pub enum SearchOutcome {
    Found(SearchResult),
    /// The pattern is not expressible by the Rust engine (or hit its budget): the Kotlin
    /// fallback runs the regular expression instead.
    RegexFallback(String),
}

// -------------------------------------------------------------------------------------------
// raw reads
// -------------------------------------------------------------------------------------------

fn check_bounds(bytes: &[u8], offset: i32, size: i32) -> Result<usize, String> {
    let end = offset as i64 + size as i64;

    if offset < 0 || end > bytes.len() as i64 {
        return Err(format!(
            "{} byte read at {} is outside the {} bytes",
            size,
            offset,
            bytes.len()
        ));
    }

    Ok(offset as usize)
}

fn read_short(bytes: &[u8], offset: i32) -> Result<i32, String> {
    let at = check_bounds(bytes, offset, 2)?;

    Ok((bytes[at] as i32) | ((bytes[at + 1] as i32) << 8))
}

fn read_int(bytes: &[u8], offset: i32) -> Result<i32, String> {
    let at = check_bounds(bytes, offset, 4)?;

    Ok((bytes[at] as i32)
        | ((bytes[at + 1] as i32) << 8)
        | ((bytes[at + 2] as i32) << 16)
        | ((bytes[at + 3] as i32) << 24))
}

fn check_table(name: &str, size: i32, item_size: i32, off: i32, bytes_size: usize) -> Result<(), String> {
    if size < 0 {
        return Err(format!("{} size {} is negative", name, size));
    }

    if size == 0 {
        return Ok(());
    }

    let end = off as i64 + size as i64 * item_size as i64;

    if off < 0 || end > bytes_size as i64 {
        return Err(format!(
            "{} ({} x {} at {}) does not fit in {} bytes",
            name, size, item_size, off, bytes_size
        ));
    }

    Ok(())
}

fn adler32(data: &[u8]) -> i32 {
    let mut a: u32 = 1;
    let mut b: u32 = 0;

    for &byte in data {
        a = (a + byte as u32) % 65_521;
        b = (b + a) % 65_521;
    }

    ((b << 16) | a) as i32
}

pub fn parse_header(bytes: &[u8]) -> Result<Header, String> {
    if bytes.len() < HEADER_SIZE {
        return Err(format!(
            "only {} bytes, a dex header needs {}",
            bytes.len(),
            HEADER_SIZE
        ));
    }

    if &bytes[0..4] != b"dex\n" {
        return Err("not a dex file (bad magic)".to_string());
    }

    if bytes[7] != 0 {
        return Err("bad magic terminator".to_string());
    }

    let version: String = bytes[4..7]
        .iter()
        .map(|&byte| if byte < 0x80 { byte as char } else { '\u{FFFD}' })
        .collect();

    let version_number: i32 = version
        .parse()
        .map_err(|_| format!("bad version '{}'", version))?;

    if !(35..=40).contains(&version_number) {
        return Err(format!("unsupported dex version '{}'", version));
    }

    let endian_tag = read_int(bytes, 0x28)?;

    if endian_tag == REVERSE_ENDIAN_CONSTANT {
        return Err("big endian dex is not supported".to_string());
    }

    if endian_tag != ENDIAN_CONSTANT {
        return Err(format!("bad endian tag 0x{:x}", endian_tag));
    }

    let header_size = read_int(bytes, 0x24)?;

    if header_size < HEADER_SIZE as i32 {
        return Err(format!("header_size {} < {}", header_size, HEADER_SIZE));
    }

    let file_size = read_int(bytes, 0x20)?;

    if file_size < HEADER_SIZE as i32 {
        return Err(format!("file_size {} < {}", file_size, HEADER_SIZE));
    }

    let magic: String = bytes[0..8]
        .iter()
        .map(|&byte| if byte < 0x80 { byte as char } else { '\u{FFFD}' })
        .collect();

    let header = Header {
        magic,
        version,
        checksum: read_int(bytes, 0x08)?,
        file_size,
        header_size,
        map_off: read_int(bytes, 0x34)?,
        string_ids_size: read_int(bytes, 0x38)?,
        string_ids_off: read_int(bytes, 0x3C)?,
        type_ids_size: read_int(bytes, 0x40)?,
        type_ids_off: read_int(bytes, 0x44)?,
        proto_ids_size: read_int(bytes, 0x48)?,
        proto_ids_off: read_int(bytes, 0x4C)?,
        field_ids_size: read_int(bytes, 0x50)?,
        field_ids_off: read_int(bytes, 0x54)?,
        method_ids_size: read_int(bytes, 0x58)?,
        method_ids_off: read_int(bytes, 0x5C)?,
        class_defs_size: read_int(bytes, 0x60)?,
        class_defs_off: read_int(bytes, 0x64)?,
    };

    check_table("string_ids", header.string_ids_size, 4, header.string_ids_off, bytes.len())?;
    check_table("type_ids", header.type_ids_size, 4, header.type_ids_off, bytes.len())?;
    check_table("proto_ids", header.proto_ids_size, 12, header.proto_ids_off, bytes.len())?;
    check_table("field_ids", header.field_ids_size, 8, header.field_ids_off, bytes.len())?;
    check_table("method_ids", header.method_ids_size, 8, header.method_ids_off, bytes.len())?;
    check_table("class_defs", header.class_defs_size, 32, header.class_defs_off, bytes.len())?;

    Ok(header)
}

pub fn has_valid_checksum(bytes: &[u8]) -> bool {
    if bytes.len() < HEADER_SIZE {
        return false;
    }

    let file_size = match read_int(bytes, 0x20) {
        Ok(value) => value,
        Err(_) => return false,
    };

    let end = if file_size >= HEADER_SIZE as i32 && file_size <= bytes.len() as i32 {
        file_size as usize
    } else {
        bytes.len()
    };

    let checksum = match read_int(bytes, 0x08) {
        Ok(value) => value,
        Err(_) => return false,
    };

    adler32(&bytes[CHECKSUM_COVERED_FROM..end]) == checksum
}

// -------------------------------------------------------------------------------------------
// cursor
// -------------------------------------------------------------------------------------------

struct Cursor<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> Cursor<'a> {
    fn new(bytes: &'a [u8]) -> Cursor<'a> {
        Cursor { bytes, pos: 0 }
    }

    fn seek(&mut self, offset: i32) {
        // Negative offsets only come from a malformed file; clamp to 0 so the next read fails
        // at the bounds check instead of indexing with a negative value
        self.pos = if offset < 0 { 0 } else { offset as usize };
    }

    fn u1(&mut self) -> Result<i32, String> {
        if self.pos >= self.bytes.len() {
            return Err(format!("read past end of buffer at {}", self.pos as i32));
        }

        let value = self.bytes[self.pos] as i32;

        self.pos += 1;

        Ok(value)
    }

    /// Unsigned LEB128 of at most five bytes. A longer run means the data is not a dex (or is
    /// corrupted), and continuing would loop until the buffer ran out.
    fn uleb128(&mut self) -> Result<i32, String> {
        let mut result: i32 = 0;
        let mut shift: u32 = 0;

        for _ in 0..5 {
            let value = self.u1()?;

            result |= (value & 0x7F).wrapping_shl(shift);

            if value & 0x80 == 0 {
                return Ok(result);
            }

            shift += 7;
        }

        Err(format!("leb128 longer than five bytes at {}", self.pos as i32))
    }

    /// Reads one MUTF-8 code unit (an encoded sequence, surrogate halves included).
    /// 0 is the terminator.
    fn read_unit(&mut self, lead: u8) -> Result<u32, String> {
        if lead == 0 {
            return Ok(0);
        }

        if lead & 0x80 == 0 {
            return Ok(lead as u32);
        }

        if lead & 0xE0 == 0xC0 {
            if self.pos >= self.bytes.len() {
                return Err(format!("truncated 2 byte sequence at {}", self.pos as i32));
            }

            let second = self.bytes[self.pos] as u32;

            self.pos += 1;

            return Ok((((lead & 0x1F) as u32) << 6) | (second & 0x3F));
        }

        if lead & 0xF0 == 0xE0 {
            if self.pos + 1 >= self.bytes.len() {
                return Err(format!("truncated 3 byte sequence at {}", self.pos as i32));
            }

            let second = self.bytes[self.pos] as u32;
            let third = self.bytes[self.pos + 1] as u32;

            self.pos += 2;

            return Ok((((lead & 0x0F) as u32) << 12) | ((second & 0x3F) << 6) | (third & 0x3F));
        }

        // Not a valid lead byte: one replacement character instead of the rest of the table
        Ok(0xFFFD)
    }

    fn next_unit(&mut self) -> Result<u32, String> {
        if self.pos >= self.bytes.len() {
            return Err(format!("unterminated string at {}", self.pos as i32));
        }

        let lead = self.bytes[self.pos];

        self.pos += 1;

        self.read_unit(lead)
    }

    /// Reads one MUTF-8 string, stopping at the NUL terminator or after `max_chars` UTF-16
    /// units. Surrogate pairs (CESU-8) are combined into one scalar; a lone surrogate becomes
    /// U+FFFD because Rust strings are UTF-8.
    fn mutf8_string(&mut self, max_chars: i32) -> Result<String, String> {
        let max_chars = if max_chars < 0 { 0 } else { max_chars as usize };
        let mut out = String::with_capacity(32);
        let mut units = 0usize;

        loop {
            let unit = self.next_unit()?;

            if unit == 0 {
                break;
            }

            if (0xD800..=0xDBFF).contains(&unit) {
                // Might be the high half of a CESU-8 pair: peek the next unit
                let saved = self.pos;
                let low = self.next_unit();

                match low {
                    Ok(next) if (0xDC00..=0xDFFF).contains(&next) => {
                        let scalar = 0x10000 + ((unit - 0xD800) << 10) + (next - 0xDC00);

                        out.push(char::from_u32(scalar).unwrap_or('\u{FFFD}'));
                        units += 2;
                    }
                    _ => {
                        self.pos = saved;
                        out.push('\u{FFFD}');
                        units += 1;
                    }
                }
            } else if (0xDC00..=0xDFFF).contains(&unit) {
                out.push('\u{FFFD}');
                units += 1;
            } else {
                out.push(char::from_u32(unit).unwrap_or('\u{FFFD}'));
                units += 1;
            }

            if units >= max_chars {
                break;
            }
        }

        Ok(out)
    }
}

// -------------------------------------------------------------------------------------------
// per-dex context
// -------------------------------------------------------------------------------------------

struct Ctx<'a> {
    bytes: &'a [u8],
    header: Header,
    limits: Limits,
    dex_name: String,
    api_refs: Vec<(String, Vec<String>)>,
    api_index: HashMap<String, usize>,
    notes: Vec<String>,
    note_dropped: u64,
    type_cache: HashMap<i32, String>,
    method_key_cache: HashMap<i32, String>,
    field_key_cache: HashMap<i32, String>,
    api_edges: i32,
    method_count: i32,
    field_count: i32,
    scanned_methods: i32,
    truncated: bool,
}

impl<'a> Ctx<'a> {
    fn new(bytes: &'a [u8], header: Header, limits: Limits, dex_name: String) -> Ctx<'a> {
        Ctx {
            bytes,
            header,
            limits,
            dex_name,
            api_refs: Vec::new(),
            api_index: HashMap::new(),
            notes: Vec::new(),
            note_dropped: 0,
            type_cache: HashMap::new(),
            method_key_cache: HashMap::new(),
            field_key_cache: HashMap::new(),
            api_edges: 0,
            method_count: 0,
            field_count: 0,
            scanned_methods: 0,
            truncated: false,
        }
    }

    fn add_note(&mut self, message: String) {
        if self.notes.len() >= MAX_PARSER_NOTES {
            self.note_dropped += 1;

            return;
        }

        let clipped: String = message.chars().take(MAX_NOTE_CHARS).collect();

        self.notes.push(clipped);
    }

    fn notes(&self) -> Vec<String> {
        if self.note_dropped == 0 {
            self.notes.clone()
        } else {
            let mut notes = self.notes.clone();

            notes.push(format!("{} more parser notes omitted", self.note_dropped));
            notes
        }
    }
}

// -------------------------------------------------------------------------------------------
// one dex: header -> tables -> class_defs -> class_data_item -> code_item
// -------------------------------------------------------------------------------------------

pub fn parse(bytes: &[u8], dex_name: &str, limits: &Limits, verify_checksum: bool) -> Result<Scan, String> {
    let header = parse_header(bytes)?;
    let mut ctx = Ctx::new(bytes, header.clone(), limits.clone(), dex_name.to_string());

    if header.file_size > bytes.len() as i32 {
        ctx.add_note(format!(
            "{}: file_size {} is larger than the {} bytes read",
            dex_name,
            header.file_size,
            bytes.len()
        ));
        ctx.truncated = true;
    }

    if verify_checksum && !has_valid_checksum(bytes) {
        ctx.add_note(format!("{}: adler32 checksum does not match", dex_name));
    }

    let declared_classes = header.class_defs_size;
    let class_count = if declared_classes < limits.max_classes {
        declared_classes
    } else {
        limits.max_classes
    };

    if declared_classes > class_count {
        ctx.truncated = true;
        ctx.add_note(format!(
            "{}: {} classes, reading the first {}",
            dex_name, declared_classes, class_count
        ));
    }

    let mut classes = Vec::with_capacity(class_count.clamp(0, 4096) as usize);
    let mut index: i32 = 0;

    while index < class_count {
        if let Some(info) = read_class_def(&mut ctx, index) {
            classes.push(info);
        }

        index += 1;
    }

    let notes = ctx.notes();
    let api_refs = std::mem::take(&mut ctx.api_refs);

    let string_count = header.string_ids_size;

    Ok(Scan {
        dex_name: dex_name.to_string(),
        header,
        classes,
        api_refs,
        method_count: ctx.method_count,
        field_count: ctx.field_count,
        string_count,
        truncated: ctx.truncated,
        notes,
    })
}

fn read_class_def(ctx: &mut Ctx, index: i32) -> Option<ClassInfo> {
    match read_class_def_inner(ctx, index) {
        Ok(info) => info,
        Err(error) => {
            let message = format!("{}: class #{} is malformed ({})", ctx.dex_name, index, error);

            ctx.add_note(message);
            ctx.truncated = true;

            None
        }
    }
}

fn read_class_def_inner(ctx: &mut Ctx, index: i32) -> Result<Option<ClassInfo>, String> {
    let bytes = ctx.bytes;
    let off = ctx.header.class_defs_off + index * 32;

    let class_index = read_int(bytes, off)?;
    let access_flags = read_int(bytes, off + 4)?;
    let super_index = read_int(bytes, off + 8)?;
    let source_index = read_int(bytes, off + 16)?;
    let class_data_off = read_int(bytes, off + 24)?;

    let java_name = match type_name(ctx, class_index)? {
        Some(name) => name,
        None => return Ok(None),
    };

    let superclass = if super_index == NO_INDEX {
        None
    } else {
        type_name(ctx, super_index)?
    };

    let source_file = if source_index == NO_INDEX {
        None
    } else {
        string_at(ctx, source_index)?
    };

    let dex_name = ctx.dex_name.clone();
    let mut data_off = class_data_off;
    let mut static_fields: i32 = 0;
    let mut instance_fields: i32 = 0;
    let mut direct_methods: i32 = 0;
    let mut virtual_methods: i32 = 0;
    let mut counts_read = false;
    let mut cursor_pos: Option<usize> = None;

    if data_off > 0 {
        if data_off >= bytes.len() as i32 {
            ctx.add_note(format!(
                "{}: {} has class_data_off {} outside the file",
                dex_name, java_name, data_off
            ));
            ctx.truncated = true;
            data_off = 0;
        } else {
            let mut cursor = Cursor::new(bytes);

            cursor.seek(data_off);

            let parsed = (|| -> Result<(i32, i32, i32, i32), String> {
                Ok((
                    cursor.uleb128()?,
                    cursor.uleb128()?,
                    cursor.uleb128()?,
                    cursor.uleb128()?,
                ))
            })();

            match parsed {
                Ok((parsed_static, parsed_instance, parsed_direct, parsed_virtual)) => {
                    let plausible = parsed_static >= 0
                        && parsed_instance >= 0
                        && parsed_direct >= 0
                        && parsed_virtual >= 0
                        && parsed_static <= MAX_CLASS_DATA_ENTRIES
                        && parsed_instance <= MAX_CLASS_DATA_ENTRIES
                        && parsed_direct <= MAX_CLASS_DATA_ENTRIES
                        && parsed_virtual <= MAX_CLASS_DATA_ENTRIES;

                    if plausible {
                        static_fields = parsed_static;
                        instance_fields = parsed_instance;
                        direct_methods = parsed_direct;
                        virtual_methods = parsed_virtual;
                        counts_read = true;
                        cursor_pos = Some(cursor.pos);
                    } else {
                        ctx.add_note(format!(
                            "{}: {} declares more members than a class can hold",
                            dex_name, java_name
                        ));
                        ctx.truncated = true;
                        data_off = 0;
                    }
                }
                Err(error) => {
                    ctx.add_note(format!(
                        "{}: {} has a malformed class_data_item ({})",
                        dex_name, java_name, error
                    ));
                    ctx.truncated = true;
                    data_off = 0;
                }
            }
        }
    }

    let method_count = direct_methods + virtual_methods;
    let field_count = static_fields + instance_fields;

    ctx.method_count += method_count;
    ctx.field_count += field_count;

    let info = ClassInfo {
        java_name: java_name.clone(),
        dex_name,
        access_flags,
        superclass,
        source_file,
        method_count,
        field_count,
        class_data_off: data_off,
    };

    if counts_read && data_off > 0 {
        if let Some(pos) = cursor_pos {
            if let Err(error) = scan_class_data(
                ctx,
                pos,
                &java_name,
                static_fields,
                instance_fields,
                direct_methods,
                virtual_methods,
            ) {
                ctx.add_note(format!(
                    "{}: {} has a malformed class_data_item ({})",
                    ctx.dex_name, java_name, error
                ));
                ctx.truncated = true;
            }
        }
    }

    Ok(Some(info))
}

fn scan_class_data(
    ctx: &mut Ctx,
    cursor_pos: usize,
    caller: &str,
    static_fields: i32,
    instance_fields: i32,
    direct_methods: i32,
    virtual_methods: i32,
) -> Result<(), String> {
    if ctx.method_count > ctx.limits.max_methods || ctx.field_count > ctx.limits.max_fields {
        ctx.truncated = true;

        return Ok(());
    }

    let mut cursor = Cursor::new(ctx.bytes);

    cursor.pos = cursor_pos;

    let mut slot: i32 = 0;
    let field_slots = static_fields + instance_fields;

    while slot < field_slots {
        cursor.uleb128()?; // field_idx_diff
        cursor.uleb128()?; // access flags
        slot += 1;
    }

    if !scan_method_bodies(ctx, &mut cursor, caller, direct_methods)? {
        return Ok(());
    }

    scan_method_bodies(ctx, &mut cursor, caller, virtual_methods)?;

    Ok(())
}

/// Returns false when the method budget ran out: the list stops mid-way and the caller has to
/// give up on the rest of the `class_data_item`.
fn scan_method_bodies(
    ctx: &mut Ctx,
    cursor: &mut Cursor,
    caller: &str,
    count: i32,
) -> Result<bool, String> {
    let mut slot: i32 = 0;

    while slot < count {
        cursor.uleb128()?; // method_idx_diff: index of the declared method, not used here
        cursor.uleb128()?; // access flags of the declaration
        let code_off = cursor.uleb128()?;

        if ctx.scanned_methods >= ctx.limits.max_methods {
            ctx.truncated = true;

            return Ok(false);
        }

        if code_off > 0 {
            ctx.scanned_methods += 1;

            scan_code(ctx, code_off, caller)?;
        }

        slot += 1;
    }

    Ok(true)
}

fn scan_code(ctx: &mut Ctx, code_off: i32, caller: &str) -> Result<(), String> {
    let bytes = ctx.bytes;

    if code_off <= 0 || code_off > bytes.len() as i32 - 16 {
        return Ok(());
    }

    let insns_size = read_int(bytes, code_off + 12)?;

    if insns_size <= 0 {
        return Ok(());
    }

    let insns_off = code_off + 16;
    let units = insns_size.min(ctx.limits.max_insns_per_method);

    if units <= 0 {
        return Ok(());
    }

    if insns_off as i64 + units as i64 * 2 > bytes.len() as i64 {
        return Ok(());
    }

    let mut index: i32 = 0;
    let mut steps: i32 = 0;
    let max_steps = units + 16;

    while index < units && steps < max_steps {
        steps += 1;

        let at = insns_off + index * 2;
        let unit = read_short(bytes, at)?;
        let opcode = (unit & 0xFF) as u8;

        if opcode == 0 {
            let payload = payload_units(bytes, insns_off, index, units)?;

            index += if payload > 0 { payload } else { 1 };

            continue;
        }

        if index + 1 < units {
            let reference: Option<String> = match opcode {
                0x6e..=0x72 | 0x74..=0x78 => {
                    let method_index = read_short(bytes, at + 2)?;

                    method_key(ctx, method_index)?
                }
                0x52..=0x6d => {
                    let field_index = read_short(bytes, at + 2)?;

                    field_key(ctx, field_index)?
                }
                0x1c | 0x1f | 0x20 | 0x22 | 0x23 | 0x24 | 0x25 => {
                    let type_index = read_short(bytes, at + 2)?;

                    type_name(ctx, type_index)?
                }
                _ => None,
            };

            if let Some(key) = reference {
                record(ctx, caller, &key);
            }
        }

        let width = insn_width(opcode);

        index += if width > 0 { width } else { 1 };
    }

    Ok(())
}

fn payload_units(bytes: &[u8], insns_off: i32, index: i32, units: i32) -> Result<i32, String> {
    if index + 3 >= units {
        return Ok(0);
    }

    match read_short(bytes, insns_off + index * 2)? {
        // packed-switch-payload: ident, size, first_key (2), targets (size * 2)
        0x0100 => {
            let size = read_short(bytes, insns_off + (index + 1) * 2)?;

            Ok(if size <= 0 { 0 } else { 4 + size * 2 })
        }
        // sparse-switch-payload: ident, size, keys (size * 2), targets (size * 2)
        0x0200 => {
            let size = read_short(bytes, insns_off + (index + 1) * 2)?;

            Ok(if size <= 0 { 0 } else { 2 + size * 4 })
        }
        // fill-array-data-payload: ident, element_width, size (4 bytes), then the data
        0x0300 => {
            let element_width = read_short(bytes, insns_off + (index + 1) * 2)?;
            let size = read_int(bytes, insns_off + (index + 2) * 2)?;

            if element_width <= 0 || size <= 0 {
                Ok(0)
            } else {
                let data_units = (element_width as i64 * size as i64 + 1) / 2;

                if data_units > units as i64 {
                    Ok(0)
                } else {
                    Ok((4 + data_units) as i32)
                }
            }
        }
        _ => Ok(0),
    }
}

fn record(ctx: &mut Ctx, caller: &str, key: &str) {
    if let Some(&index) = ctx.api_index.get(key) {
        let max_edges = ctx.limits.max_api_edges;
        let callers = &mut ctx.api_refs[index].1;

        if callers.len() < MAX_CALLERS_PER_KEY && ctx.api_edges < max_edges {
            if !callers.iter().any(|existing| existing == caller) {
                callers.push(caller.to_string());
                ctx.api_edges += 1;
            }
        }

        return;
    }

    if ctx.api_refs.len() as i32 >= ctx.limits.max_api_keys || ctx.api_edges >= ctx.limits.max_api_edges {
        ctx.truncated = true;

        return;
    }

    let index = ctx.api_refs.len();

    ctx.api_index.insert(key.to_string(), index);
    ctx.api_refs.push((key.to_string(), vec![caller.to_string()]));
    ctx.api_edges += 1;
}

// -------------------------------------------------------------------------------------------
// tables
// -------------------------------------------------------------------------------------------

fn string_at(ctx: &mut Ctx, index: i32) -> Result<Option<String>, String> {
    let header = &ctx.header;

    if index < 0 || index >= header.string_ids_size {
        return Ok(None);
    }

    if index >= ctx.limits.max_strings_per_dex {
        return Ok(None);
    }

    let bytes = ctx.bytes;
    let data_off = match read_int(bytes, header.string_ids_off + index * 4) {
        Ok(value) => value,
        Err(_) => return Ok(None),
    };

    if data_off <= 0 || data_off >= bytes.len() as i32 {
        return Ok(None);
    }

    let max_chars = ctx.limits.max_string_chars;
    let mut cursor = Cursor::new(bytes);

    cursor.seek(data_off);

    if cursor.uleb128().is_err() {
        return Ok(None);
    }

    Ok(cursor.mutf8_string(max_chars).ok())
}

/// `Ljava/lang/String;` -> `java.lang.String`, `[I` -> `int[]`.
fn java_name(descriptor: &str) -> String {
    let chars: Vec<char> = descriptor.chars().collect();
    let length = chars.len();
    let mut dimensions = 0usize;

    while dimensions < length && chars[dimensions] == '[' {
        dimensions += 1;
    }

    let base: String = if dimensions >= length {
        descriptor.to_string()
    } else {
        match chars[dimensions] {
            'L' => {
                if descriptor.ends_with(';') && length > dimensions + 2 {
                    chars[dimensions + 1..length - 1]
                        .iter()
                        .map(|&c| if c == '/' { '.' } else { c })
                        .collect()
                } else {
                    chars[dimensions..].iter().collect()
                }
            }
            'V' => "void".to_string(),
            'Z' => "boolean".to_string(),
            'B' => "byte".to_string(),
            'S' => "short".to_string(),
            'C' => "char".to_string(),
            'I' => "int".to_string(),
            'J' => "long".to_string(),
            'F' => "float".to_string(),
            'D' => "double".to_string(),
            _ => chars[dimensions..].iter().collect(),
        }
    };

    if dimensions == 0 {
        return base;
    }

    let suffix = dimensions.min(8);

    let mut out = base;

    for _ in 0..suffix {
        out.push_str("[]");
    }

    out
}

fn type_name(ctx: &mut Ctx, type_index: i32) -> Result<Option<String>, String> {
    if type_index < 0 || type_index >= ctx.header.type_ids_size {
        return Ok(None);
    }

    if let Some(cached) = ctx.type_cache.get(&type_index) {
        return Ok(Some(cached.clone()));
    }

    let string_index = read_int(ctx.bytes, ctx.header.type_ids_off + type_index * 4)?;
    let descriptor = match string_at(ctx, string_index)? {
        Some(value) => value,
        None => return Ok(None),
    };

    let name = java_name(&descriptor);

    if ctx.type_cache.len() < INDEX_CACHE_ENTRIES {
        ctx.type_cache.insert(type_index, name.clone());
    }

    Ok(Some(name))
}

/// `"owner#name"` of a method reference.
fn method_key(ctx: &mut Ctx, method_index: i32) -> Result<Option<String>, String> {
    if method_index < 0 || method_index >= ctx.header.method_ids_size {
        return Ok(None);
    }

    if let Some(cached) = ctx.method_key_cache.get(&method_index) {
        return Ok(Some(cached.clone()));
    }

    let off = ctx.header.method_ids_off + method_index * 8;
    let owner_index = read_short(ctx.bytes, off)?;
    let owner = match type_name(ctx, owner_index)? {
        Some(value) => value,
        None => return Ok(None),
    };
    let name_index = read_int(ctx.bytes, off + 4)?;
    let name = match string_at(ctx, name_index)? {
        Some(value) => value,
        None => return Ok(None),
    };
    let key = format!("{}#{}", owner, name);

    if ctx.method_key_cache.len() < INDEX_CACHE_ENTRIES {
        ctx.method_key_cache.insert(method_index, key.clone());
    }

    Ok(Some(key))
}

/// `"owner#name"` of a field reference.
fn field_key(ctx: &mut Ctx, field_index: i32) -> Result<Option<String>, String> {
    if field_index < 0 || field_index >= ctx.header.field_ids_size {
        return Ok(None);
    }

    if let Some(cached) = ctx.field_key_cache.get(&field_index) {
        return Ok(Some(cached.clone()));
    }

    let off = ctx.header.field_ids_off + field_index * 8;
    let owner_index = read_short(ctx.bytes, off)?;
    let owner = match type_name(ctx, owner_index)? {
        Some(value) => value,
        None => return Ok(None),
    };
    let name_index = read_int(ctx.bytes, off + 4)?;
    let name = match string_at(ctx, name_index)? {
        Some(value) => value,
        None => return Ok(None),
    };
    let key = format!("{}#{}", owner, name);

    if ctx.field_key_cache.len() < INDEX_CACHE_ENTRIES {
        ctx.field_key_cache.insert(field_index, key.clone());
    }

    Ok(Some(key))
}

// -------------------------------------------------------------------------------------------
// members of one class, on demand
// -------------------------------------------------------------------------------------------

pub fn parse_class_members(bytes: &[u8], class_data_off: i32, limits: &Limits) -> Result<Members, String> {
    let header = parse_header(bytes)?;

    if class_data_off <= 0 || class_data_off >= bytes.len() as i32 {
        return Err(format!(
            "class_data_off {} is outside the file",
            class_data_off
        ));
    }

    let mut ctx = Ctx::new(bytes, header, limits.clone(), "members".to_string());
    let mut cursor = Cursor::new(bytes);

    cursor.seek(class_data_off);

    let static_fields = cursor.uleb128()?;
    let instance_fields = cursor.uleb128()?;
    let direct_methods = cursor.uleb128()?;
    let virtual_methods = cursor.uleb128()?;

    if static_fields > MAX_CLASS_DATA_ENTRIES
        || instance_fields > MAX_CLASS_DATA_ENTRIES
        || direct_methods > MAX_CLASS_DATA_ENTRIES
        || virtual_methods > MAX_CLASS_DATA_ENTRIES
    {
        return Err("class_data_item declares more members than a class can hold".to_string());
    }

    let mut fields = Vec::new();
    let mut methods = Vec::new();
    let mut truncated = false;

    let mut field_index: i32 = 0;
    let mut slot: i32 = 0;

    while slot < static_fields {
        let diff = cursor.uleb128()?;
        let access = cursor.uleb128()?;

        field_index = field_index.wrapping_add(diff);

        if fields.len() as i32 >= limits.max_members_per_class {
            truncated = true;
        } else if let Some(info) = field_info(&mut ctx, field_index, access)? {
            fields.push(info);
        }

        slot += 1;
    }

    field_index = 0;
    slot = 0;

    while slot < instance_fields {
        let diff = cursor.uleb128()?;
        let access = cursor.uleb128()?;

        field_index = field_index.wrapping_add(diff);

        if fields.len() as i32 >= limits.max_members_per_class {
            truncated = true;
        } else if let Some(info) = field_info(&mut ctx, field_index, access)? {
            fields.push(info);
        }

        slot += 1;
    }

    let mut method_index: i32 = 0;
    slot = 0;

    while slot < direct_methods {
        let diff = cursor.uleb128()?;
        let access = cursor.uleb128()?;
        let code_off = cursor.uleb128()?;

        method_index = method_index.wrapping_add(diff);

        if methods.len() as i32 >= limits.max_members_per_class {
            truncated = true;
        } else if let Some(info) = method_info(&mut ctx, method_index, access, code_off)? {
            methods.push(info);
        }

        slot += 1;
    }

    method_index = 0;
    slot = 0;

    while slot < virtual_methods {
        let diff = cursor.uleb128()?;
        let access = cursor.uleb128()?;
        let code_off = cursor.uleb128()?;

        method_index = method_index.wrapping_add(diff);

        if methods.len() as i32 >= limits.max_members_per_class {
            truncated = true;
        } else if let Some(info) = method_info(&mut ctx, method_index, access, code_off)? {
            methods.push(info);
        }

        slot += 1;
    }

    Ok(Members {
        methods,
        fields,
        truncated,
    })
}

fn field_info(ctx: &mut Ctx, field_index: i32, access_flags: i32) -> Result<Option<FieldInfo>, String> {
    if field_index < 0 || field_index >= ctx.header.field_ids_size {
        return Ok(None);
    }

    let off = ctx.header.field_ids_off + field_index * 8;
    let owner_index = read_short(ctx.bytes, off)?;
    let type_index = read_short(ctx.bytes, off + 2)?;
    let name_index = read_int(ctx.bytes, off + 4)?;

    let owner = match type_name(ctx, owner_index)? {
        Some(value) => value,
        None => return Ok(None),
    };
    let field_type = match type_name(ctx, type_index)? {
        Some(value) => value,
        None => return Ok(None),
    };
    let name = match string_at(ctx, name_index)? {
        Some(value) => value,
        None => return Ok(None),
    };

    Ok(Some(FieldInfo {
        name,
        owner,
        r#type: field_type,
        access_flags,
    }))
}

fn method_info(
    ctx: &mut Ctx,
    method_index: i32,
    access_flags: i32,
    code_off: i32,
) -> Result<Option<MethodInfo>, String> {
    if method_index < 0 || method_index >= ctx.header.method_ids_size {
        return Ok(None);
    }

    let off = ctx.header.method_ids_off + method_index * 8;
    let owner_index = read_short(ctx.bytes, off)?;
    let proto_index = read_short(ctx.bytes, off + 2)?;
    let name_index = read_int(ctx.bytes, off + 4)?;

    let owner = match type_name(ctx, owner_index)? {
        Some(value) => value,
        None => return Ok(None),
    };
    let signature = match proto_signature(ctx, proto_index)? {
        Some(value) => value,
        None => return Ok(None),
    };
    let name = match string_at(ctx, name_index)? {
        Some(value) => value,
        None => return Ok(None),
    };

    Ok(Some(MethodInfo {
        name,
        owner,
        signature,
        access_flags,
        code_off,
    }))
}

/// `(int, java.lang.String) -> void`
fn proto_signature(ctx: &mut Ctx, proto_index: i32) -> Result<Option<String>, String> {
    if proto_index < 0 || proto_index >= ctx.header.proto_ids_size {
        return Ok(None);
    }

    let off = ctx.header.proto_ids_off + proto_index * 12;
    let return_index = read_int(ctx.bytes, off + 4)?;
    let return_type = match type_name(ctx, return_index)? {
        Some(value) => value,
        None => return Ok(None),
    };
    let parameters_off = read_int(ctx.bytes, off + 8)?;
    let mut parameters = String::new();

    if parameters_off > 0 && parameters_off <= ctx.bytes.len() as i32 - 4 {
        let size = read_int(ctx.bytes, parameters_off)?;

        if (0..=64).contains(&size)
            && parameters_off as i64 + 4 + size as i64 * 2 <= ctx.bytes.len() as i64
        {
            let mut index = 0;

            while index < size {
                let type_index = read_short(ctx.bytes, parameters_off + 4 + index * 2)?;
                let name = type_name(ctx, type_index)?.unwrap_or_else(|| "?".to_string());

                if !parameters.is_empty() {
                    parameters.push_str(", ");
                }

                parameters.push_str(&name);
                index += 1;
            }
        }
    }

    Ok(Some(format!("({}) -> {}", parameters, return_type)))
}

// -------------------------------------------------------------------------------------------
// string table: search and keyword scan
// -------------------------------------------------------------------------------------------

/// Walks the string_ids table decoding one string at a time and hands every string to `visit`
/// until it returns false or the budget runs out. Returns how many strings were decoded.
fn walk_strings<F>(bytes: &[u8], limits: &Limits, max_strings: i32, mut visit: F) -> Result<i32, String>
where
    F: FnMut(i32, &str) -> bool,
{
    let header = parse_header(bytes)?;
    let mut ctx = Ctx::new(bytes, header.clone(), limits.clone(), "strings".to_string());
    let mut count = header.string_ids_size.min(limits.max_strings_per_dex);

    if max_strings < count {
        count = max_strings;
    }

    let mut decoded = 0;
    let mut index: i32 = 0;

    while index < count {
        if let Some(value) = string_at(&mut ctx, index)? {
            decoded += 1;

            if !visit(index, &value) {
                break;
            }
        }

        index += 1;
    }

    Ok(decoded)
}

/// Finds every needle of `needles` in `value` (which is already known to be scanned the way
/// `DexNeedleSet` does: lowercased text, lowercase ASCII needles). Calls `on_hit` for every
/// occurrence, overlapping matches included.
fn scan_needles<F: FnMut(usize)>(
    value: &str,
    needles: &[String],
    buckets: &[Vec<usize>; 128],
    mut on_hit: F,
) {
    if value.is_ascii() {
        let bytes = value.as_bytes();
        let length = bytes.len();

        let mut start = 0;

        while start < length {
            let lowered = bytes[start].to_ascii_lowercase();

            if lowered < 128 {
                for &needle_index in &buckets[lowered as usize] {
                    let needle = needles[needle_index].as_bytes();

                    if start + needle.len() <= length {
                        let mut matched = true;

                        for offset in 0..needle.len() {
                            if bytes[start + offset].to_ascii_lowercase() != needle[offset] {
                                matched = false;

                                break;
                            }
                        }

                        if matched {
                            on_hit(needle_index);
                        }
                    }
                }
            }

            start += 1;
        }
    } else {
        // Same order as Kotlin: lowercase(Locale.ROOT) first, then scan the lowercased text
        let lowered = value.to_lowercase();
        let bytes = lowered.as_bytes();

        let mut start = 0;

        while start < bytes.len() {
            let head = bytes[start];

            if head < 128 {
                for &needle_index in &buckets[head as usize] {
                    if bytes[start..].starts_with(needles[needle_index].as_bytes()) {
                        on_hit(needle_index);
                    }
                }
            }

            start += 1;
        }
    }
}

/// Searches the string tables of one dex for the fixed keyword needles.
pub fn scan_strings(
    bytes: &[u8],
    needles: &[String],
    max_strings: i32,
    limits: &Limits,
) -> Result<StringScan, String> {
    // DexNeedleSet semantics: skip empty needles and needles whose first char is not ASCII;
    // exact duplicates are kept once
    let mut unique: Vec<String> = Vec::new();
    let mut seen: std::collections::HashSet<String> = std::collections::HashSet::new();
    let mut buckets: [Vec<usize>; 128] = std::array::from_fn(|_| Vec::new());

    for needle in needles {
        let Some(first) = needle.chars().next() else {
            continue;
        };

        if !first.is_ascii() {
            continue;
        }

        if !seen.insert(needle.clone()) {
            continue;
        }

        let index = unique.len();

        unique.push(needle.clone());
        buckets[first as usize].push(index);
    }

    if unique.is_empty() {
        return Ok(StringScan {
            decoded: 0,
            hits: Vec::new(),
        });
    }

    let mut counts = vec![0u32; unique.len()];
    let mut examples: Vec<Option<String>> = vec![None; unique.len()];
    let mut order: Vec<usize> = Vec::new();

    let decoded = walk_strings(bytes, limits, max_strings, |_, value| {
        scan_needles(value, &unique, &buckets, |needle_index| {
            if counts[needle_index] == 0 {
                order.push(needle_index);
                examples[needle_index] = Some(value.chars().take(EXAMPLE_LENGTH).collect());
            }

            counts[needle_index] = counts[needle_index].saturating_add(1);
        });

        true
    })?;

    let hits = order
        .into_iter()
        .map(|index| {
            (
                unique[index].clone(),
                counts[index],
                examples[index].take().unwrap_or_default(),
            )
        })
        .collect();

    Ok(StringScan { decoded, hits })
}

fn char_eq_ignore_case(a: char, b: char) -> bool {
    a == b || a.to_lowercase().eq(b.to_lowercase())
}

/// `String.contains(needle, ignoreCase = true)` semantics (per-character 1:1 folding).
fn contains_ignore_case(haystack: &str, needle: &str) -> bool {
    if needle.is_empty() {
        return true;
    }

    if haystack.is_ascii() && needle.is_ascii() {
        let haystack_bytes = haystack.as_bytes();
        let needle_bytes = needle.as_bytes();

        if haystack_bytes.len() < needle_bytes.len() {
            return false;
        }

        let mut start = 0;

        while start + needle_bytes.len() <= haystack_bytes.len() {
            if haystack_bytes[start..start + needle_bytes.len()].eq_ignore_ascii_case(needle_bytes) {
                return true;
            }

            start += 1;
        }

        return false;
    }

    let haystack_chars: Vec<char> = haystack.chars().collect();
    let needle_chars: Vec<char> = needle.chars().collect();

    if needle_chars.len() > haystack_chars.len() {
        return false;
    }

    let mut start = 0;

    while start + needle_chars.len() <= haystack_chars.len() {
        let mut matched = true;

        for (offset, needle_char) in needle_chars.iter().enumerate() {
            if !char_eq_ignore_case(haystack_chars[start + offset], *needle_char) {
                matched = false;

                break;
            }
        }

        if matched {
            return true;
        }

        start += 1;
    }

    false
}

/// Truncates to `max_length` UTF-16 units, like Kotlin's `String.take(n)`.
fn take_units(value: &str, max_length: i32) -> String {
    if max_length <= 0 {
        return String::new();
    }

    let units: Vec<u16> = value.encode_utf16().take(max_length as usize).collect();

    String::from_utf16_lossy(&units)
}

/// Searches the string tables of one dex by literal substring (case-insensitive) or by regular
/// expression, stopping at `max_results` matches.
pub fn search_strings(
    bytes: &[u8],
    query: &str,
    regex_mode: bool,
    ignore_case: bool,
    max_results: i32,
    max_length: i32,
    max_strings: i32,
    limits: &Limits,
) -> Result<SearchOutcome, String> {
    // Compile outside the walk so an unsupported pattern costs nothing
    let compiled = if regex_mode {
        match CompiledRegex::compile_units(&regex::to_units(query), ignore_case) {
            Ok(compiled) => Some(compiled),
            Err(error) => return Ok(SearchOutcome::RegexFallback(error.to_string())),
        }
    } else {
        None
    };

    let mut runner = Runner::new();
    let mut units: Vec<u16> = Vec::new();
    let mut matches: Vec<SearchMatch> = Vec::new();
    let mut budget_hit = false;
    let limit = if max_results < 1 { 1 } else { max_results };

    let decoded = walk_strings(bytes, limits, max_strings, |index, value| {
        let hit = match &compiled {
            Some(matcher) => {
                units.clear();
                regex::push_units(value, &mut units);

                match matcher.is_match(&units, &mut runner) {
                    Outcome::Matched => true,
                    Outcome::NoMatch => false,
                    Outcome::BudgetExceeded => {
                        budget_hit = true;

                        false
                    }
                }
            }
            None => contains_ignore_case(value, query),
        };

        if budget_hit {
            return false;
        }

        if hit {
            matches.push(SearchMatch {
                value: take_units(value, max_length),
                index,
            });

            if matches.len() as i32 >= limit {
                return false;
            }
        }

        true
    })?;

    if budget_hit {
        return Ok(SearchOutcome::RegexFallback(
            "the pattern exceeded the match work budget".to_string(),
        ));
    }

    Ok(SearchOutcome::Found(SearchResult { decoded, matches }))
}

// -------------------------------------------------------------------------------------------
// JSON
// -------------------------------------------------------------------------------------------

fn header_json(out: &mut String, header: &Header) {
    out.push_str("\"header\":{");
    out.push_str("\"magic\":");
    json_string(out, &header.magic);
    out.push_str(",\"version\":");
    json_string(out, &header.version);
    push_key_int(out, "checksum", header.checksum);
    push_key_int(out, "fileSize", header.file_size);
    push_key_int(out, "headerSize", header.header_size);
    push_key_int(out, "mapOff", header.map_off);
    push_key_int(out, "stringIdsSize", header.string_ids_size);
    push_key_int(out, "stringIdsOff", header.string_ids_off);
    push_key_int(out, "typeIdsSize", header.type_ids_size);
    push_key_int(out, "typeIdsOff", header.type_ids_off);
    push_key_int(out, "protoIdsSize", header.proto_ids_size);
    push_key_int(out, "protoIdsOff", header.proto_ids_off);
    push_key_int(out, "fieldIdsSize", header.field_ids_size);
    push_key_int(out, "fieldIdsOff", header.field_ids_off);
    push_key_int(out, "methodIdsSize", header.method_ids_size);
    push_key_int(out, "methodIdsOff", header.method_ids_off);
    push_key_int(out, "classDefsSize", header.class_defs_size);
    push_key_int(out, "classDefsOff", header.class_defs_off);
    out.push('}');
}

fn push_key_int(out: &mut String, key: &str, value: i32) {
    out.push(',');
    out.push('"');
    out.push_str(key);
    out.push_str("\":");
    out.push_str(&value.to_string());
}

fn push_key_bool(out: &mut String, key: &str, value: bool) {
    out.push(',');
    out.push('"');
    out.push_str(key);
    out.push_str("\":");
    out.push_str(if value { "true" } else { "false" });
}

fn push_key_opt_string(out: &mut String, key: &str, value: &Option<String>) {
    out.push(',');
    out.push('"');
    out.push_str(key);
    out.push_str("\":");
    match value {
        Some(text) => json_string(out, text),
        None => out.push_str("null"),
    }
}

pub fn error_to_json(message: &str) -> String {
    let mut out = String::new();

    out.push_str("{\"ok\":false,\"error\":");
    json_string(&mut out, message);
    out.push('}');

    out
}

fn fallback_to_json(message: &str) -> String {
    let mut out = String::new();

    out.push_str("{\"ok\":false,\"fallback\":true,\"error\":");
    json_string(&mut out, message);
    out.push('}');

    out
}

pub fn scan_to_json(scan: &Scan) -> String {
    let mut out = String::with_capacity(1024 + scan.classes.len() * 128);

    out.push_str("{\"ok\":true,\"scan\":{");
    out.push_str("\"dexName\":");
    json_string(&mut out, &scan.dex_name);
    out.push(',');
    header_json(&mut out, &scan.header);

    out.push_str(",\"classes\":[");

    for (index, class) in scan.classes.iter().enumerate() {
        if index > 0 {
            out.push(',');
        }

        out.push('{');
        out.push_str("\"javaName\":");
        json_string(&mut out, &class.java_name);
        push_key_int(&mut out, "accessFlags", class.access_flags);
        push_key_opt_string(&mut out, "superclass", &class.superclass);
        push_key_opt_string(&mut out, "sourceFile", &class.source_file);
        push_key_int(&mut out, "methodCount", class.method_count);
        push_key_int(&mut out, "fieldCount", class.field_count);
        push_key_int(&mut out, "classDataOff", class.class_data_off);
        out.push_str(",\"dexName\":");
        json_string(&mut out, &class.dex_name);
        out.push('}');
    }

    out.push_str("],\"apiRefs\":{");

    for (index, (key, callers)) in scan.api_refs.iter().enumerate() {
        if index > 0 {
            out.push(',');
        }

        json_string(&mut out, key);
        out.push_str(":[");

        for (caller_index, caller) in callers.iter().enumerate() {
            if caller_index > 0 {
                out.push(',');
            }

            json_string(&mut out, caller);
        }

        out.push(']');
    }

    out.push('}');
    push_key_int(&mut out, "methodCount", scan.method_count);
    push_key_int(&mut out, "fieldCount", scan.field_count);
    push_key_int(&mut out, "stringCount", scan.string_count);
    push_key_bool(&mut out, "truncated", scan.truncated);
    out.push_str(",\"notes\":[");

    for (index, note) in scan.notes.iter().enumerate() {
        if index > 0 {
            out.push(',');
        }

        json_string(&mut out, note);
    }

    out.push_str("]}}");

    out
}

pub fn members_to_json(members: &Members) -> String {
    let mut out = String::with_capacity(512 + (members.methods.len() + members.fields.len()) * 128);

    out.push_str("{\"ok\":true,\"members\":{\"methods\":[");

    for (index, method) in members.methods.iter().enumerate() {
        if index > 0 {
            out.push(',');
        }

        out.push_str("{\"name\":");
        json_string(&mut out, &method.name);
        out.push_str(",\"owner\":");
        json_string(&mut out, &method.owner);
        out.push_str(",\"signature\":");
        json_string(&mut out, &method.signature);
        push_key_int(&mut out, "accessFlags", method.access_flags);
        push_key_int(&mut out, "codeOff", method.code_off);
        out.push('}');
    }

    out.push_str("],\"fields\":[");

    for (index, field) in members.fields.iter().enumerate() {
        if index > 0 {
            out.push(',');
        }

        out.push_str("{\"name\":");
        json_string(&mut out, &field.name);
        out.push_str(",\"owner\":");
        json_string(&mut out, &field.owner);
        out.push_str(",\"type\":");
        json_string(&mut out, &field.r#type);
        push_key_int(&mut out, "accessFlags", field.access_flags);
        out.push('}');
    }

    out.push_str("],");
    out.push_str("\"truncated\":");
    out.push_str(if members.truncated { "true" } else { "false" });
    out.push_str("}}");

    out
}

pub fn string_scan_to_json(scan: &StringScan) -> String {
    let mut out = String::with_capacity(256 + scan.hits.len() * 128);

    out.push_str("{\"ok\":true,");
    out.push_str("\"decoded\":");
    out.push_str(&scan.decoded.to_string());
    out.push_str(",\"hits\":[");

    for (index, (needle, count, example)) in scan.hits.iter().enumerate() {
        if index > 0 {
            out.push(',');
        }

        out.push_str("{\"needle\":");
        json_string(&mut out, needle);
        out.push_str(",\"count\":");
        out.push_str(&count.to_string());
        out.push_str(",\"example\":");
        json_string(&mut out, example);
        out.push('}');
    }

    out.push_str("]}");

    out
}

pub fn search_to_json(result: &SearchResult) -> String {
    let mut out = String::with_capacity(256 + result.matches.len() * 96);

    out.push_str("{\"ok\":true,\"decoded\":");
    out.push_str(&result.decoded.to_string());
    out.push_str(",\"matches\":[");

    for (index, item) in result.matches.iter().enumerate() {
        if index > 0 {
            out.push(',');
        }

        out.push_str("{\"value\":");
        json_string(&mut out, &item.value);
        out.push_str(",\"index\":");
        out.push_str(&item.index.to_string());
        out.push('}');
    }

    out.push_str("]}");

    out
}

pub fn parse_json(bytes: &[u8], dex_name: &str, limits: &Limits, verify_checksum: bool) -> String {
    match parse(bytes, dex_name, limits, verify_checksum) {
        Ok(scan) => scan_to_json(&scan),
        Err(error) => error_to_json(&error),
    }
}

pub fn class_members_json(bytes: &[u8], class_data_off: i32, limits: &Limits) -> String {
    match parse_class_members(bytes, class_data_off, limits) {
        Ok(members) => members_to_json(&members),
        Err(error) => error_to_json(&error),
    }
}

pub fn scan_strings_json(bytes: &[u8], needles: &[String], max_strings: i32, limits: &Limits) -> String {
    match scan_strings(bytes, needles, max_strings, limits) {
        Ok(scan) => string_scan_to_json(&scan),
        Err(error) => error_to_json(&error),
    }
}

#[allow(clippy::too_many_arguments)]
pub fn search_strings_json(
    bytes: &[u8],
    query: &str,
    regex_mode: bool,
    ignore_case: bool,
    max_results: i32,
    max_length: i32,
    max_strings: i32,
    limits: &Limits,
) -> String {
    match search_strings(
        bytes,
        query,
        regex_mode,
        ignore_case,
        max_results,
        max_length,
        max_strings,
        limits,
    ) {
        Ok(SearchOutcome::Found(result)) => search_to_json(&result),
        Ok(SearchOutcome::RegexFallback(message)) => fallback_to_json(&message),
        Err(error) => error_to_json(&error),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Writes a minimal dex with a few strings, types, one proto, one field, one method and one
    /// class whose direct method has a `invoke-virtual` instruction referencing method 0.
    fn build_dex() -> Vec<u8> {
        fn u32le(out: &mut Vec<u8>, value: u32) {
            out.extend_from_slice(&value.to_le_bytes());
        }

        fn u16le(out: &mut Vec<u8>, value: u16) {
            out.extend_from_slice(&value.to_le_bytes());
        }

        fn uleb(out: &mut Vec<u8>, mut value: u32) {
            loop {
                let mut byte = (value & 0x7F) as u8;

                value >>= 7;

                if value != 0 {
                    byte |= 0x80;
                }

                out.push(byte);

                if value == 0 {
                    break;
                }
            }
        }

        let strings: Vec<&str> = vec![
            "Lcom/Example;",
            "Ljava/lang/Object;",
            "main",
            "V",
            "Ljava/lang/String;",
            "hello 世界",
        ];

        let mut dex: Vec<u8> = vec![0u8; HEADER_SIZE];
        let mut offsets: Vec<u32> = Vec::new();

        // string_ids table
        let string_ids_off = dex.len() as u32;

        for _ in 0..strings.len() {
            u32le(&mut dex, 0);
        }

        // type_ids: [0]=Lcom/Example;, [1]=Ljava/lang/Object;, [2]=Ljava/lang/String;, [3]=V
        let type_ids_off = dex.len() as u32;

        for string_index in [0u32, 1, 4, 3] {
            u32le(&mut dex, string_index);
        }

        // proto_ids: shorty_idx=0, return_type_idx=3 (V), parameters_off=0
        let proto_ids_off = dex.len() as u32;

        u32le(&mut dex, 0);
        u32le(&mut dex, 3);
        u32le(&mut dex, 0);

        // field_ids: class=0, type=2, name=2
        let field_ids_off = dex.len() as u32;

        u16le(&mut dex, 0);
        u16le(&mut dex, 2);
        u32le(&mut dex, 2);

        // method_ids: class=0, proto=0, name=2
        let method_ids_off = dex.len() as u32;

        u16le(&mut dex, 0);
        u16le(&mut dex, 0);
        u32le(&mut dex, 2);

        // class_defs: class=0, access=1, superclass=1, interfaces=0, source=-1, annotations=0,
        // class_data_off, static_values=0
        let class_defs_off = dex.len() as u32;

        for _ in 0..8 {
            u32le(&mut dex, 0);
        }

        // code_item for the method: registers=1, ins=0, outs=1, tries=0, debug=0, insns_size=3
        // aligned to 4
        while dex.len() % 4 != 0 {
            dex.push(0);
        }

        let code_off = dex.len() as u32;

        u16le(&mut dex, 1);
        u16le(&mut dex, 0);
        u16le(&mut dex, 1);
        u16le(&mut dex, 0);
        u32le(&mut dex, 0);
        u32le(&mut dex, 3);
        // invoke-virtual {v0}, method@0 (0x6e, 35c)
        u16le(&mut dex, 0x6e | (1 << 12));
        u16le(&mut dex, 0);
        u16le(&mut dex, 0);

        // class_data_item: static=0, instance=0, direct=1, virtual=0
        let class_data_off = dex.len() as u32;

        uleb(&mut dex, 0);
        uleb(&mut dex, 0);
        uleb(&mut dex, 1);
        uleb(&mut dex, 0);
        uleb(&mut dex, 0); // method_idx_diff
        uleb(&mut dex, 1); // access flags
        uleb(&mut dex, code_off);

        // string_data_items
        for value in strings.iter() {
            offsets.push(dex.len() as u32);

            let units = value.encode_utf16().count() as u32;

            uleb(&mut dex, units);

            for unit in value.encode_utf16() {
                match unit {
                    0 => dex.extend_from_slice(&[0xC0, 0x80]),
                    1..=0x7F => dex.push(unit as u8),
                    0x80..=0x7FF => {
                        dex.push((0xC0 | (unit >> 6)) as u8);
                        dex.push((0x80 | (unit & 0x3F)) as u8);
                    }
                    _ => {
                        dex.push((0xE0 | (unit >> 12)) as u8);
                        dex.push((0x80 | ((unit >> 6) & 0x3F)) as u8);
                        dex.push((0x80 | (unit & 0x3F)) as u8);
                    }
                }
            }

            dex.push(0);
        }

        let endian = ENDIAN_CONSTANT.to_le_bytes();
        let version = b"035";

        dex[0..4].copy_from_slice(b"dex\n");
        dex[4..7].copy_from_slice(version);
        dex[7] = 0;

        let total_length = dex.len() as u32;

        dex[0x20..0x24].copy_from_slice(&total_length.to_le_bytes());
        dex[0x24..0x28].copy_from_slice(&(HEADER_SIZE as u32).to_le_bytes());
        dex[0x28..0x2C].copy_from_slice(&endian);
        dex[0x34..0x38].copy_from_slice(&0u32.to_le_bytes());
        dex[0x38..0x3C].copy_from_slice(&(strings.len() as u32).to_le_bytes());
        dex[0x3C..0x40].copy_from_slice(&string_ids_off.to_le_bytes());
        dex[0x40..0x44].copy_from_slice(&4u32.to_le_bytes());
        dex[0x44..0x48].copy_from_slice(&type_ids_off.to_le_bytes());
        dex[0x48..0x4C].copy_from_slice(&1u32.to_le_bytes());
        dex[0x4C..0x50].copy_from_slice(&proto_ids_off.to_le_bytes());
        dex[0x50..0x54].copy_from_slice(&1u32.to_le_bytes());
        dex[0x54..0x58].copy_from_slice(&field_ids_off.to_le_bytes());
        dex[0x58..0x5C].copy_from_slice(&1u32.to_le_bytes());
        dex[0x5C..0x60].copy_from_slice(&method_ids_off.to_le_bytes());
        dex[0x60..0x64].copy_from_slice(&1u32.to_le_bytes());
        dex[0x64..0x68].copy_from_slice(&class_defs_off.to_le_bytes());

        // patch string_ids offsets
        for (index, offset) in offsets.iter().enumerate() {
            let at = string_ids_off as usize + index * 4;

            dex[at..at + 4].copy_from_slice(&offset.to_le_bytes());
        }

        // patch class_defs
        let at = class_defs_off as usize;

        dex[at..at + 4].copy_from_slice(&0u32.to_le_bytes()); // class_idx
        dex[at + 4..at + 8].copy_from_slice(&1u32.to_le_bytes()); // access
        dex[at + 8..at + 12].copy_from_slice(&1u32.to_le_bytes()); // superclass
        dex[at + 12..at + 16].copy_from_slice(&0u32.to_le_bytes()); // interfaces_off
        dex[at + 16..at + 20].copy_from_slice(&0xFFFF_FFFFu32.to_le_bytes()); // source_file_idx
        dex[at + 20..at + 24].copy_from_slice(&0u32.to_le_bytes()); // annotations_off
        dex[at + 24..at + 28].copy_from_slice(&class_data_off.to_le_bytes());
        dex[at + 28..at + 32].copy_from_slice(&0u32.to_le_bytes()); // static_values_off

        let checksum = adler32(&dex[CHECKSUM_COVERED_FROM..]) as u32;

        dex[0x08..0x0C].copy_from_slice(&checksum.to_le_bytes());

        dex
    }

    fn limits() -> Limits {
        Limits::default()
    }

    #[test]
    fn parses_header_and_validates_checksum() {
        let dex = build_dex();

        let header = parse_header(&dex).unwrap();

        assert_eq!(header.version, "035");
        assert_eq!(header.file_size as usize, dex.len());
        assert_eq!(header.string_ids_size, 6);
        assert_eq!(header.class_defs_size, 1);
        assert!(has_valid_checksum(&dex));

        let mut corrupted = dex.clone();

        corrupted[0x70] ^= 0xFF;

        assert!(!has_valid_checksum(&corrupted));
    }

    #[test]
    fn rejects_bad_magic_and_truncated_files() {
        assert!(parse_header(b"not a dex").unwrap_err().contains("only"));

        let mut dex = build_dex();

        dex[0] = b'x';

        assert!(parse_header(&dex).unwrap_err().contains("bad magic"));
    }

    #[test]
    fn parses_classes_and_api_references() {
        let dex = build_dex();
        let scan = parse(&dex, "classes.dex", &limits(), true).unwrap();

        assert_eq!(scan.classes.len(), 1);

        let class = &scan.classes[0];

        assert_eq!(class.java_name, "com.Example");
        assert_eq!(class.superclass.as_deref(), Some("java.lang.Object"));
        assert_eq!(class.method_count, 1);
        assert_eq!(class.field_count, 0);
        assert!(!scan.truncated);

        assert_eq!(scan.api_refs.len(), 1);
        assert_eq!(scan.api_refs[0].0, "com.Example#main");
        assert_eq!(scan.api_refs[0].1, vec!["com.Example".to_string()]);
    }

    #[test]
    fn reads_class_members_on_demand() {
        let dex = build_dex();
        let scan = parse(&dex, "classes.dex", &limits(), false).unwrap();
        let members = parse_class_members(&dex, scan.classes[0].class_data_off, &limits()).unwrap();

        assert_eq!(members.methods.len(), 1);
        assert_eq!(members.methods[0].name, "main");
        assert_eq!(members.methods[0].owner, "com.Example");
        assert_eq!(members.methods[0].signature, "() -> void");
        assert!(members.fields.is_empty());
        assert!(!members.truncated);
    }

    #[test]
    fn scans_strings_for_keywords_and_decodes_utf16() {
        let dex = build_dex();
        let needles = vec!["main".to_string(), "世界".to_string(), "absent".to_string()];

        let scan = scan_strings(&dex, &needles, 100, &limits()).unwrap();

        assert_eq!(scan.decoded, 6);

        let main = scan.hits.iter().find(|(needle, _, _)| needle == "main").unwrap();

        assert_eq!(main.1, 1);
        assert_eq!(main.2, "main");

        // non-ASCII needle is skipped by the ASCII-first-char bucket rule, like DexNeedleSet
        assert!(scan.hits.iter().all(|(needle, _, _)| needle != "世界"));
    }

    #[test]
    fn searches_strings_by_contains_and_regex() {
        let dex = build_dex();

        let outcome = search_strings(&dex, "EXAMPLE", false, true, 10, 64, 100, &limits()).unwrap();

        match outcome {
            SearchOutcome::Found(result) => {
                assert_eq!(result.matches.len(), 1);
                assert_eq!(result.matches[0].value, "Lcom/Example;");
                assert_eq!(result.matches[0].index, 0);
            }
            _ => panic!("expected found"),
        }

        let outcome = search_strings(&dex, "hello\\s+世.", true, true, 10, 64, 100, &limits()).unwrap();

        match outcome {
            SearchOutcome::Found(result) => {
                assert_eq!(result.matches.len(), 1);
                assert_eq!(result.matches[0].value, "hello 世界");
            }
            _ => panic!("expected regex match"),
        }

        let outcome = search_strings(&dex, "(a+)\\1", true, true, 10, 64, 100, &limits()).unwrap();

        match outcome {
            SearchOutcome::RegexFallback(_) => {}
            _ => panic!("expected fallback for a pattern the linear engine rejects"),
        }
    }

    #[test]
    fn respects_class_limit_and_flags_truncated() {
        let dex = build_dex();
        let mut small = limits();

        small.max_classes = 0;

        let scan = parse(&dex, "classes.dex", &small, false).unwrap();

        assert!(scan.classes.is_empty());
        assert!(scan.truncated);
    }

    #[test]
    fn malformed_class_data_is_noted_not_fatal() {
        let mut dex = build_dex();
        let scan = parse(&dex, "classes.dex", &limits(), false).unwrap();
        let class_data_off = scan.classes[0].class_data_off as usize;

        // Break the class_data_item: all four counts are 0xFF (leb128 longer than five bytes)
        for byte in dex[class_data_off..class_data_off + 8].iter_mut() {
            *byte = 0xFF;
        }

        let corr = parse(&dex, "classes.dex", &limits(), false).unwrap();

        assert_eq!(corr.classes.len(), 1);
        assert!(corr.truncated);
        assert!(corr.notes.iter().any(|note| note.contains("class_data")));
    }

    #[test]
    fn utf16_helpers_match_kotlin_semantics() {
        let outcome = search_strings(&build_dex(), "hello", false, true, 10, 5, 100, &limits()).unwrap();

        match outcome {
            SearchOutcome::Found(result) => assert_eq!(result.matches[0].value, "hello"),
            _ => panic!("expected match"),
        }

        assert!(contains_ignore_case("Straße", "STRA"));
        assert!(!contains_ignore_case("abc", "abcd"));
    }
}
