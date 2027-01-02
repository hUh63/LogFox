//! Native ProGuard/R8 mapping index and stack-trace retracer.
//!
//! Mirrors `feature/crashes/impl/.../retrace/ProguardRetrace.kt` exactly, including its
//! offsets, overload selection, CRLF handling and header rewriting. A real mapping file for a
//! large app has around a million methods: the Kotlin parser allocates a `BufferedReader` line
//! plus several substrings per method and keeps ~52 bytes per method on the JVM heap. Parsing
//! bytes straight from the file into a compact native table avoids both the per-line garbage
//! and the GC pressure, while `retrace` runs on UTF-16 code units so JNI needs one `memcpy`
//! of the input and one `NewString` of the output (lossless for supplementary characters).
//!
//! Mapping files are required to be ASCII. Any non-ASCII byte, bare CR line terminator or
//! overlong line makes [`parse_file`] return [`ParseError::Unsupported`], and the Kotlin side
//! falls back to its full-fidelity parser. Java identifiers in real ProGuard/R8 maps are ASCII.

use std::collections::HashMap;
use std::fs::File;
use std::io::{BufRead, BufReader};

const MAX_LINE_BYTES: usize = 4 * 1024 * 1024;
const MAX_NAME_BYTES: usize = 64 * 1024;
const MAX_METHODS: usize = 6_000_000;

#[derive(Clone, Copy)]
struct Method {
    obf_name: u32,
    original_name: u32,
    source_start: i32,
    source_end: i32,
    obf_start: i32,
    obf_end: i32,
}

struct ClassInfo {
    original_name: String,
    methods: Vec<Method>,
}

pub struct ProguardMapping {
    classes: HashMap<String, ClassInfo>,
    names: Vec<String>,
    name_ids: HashMap<String, u32>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ParseError {
    NotAMapping,
    TooManyMethods(usize),
    Unsupported,
    Io,
}

impl ProguardMapping {
    fn new() -> Self {
        Self {
            classes: HashMap::with_capacity(8192),
            names: Vec::with_capacity(4096),
            name_ids: HashMap::with_capacity(4096),
        }
    }

    fn intern(&mut self, name: &[u8]) -> Option<u32> {
        let text = std::str::from_utf8(name).ok()?;

        if let Some(&id) = self.name_ids.get(text) {
            return Some(id);
        }

        if self.names.len() >= u32::MAX as usize {
            return None;
        }

        let id = self.names.len() as u32;
        let owned = text.to_owned();
        self.name_ids.insert(owned.clone(), id);
        self.names.push(owned);
        Some(id)
    }

    /// `com.example.Foo -> a.b.c:` — returns the obfuscated key for subsequent method lines.
    fn parse_class_header(&mut self, line: &[u8]) -> Option<String> {
        let end = if line.last() == Some(&b'\r') {
            line.len() - 1
        } else {
            line.len()
        };

        if end == 0 || line[end - 1] != b':' {
            return None;
        }

        let arrow = find_last_subsequence(&line[..end - 1], b" -> ")?;

        if arrow == 0 {
            return None;
        }

        let original = trim_ascii_whitespace(&line[..arrow]);
        let obfuscated = trim_ascii_whitespace(&line[arrow + 4..end - 1]);

        if original.is_empty() || obfuscated.is_empty() {
            return None;
        }

        let obfuscated_id = self.intern(obfuscated)?;
        let obfuscated_key = self.names[obfuscated_id as usize].clone();
        let original_name = std::str::from_utf8(original).ok()?.to_owned();

        self.classes.insert(
            obfuscated_key.clone(),
            ClassInfo {
                original_name,
                methods: Vec::new(),
            },
        );

        Some(obfuscated_key)
    }

    fn parse_method(&mut self, line: &[u8], class_key: &str) -> Option<()> {
        let mut index = 0;

        while index < line.len() && (line[index] == b' ' || line[index] == b'\t') {
            index += 1;
        }

        let (source_start, after) = read_ascii_int(line, index)?;
        index = after;

        if line.get(index) != Some(&b':') {
            return None;
        }

        index += 1;
        let (source_end, after) = read_ascii_int(line, index)?;
        index = after;

        if line.get(index) != Some(&b':') {
            return None;
        }

        index += 1;
        let signature_start = index;
        let arrow = find_last_subsequence(line, b" -> ")?;

        if arrow < signature_start {
            return None;
        }

        let obfuscated = trim_ascii_whitespace(&line[arrow + 4..]);

        if obfuscated.is_empty() {
            return None;
        }

        let mut signature_end = arrow;
        let mut obf_start = -1;
        let mut obf_end = -1;

        if let Some(last_colon) = line[..arrow].iter().rposition(|&b| b == b':') {
            if let Some(second_last_colon) = line[..last_colon].iter().rposition(|&b| b == b':') {
                if last_colon > signature_start && second_last_colon > signature_start {
                    if let (Some(start), Some(end)) = (
                        parse_ascii_i32(&line[second_last_colon + 1..last_colon]),
                        parse_ascii_i32(&line[last_colon + 1..arrow]),
                    ) {
                        obf_start = start.min(end);
                        obf_end = start.max(end);
                        signature_end = second_last_colon;
                    }
                }
            }
        }

        if signature_end <= signature_start {
            return None;
        }

        let signature = trim_ascii_whitespace(&line[signature_start..signature_end]);
        let paren = signature.iter().rposition(|&b| b == b'(')?;

        if paren == 0 {
            return None;
        }

        let before_paren = trim_ascii_whitespace(&signature[..paren]);
        let original_name = match before_paren.iter().rposition(|&b| b == b' ') {
            Some(space) => &before_paren[space + 1..],
            None => before_paren,
        };

        if original_name.is_empty() {
            return None;
        }

        let obf_id = self.intern(obfuscated)?;
        let original_id = self.intern(original_name)?;

        self.classes.get_mut(class_key)?.methods.push(Method {
            obf_name: obf_id,
            original_name: original_id,
            source_start: source_start.min(source_end),
            source_end: source_start.max(source_end),
            obf_start,
            obf_end,
        });

        Some(())
    }

    fn retrace_line(&self, units: &[u16]) -> Option<Vec<u16>> {
        if let Some(frame) = self.retrace_frame(units) {
            return Some(frame);
        }

        self.retrace_header(units)
    }

    fn retrace_frame(&self, units: &[u16]) -> Option<Vec<u16>> {
        // `^(\s*)at\s+([^\s(]+)\((.*)\)\s*$` (Java \s = ASCII whitespace).
        let indent_end = skip_whitespace(units, 0);
        let after_at = eq_utf16_ascii(units, indent_end, b"at")?;
        let qualified_start = skip_whitespace(units, after_at);

        if qualified_start == after_at {
            return None;
        }

        let mut qualified_end = qualified_start;

        while qualified_end < units.len()
            && !is_whitespace(units[qualified_end])
            && units[qualified_end] != b'(' as u16
        {
            qualified_end += 1;
        }

        if qualified_end == qualified_start || units.get(qualified_end) != Some(&(b'(' as u16)) {
            return None;
        }

        let location_start = qualified_end + 1;
        let mut last_non_ws = units.len();

        while last_non_ws > location_start && is_whitespace(units[last_non_ws - 1]) {
            last_non_ws -= 1;
        }

        if last_non_ws == 0 || units[last_non_ws - 1] != b')' as u16 {
            return None;
        }

        let location = &units[location_start..last_non_ws - 1];
        let qualified = &units[qualified_start..qualified_end];
        let dot = qualified.iter().rposition(|&u| u == b'.' as u16)?;
        let obf_class = ascii_units_to_string(&qualified[..dot])?;
        let obf_method = ascii_units_to_string(&qualified[dot + 1..])?;

        let info = self.classes.get(&obf_class)?;
        let line_number = trailing_line_number(location);
        let index = pick_index(self, &info.methods, &obf_method, line_number)?;
        let method = info.methods[index];
        let original_line = original_line_number(method, line_number);

        let source: Vec<u16> = match original_line {
            None => location.to_vec(),
            Some(line) => {
                let mut simple = info.original_name.as_str();

                if let Some(dot) = simple.rfind('.') {
                    simple = &simple[dot + 1..];
                }

                if let Some(dollar) = simple.find('$') {
                    simple = &simple[..dollar];
                }

                let mut source = Vec::with_capacity(simple.len() + 16);
                source.extend(simple.encode_utf16());
                source.extend(".java:".encode_utf16());
                source.extend(line.to_string().encode_utf16());
                source
            }
        };

        let mut out = Vec::with_capacity(units.len() + 64);
        out.extend_from_slice(&units[..indent_end]);
        out.extend("at ".encode_utf16());
        out.extend(info.original_name.encode_utf16());
        out.push(b'.' as u16);
        out.extend(self.names[method.original_name as usize].encode_utf16());
        out.push(b'(' as u16);
        out.extend_from_slice(&source);
        out.push(b')' as u16);
        Some(out)
    }

    fn retrace_header(&self, units: &[u16]) -> Option<Vec<u16>> {
        // `^(\s*(?:Caused by:\s*|Suppressed:\s*)?)([A-Za-z_$][\w$.]*)(:.*)?$`
        let ws_start = skip_whitespace(units, 0);

        let mut best: Option<(usize, usize)> = None;

        for label in [b"Caused by:" as &[u8], b"Suppressed:" as &[u8]] {
            if let Some(after_label) = eq_utf16_ascii(units, ws_start, label) {
                let class_start = skip_whitespace(units, after_label);

                if class_start > after_label {
                    best = Some((class_start, ws_start));
                    break;
                }
            }
        }

        let (class_start, _) = best.unwrap_or((ws_start, ws_start));

        if class_start >= units.len() || !is_header_class_start(units[class_start]) {
            return None;
        }

        let mut class_end = class_start + 1;

        while class_end < units.len() && is_header_class_char(units[class_end]) {
            class_end += 1;
        }

        if class_end < units.len() && units[class_end] != b':' as u16 {
            return None;
        }

        let obf_class = ascii_units_to_string(&units[class_start..class_end])?;
        let info = self.classes.get(&obf_class)?;

        let mut out = Vec::with_capacity(units.len() + 64);
        out.extend_from_slice(&units[..class_start]);
        out.extend(info.original_name.encode_utf16());
        out.extend_from_slice(&units[class_end..]);
        Some(out)
    }

    pub fn retrace(&self, units: &[u16]) -> Vec<u16> {
        let mut out = Vec::with_capacity(units.len() + 256);
        let mut start = 0;

        while start <= units.len() {
            match units[start..].iter().position(|&u| u == b'\n' as u16) {
                None => {
                    if let Some(line) = self.retrace_line(&units[start..]) {
                        out.extend_from_slice(&line);
                    } else {
                        out.extend_from_slice(&units[start..]);
                    }
                    break;
                }
                Some(relative) => {
                    let newline = start + relative;

                    if let Some(line) = self.retrace_line(&units[start..newline]) {
                        out.extend_from_slice(&line);
                    } else {
                        out.extend_from_slice(&units[start..newline]);
                    }

                    out.push(b'\n' as u16);
                    start = newline + 1;
                }
            }
        }

        out
    }
}

/// Streams a ProGuard/R8 mapping file straight from disk into a compact native index.
pub fn parse_file(path: &str, max_methods: usize) -> Result<ProguardMapping, ParseError> {
    let file = File::open(path).map_err(|_| ParseError::Io)?;
    let mut reader = BufReader::with_capacity(256 * 1024, file);
    let mut mapping = ProguardMapping::new();
    let mut current = String::new();
    let mut has_class = false;
    let mut methods = 0usize;
    let mut line = Vec::with_capacity(512);
    let limit = max_methods.min(MAX_METHODS);

    loop {
        line.clear();
        let read = reader
            .read_until(b'\n', &mut line)
            .map_err(|_| ParseError::Io)?;

        if read == 0 {
            break;
        }

        if line.len() > MAX_LINE_BYTES {
            return Err(ParseError::Unsupported);
        }

        // BufferedReader.readLine() consumes \n, \r\n and bare \r. Only the first two are
        // safe to reproduce while splitting on \n; a bare \r needs the Kotlin fallback.
        if line.last() == Some(&b'\n') {
            line.pop();
            if line.last() == Some(&b'\r') {
                line.pop();
            }
        }

        if line.iter().any(|&b| b >= 0x80 || b == b'\r') {
            return Err(ParseError::Unsupported);
        }

        if is_blank(&line) {
            continue;
        }

        if line[0] != b' ' && line[0] != b'\t' {
            has_class = match mapping.parse_class_header(&line) {
                Some(key) => {
                    current = key;
                    true
                }
                None => {
                    current.clear();
                    false
                }
            };
            continue;
        }

        if !has_class {
            continue;
        }

        if mapping.parse_method(&line, &current).is_some() {
            methods += 1;

            if methods > limit {
                return Err(ParseError::TooManyMethods(limit));
            }
        }
    }

    if mapping.classes.is_empty() {
        return Err(ParseError::NotAMapping);
    }

    Ok(mapping)
}

fn is_blank(line: &[u8]) -> bool {
    line.iter().all(|&b| {
        matches!(
            b,
            b' ' | b'\t' | b'\n' | 0x0B | 0x0C | b'\r' | 0x1C..=0x1F
        )
    })
}

fn trim_ascii_whitespace(mut bytes: &[u8]) -> &[u8] {
    while let Some(&first) = bytes.first() {
        if is_blank(&[first]) {
            bytes = &bytes[1..];
        } else {
            break;
        }
    }

    while let Some(&last) = bytes.last() {
        if is_blank(&[last]) {
            bytes = &bytes[..bytes.len() - 1];
        } else {
            break;
        }
    }

    bytes
}

/// Mirrors Kotlin's `readInt`: up to 9 ASCII digits, so the value always fits an i32.
fn read_ascii_int(bytes: &[u8], from: usize) -> Option<(i32, usize)> {
    let mut index = from;
    let mut value = 0i32;

    while index < bytes.len() && bytes[index].is_ascii_digit() {
        value = value * 10 + (bytes[index] - b'0') as i32;
        index += 1;

        if index - from > 9 {
            return None;
        }
    }

    if index == from {
        return None;
    }

    Some((value, index))
}

/// Mirrors Kotlin's `String.toIntOrNull()` on ASCII input.
fn parse_ascii_i32(bytes: &[u8]) -> Option<i32> {
    let mut index = 0;
    let mut negative = false;

    if let Some(&first) = bytes.first() {
        if first == b'+' {
            index = 1;
        } else if first == b'-' {
            negative = true;
            index = 1;
        }
    }

    if index >= bytes.len() {
        return None;
    }

    let mut value = 0i64;

    for &byte in &bytes[index..] {
        if !byte.is_ascii_digit() {
            return None;
        }
        value = value * 10 + (byte - b'0') as i64;
        if value > i32::MAX as i64 + if negative { 1 } else { 0 } {
            return None;
        }
    }

    if negative {
        Some((-value) as i32)
    } else {
        Some(value as i32)
    }
}

fn find_last_subsequence(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() || haystack.len() < needle.len() {
        return None;
    }

    for start in (0..=haystack.len() - needle.len()).rev() {
        if &haystack[start..start + needle.len()] == needle {
            return Some(start);
        }
    }

    None
}

fn pick_index(
    mapping: &ProguardMapping,
    methods: &[Method],
    obf_method: &str,
    line_number: Option<i32>,
) -> Option<usize> {
    if methods.is_empty() {
        return None;
    }

    match line_number {
        None => {
            let mut fallback = None;

            for (index, method) in methods.iter().enumerate() {
                if mapping.names[method.obf_name as usize] != obf_method {
                    continue;
                }

                if method.obf_start < 0 {
                    return Some(index);
                }

                if fallback.is_none() {
                    fallback = Some(index);
                }
            }

            fallback
        }
        Some(number) => {
            // Inlined frames carry the obfuscated range; match that one first.
            for (index, method) in methods.iter().enumerate() {
                if mapping.names[method.obf_name as usize] != obf_method {
                    continue;
                }

                if method.obf_start >= 0 && number >= method.obf_start && number <= method.obf_end {
                    return Some(index);
                }
            }

            // ProGuard does not renumber lines, so the obfuscated line is also a source line.
            for (index, method) in methods.iter().enumerate() {
                if mapping.names[method.obf_name as usize] != obf_method {
                    continue;
                }

                if number >= method.source_start && number <= method.source_end {
                    return Some(index);
                }
            }

            None
        }
    }
}

fn original_line_number(method: Method, line_number: Option<i32>) -> Option<i32> {
    let number = line_number?;

    if method.obf_start >= 0 && number >= method.obf_start && number <= method.obf_end {
        Some(method.source_start + (number - method.obf_start))
    } else {
        Some(number)
    }
}

#[inline]
fn is_whitespace(unit: u16) -> bool {
    matches!(unit, 0x20 | 0x09 | 0x0A | 0x0B | 0x0C | 0x0D)
}

fn skip_whitespace(units: &[u16], mut index: usize) -> usize {
    while index < units.len() && is_whitespace(units[index]) {
        index += 1;
    }
    index
}

fn eq_utf16_ascii(units: &[u16], from: usize, ascii: &[u8]) -> Option<usize> {
    if from + ascii.len() > units.len() {
        return None;
    }

    for (offset, &byte) in ascii.iter().enumerate() {
        if units[from + offset] != byte as u16 {
            return None;
        }
    }

    Some(from + ascii.len())
}

fn ascii_units_to_string(units: &[u16]) -> Option<String> {
    if units.len() > MAX_NAME_BYTES {
        return None;
    }

    let mut bytes = Vec::with_capacity(units.len());

    for &unit in units {
        if unit >= 0x80 {
            return None;
        }
        bytes.push(unit as u8);
    }

    String::from_utf8(bytes).ok()
}

#[inline]
fn is_header_class_start(unit: u16) -> bool {
    matches!(unit, 0x41..=0x5A | 0x61..=0x7A | 0x5F | 0x24)
}

#[inline]
fn is_header_class_char(unit: u16) -> bool {
    is_header_class_start(unit) || matches!(unit, 0x30..=0x39 | 0x2E)
}

fn trailing_line_number(location: &[u16]) -> Option<i32> {
    // `:(\d+)\)?\s*$`
    let mut end = location.len();

    while end > 0 && is_whitespace(location[end - 1]) {
        end -= 1;
    }

    if end > 0 && location[end - 1] == b')' as u16 {
        end -= 1;
    }

    let mut digits_end = end;

    while digits_end > 0 && (b'0' as u16..=b'9' as u16).contains(&location[digits_end - 1]) {
        digits_end -= 1;
    }

    if digits_end == end || digits_end == 0 || location[digits_end - 1] != b':' as u16 {
        return None;
    }

    parse_i32_units(&location[digits_end..end])
}

fn parse_i32_units(units: &[u16]) -> Option<i32> {
    let mut value = 0i64;

    for &unit in units {
        if !(b'0' as u16..=b'9' as u16).contains(&unit) {
            return None;
        }
        value = value * 10 + (unit - b'0' as u16) as i64;
        if value > i32::MAX as i64 {
            return None;
        }
    }

    Some(value as i32)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn write_temp(name: &str, text: &str) -> std::path::PathBuf {
        let path = std::env::temp_dir().join(format!("logfox_proguard_{}_{}.txt", name, std::process::id()));
        std::fs::write(&path, text).unwrap();
        path
    }

    fn retrace_str(mapping: &ProguardMapping, text: &str) -> String {
        let units: Vec<u16> = text.encode_utf16().collect();
        String::from_utf16(&mapping.retrace(&units)).unwrap()
    }

    #[test]
    fn parses_and_retraces_all_shapes() {
        let text = concat!(
            "com.example.Outer -> a:\n",
            "    java.lang.String name -> a\n",
            "    10:20:void doWork(int) -> b\n",
            "    30:30:void doWork(java.lang.String) -> c\n",
            "    12:34:void inlined(int):56:58 -> d\n",
            "com.example.Inner$Impl -> b.c:\n",
            "    5:5:void run() -> a\n",
        );
        let path = write_temp("shapes", text);
        let mapping = parse_file(path.to_str().unwrap(), 1000).unwrap();

        assert_eq!(
            retrace_str(&mapping, "    at a.b(a.java:15)"),
            "    at com.example.Outer.doWork(Outer.java:15)"
        );
        assert_eq!(
            retrace_str(&mapping, "    at a.c(a.java:30)"),
            "    at com.example.Outer.doWork(Outer.java:30)"
        );
        assert_eq!(
            retrace_str(&mapping, "    at a.d(a.java:57)"),
            "    at com.example.Outer.inlined(Outer.java:13)"
        );
        assert_eq!(
            retrace_str(&mapping, "    at b.c.a(b.c.a:5)"),
            "    at com.example.Inner$Impl.run(Inner.java:5)"
        );
        assert_eq!(
            retrace_str(&mapping, "a: boom"),
            "com.example.Outer: boom"
        );
        assert_eq!(
            retrace_str(&mapping, "Caused by: b.c: bad"),
            "Caused by: com.example.Inner$Impl: bad"
        );
        assert_eq!(retrace_str(&mapping, "    at z.z(z.java:1)"), "    at z.z(z.java:1)");
        assert_eq!(
            retrace_str(&mapping, "java.lang.RuntimeException: x\n    at a.b(a.java:15)\n"),
            "java.lang.RuntimeException: x\n    at com.example.Outer.doWork(Outer.java:15)\n"
        );
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn crlf_and_blank_lines() {
        let path = write_temp(
            "crlf",
            "com.x.A -> a:\r\n\r\n    1:1:void f() -> b\r\n",
        );
        let mapping = parse_file(path.to_str().unwrap(), 1000).unwrap();
        assert_eq!(
            retrace_str(&mapping, "    at a.b(a.java:1)"),
            "    at com.x.A.f(A.java:1)"
        );
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn rejects_non_mapping_and_limits() {
        let path = write_temp("invalid", "just some text\nand another line\n");
        assert_eq!(parse_file(path.to_str().unwrap(), 1000).err(), Some(ParseError::NotAMapping));

        std::fs::write(
            &path,
            "com.x.A -> a:\n    1:1:void f() -> b\n    2:2:void g() -> c\n",
        )
        .unwrap();
        assert_eq!(
            parse_file(path.to_str().unwrap(), 1).err(),
            Some(ParseError::TooManyMethods(1))
        );

        std::fs::write(&path, "com.x.A -> a:\n    1:1:void café() -> b\n").unwrap();
        assert_eq!(
            parse_file(path.to_str().unwrap(), 1000).err(),
            Some(ParseError::Unsupported)
        );
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn unicode_stack_trace_round_trips() {
        let path = write_temp("unicode", "com.x.A -> a:\n    1:1:void f() -> b\n");
        let mapping = parse_file(path.to_str().unwrap(), 1000).unwrap();
        assert_eq!(
            retrace_str(&mapping, "token: 中文😀\n    at a.b(a.java:1)"),
            "token: 中文😀\n    at com.x.A.f(A.java:1)"
        );
        std::fs::remove_file(path).unwrap();
    }
}
