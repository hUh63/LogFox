//! Port of `feature/logging/impl/.../data/LogLineFastParser.kt`.
//!
//! The Kotlin parser walks one line of `logcat -v uid -v epoch` output once and cuts the fields
//! it needs:
//!
//! ```text
//! 1701850000.123456789 10234 1234 5678 I Tag: message
//! ```
//!
//! It is deliberately strict - exactly ten epoch digits, one-or-more spaces, `\S+` uid, numeric
//! pid/tid, a level letter and a `tag: content` tail - and returns null for anything else so the
//! caller falls back to the regex parsers. That contract is reproduced here unit for unit: the
//! same `MIN_LINE_LENGTH`, the same `MAX_UID_LENGTH` / `MAX_NUMBER_LENGTH` / fraction rules, the
//! same "trim the logcat padding off the tag" rule and the same level letters.
//!
//! Instead of building six `String`s per line this returns the *slices* of the fields, so one
//! JNI call can parse a whole buffer and the caller only materialises the substrings it needs.

/// Ten epoch digits, a fraction of at most nine digits, `\S+` uid, numeric pid/tid.
const EPOCH_DIGITS: usize = 10;
const MAX_FRACTION_DIGITS: usize = 9;
const MAX_UID_LENGTH: usize = 32;
const MAX_NUMBER_LENGTH: usize = 10;
const MIN_LINE_LENGTH: usize = 20;

/// Levels, as the index of `LogLevel` in the Kotlin enum order used by the bridge:
/// `VERBOSE, DEBUG, INFO, WARNING, ERROR, FATAL, SILENT`.
/// `A` (ASSERT) has no enum entry and is reported as FATAL, exactly like the Kotlin parser.
pub const LEVEL_VERBOSE: u8 = 0;
pub const LEVEL_DEBUG: u8 = 1;
pub const LEVEL_INFO: u8 = 2;
pub const LEVEL_WARNING: u8 = 3;
pub const LEVEL_ERROR: u8 = 4;
pub const LEVEL_FATAL: u8 = 5;
pub const LEVEL_SILENT: u8 = 6;

/// A field of the line: `(start, len)` code units into the line that was parsed.
pub type Slice = (u32, u32);

/// The fields of one parsed line. Everything is a slice of the input: no allocation.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ParsedLine {
    pub date_and_time: i64,
    pub uid: Slice,
    pub pid: Slice,
    pub tid: Slice,
    pub level: u8,
    pub tag: Slice,
    pub content: Slice,
}

#[inline]
fn is_space(unit: u16) -> bool {
    unit == b' ' as u16
}

#[inline]
fn is_digit(unit: u16) -> bool {
    (b'0' as u16..=b'9' as u16).contains(&unit)
}

/// Kotlin/JVM `String.trim()` strips characters where
/// `Character.isWhitespace(c) || Character.isSpaceChar(c)`: the ASCII controls, ALL Unicode
/// space separators (including U+00A0, U+2007 and U+202F) and the line/paragraph separators.
/// Java's `String.trim()` (only `<= U+0020`) would disagree on those non-ASCII blanks.
#[inline]
fn is_trim_unit(unit: u16) -> bool {
    matches!(
        unit,
        0x0009
            | 0x000A
            | 0x000B
            | 0x000C
            | 0x000D
            | 0x001C
            | 0x001D
            | 0x001E
            | 0x001F
            | 0x0020
            | 0x00A0
            | 0x1680
            | 0x2000..=0x200A
            | 0x2028
            | 0x2029
            | 0x202F
            | 0x205F
            | 0x3000
    )
}

#[inline]
fn is_whitespace(unit: u16) -> bool {
    is_trim_unit(unit)
}

/// Skips one or more spaces; `None` when there is no space or the line ends - the same
/// `indexAfterSpaces` the Kotlin parser uses (a single space is required, more are eaten, the
/// end of the line is a rejection rather than a valid position).
fn index_after_spaces(line: &[u16], from: usize) -> Option<usize> {
    if from >= line.len() || !is_space(line[from]) {
        return None;
    }

    let mut index = from;

    while index < line.len() && is_space(line[index]) {
        index += 1;
    }

    if index < line.len() {
        Some(index)
    } else {
        None
    }
}

/// Index right after a run of 1..10 digits, or `None` when there is none.
fn number_end(line: &[u16], from: usize) -> Option<usize> {
    if from >= line.len() {
        return None;
    }

    let mut index = from;

    while index < line.len() && is_digit(line[index]) {
        index += 1;

        if index - from > MAX_NUMBER_LENGTH {
            return None;
        }
    }

    if index == from {
        None
    } else {
        Some(index)
    }
}

fn level_of(unit: u16) -> Option<u8> {
    if unit >= 128 {
        return None;
    }

    match unit as u8 as char {
        'V' => Some(LEVEL_VERBOSE),
        'D' => Some(LEVEL_DEBUG),
        'I' => Some(LEVEL_INFO),
        'W' => Some(LEVEL_WARNING),
        'E' => Some(LEVEL_ERROR),
        'F' => Some(LEVEL_FATAL),
        'S' => Some(LEVEL_SILENT),
        // ASSERT has no enum entry; it is at least as severe as FATAL
        'A' => Some(LEVEL_FATAL),
        _ => None,
    }
}

/// Parses one line (UTF-16 code units). `None` means "not this format" and the caller keeps its
/// own fallback, exactly like the Kotlin object.
///
/// `LogLineParserImpl.parse()` calls `line.trim()` before `LogLineFastParser.parse()`, where
/// Kotlin's `trim()` strips code units `<= U+0020` from both ends. The Kotlin caller of this
/// native parser passes the *untrimmed* line (or a whole `\n`-joined buffer), so trim here and
/// return slices into the original input. That makes native and Kotlin results identical for
/// CRLF files, indented lines and trailing spaces.
pub fn parse_line(original: &[u16]) -> Option<ParsedLine> {
    let length = original.len();

    let mut start = 0usize;
    while start < length && is_trim_unit(original[start]) {
        start += 1;
    }
    let mut end = length;
    while end > start && is_trim_unit(original[end - 1]) {
        end -= 1;
    }
    let line = &original[start..end];
    let length = line.len();

    if length < MIN_LINE_LENGTH {
        return None;
    }

    let mut index = 0usize;

    // ---- epoch seconds: exactly ten digits ------------------------------------------
    let mut seconds: i64 = 0;

    for _ in 0..EPOCH_DIGITS {
        if index >= length {
            return None;
        }

        if !is_digit(line[index]) {
            return None;
        }

        seconds = seconds * 10 + (line[index] - b'0' as u16) as i64;
        index += 1;
    }

    // ---- optional fraction, first three digits are milliseconds ----------------------
    let mut millis: i64 = 0;

    if index < length && line[index] == b'.' as u16 {
        index += 1;

        let mut fraction_digits = 0usize;

        while fraction_digits < MAX_FRACTION_DIGITS && index < length {
            if !is_digit(line[index]) {
                break;
            }

            if fraction_digits < 3 {
                millis = millis * 10 + (line[index] - b'0' as u16) as i64;
            }

            fraction_digits += 1;
            index += 1;
        }

        if fraction_digits == 0 {
            return None;
        }

        // ".5" is 500 ms, not 5 ms
        for _ in 0..3usize.saturating_sub(fraction_digits.min(3)) {
            millis *= 10;
        }
    }

    // ---- uid -------------------------------------------------------------------------
    index = index_after_spaces(line, index)?;

    let uid_start = index;

    while index < length && !is_space(line[index]) {
        index += 1;

        if index - uid_start > MAX_UID_LENGTH {
            return None;
        }
    }

    if index == uid_start {
        return None;
    }

    let uid = (uid_start as u32, (index - uid_start) as u32);

    // ---- pid / tid -------------------------------------------------------------------
    index = index_after_spaces(line, index)?;

    let pid_end = number_end(line, index)?;
    let pid = (index as u32, (pid_end - index) as u32);
    index = pid_end;

    index = index_after_spaces(line, index)?;

    let tid_end = number_end(line, index)?;
    let tid = (index as u32, (tid_end - index) as u32);
    index = tid_end;

    // ---- level -----------------------------------------------------------------------
    index = index_after_spaces(line, index)?;

    if index >= length {
        return None;
    }

    let level = level_of(line[index])?;
    index += 1;

    // ---- tag: content ----------------------------------------------------------------
    index = index_after_spaces(line, index)?;

    let colon = line[index..].iter().position(|unit| *unit == b':' as u16)? + index;

    // A blank tag (`I : message`) is a real record: logcat prints it for a raw
    // `__android_log_write` without a tag (an iptables dump, for example). The Kotlin fallback
    // already accepted it through the padding space and trimmed the tag to ""; rejecting it
    // here made those lines land in the continuation text of the previous record instead.
    // Anything without a colon at all was already rejected by the `?` above.

    // logcat pads the tag to 8 characters ("Tag     : ..."), and the regex path trims it
    let mut tag_len = colon - index;

    while tag_len > 0 && is_whitespace(line[index + tag_len - 1]) {
        tag_len -= 1;
    }

    let tag = (index as u32, tag_len as u32);

    let mut content_start = colon + 1;

    // The spec has `: ` with a single optional space
    if content_start < length && is_space(line[content_start]) {
        content_start += 1;
    }

    let content = if content_start < length {
        (content_start as u32, (length - content_start) as u32)
    } else {
        (length as u32, 0)
    };

    let offset = start as u32;

    Some(ParsedLine {
        date_and_time: seconds * 1000 + millis,
        uid: (uid.0 + offset, uid.1),
        pid: (pid.0 + offset, pid.1),
        tid: (tid.0 + offset, tid.1),
        level,
        tag: (tag.0 + offset, tag.1),
        content: (content.0 + offset, content.1),
    })
}

/// Number of `i64` slots one line occupies in the flat array the JNI entry point returns.
pub const RECORD_STRIDE: usize = 12;

/// Writes one parsed line into a flat record, or a single `-1` marker when the line is not this
/// format. A flat array keeps the JNI side to one allocation for the whole buffer.
pub fn write_record(line: &[u16], out: &mut Vec<i64>) {
    match parse_line(line) {
        Some(parsed) => {
            out.push(parsed.date_and_time);
            out.push(parsed.uid.0 as i64);
            out.push(parsed.uid.1 as i64);
            out.push(parsed.pid.0 as i64);
            out.push(parsed.pid.1 as i64);
            out.push(parsed.tid.0 as i64);
            out.push(parsed.tid.1 as i64);
            out.push(parsed.level as i64);
            out.push(parsed.tag.0 as i64);
            out.push(parsed.tag.1 as i64);
            out.push(parsed.content.0 as i64);
            out.push(parsed.content.1 as i64);
        }

        None => {
            out.push(-1);
            out.resize(out.len() + RECORD_STRIDE - 1, 0);
        }
    }
}

/// Parses every line of a `\n`-joined buffer into flat records (see [`RECORD_STRIDE`]).
pub fn parse_lines(units: &[u16]) -> Vec<i64> {
    let mut out = Vec::new();

    parse_lines_into(units, &mut out);

    out
}

/// Same as [`parse_lines`], appending into a reusable buffer.
pub fn parse_lines_into(units: &[u16], out: &mut Vec<i64>) {
    parse_lines_into_limited(units, out, usize::MAX);
}

/// Parses into `out` only when the line count is within `max_lines`.
///
/// Single pass over the buffer: an upfront newline-counting pass doubled the memory traffic on
/// every chunk just to size one `reserve`. Instead, reserve a modest input-derived estimate and
/// let `Vec` grow amortised, checking the line budget per line — so an over-limit 3M-newline
/// input stops after `max_lines + 1` lines instead of scanning the whole 6 MB buffer first, and
/// never reserves more than a small multiple of `max_lines`. On failure `out` is cleared again,
/// leaving the exact same observable state as before.
pub fn parse_lines_into_limited(units: &[u16], out: &mut Vec<i64>, max_lines: usize) -> bool {
    out.clear();
    if max_lines == 0 {
        return false;
    }

    // ~32 UTF-16 units per log line is typical; cap the upfront reservation at 4096 lines
    // (~384 KB) so short-line / long-line inputs neither over-allocate nor grow too often.
    let estimated_lines = (units.len() / 32 + 1).min(max_lines).min(4_096);
    out.reserve(estimated_lines * RECORD_STRIDE);

    let mut count = 0usize;
    for line in lines_keep_trailing(units) {
        count += 1;
        if count > max_lines {
            out.clear();
            return false;
        }
        out.reserve(RECORD_STRIDE);
        write_record(line, out);
    }

    true
}

/// Iterates the lines of a buffer split on `\n`; a trailing newline does not produce an extra
/// line. Borrowing the slices instead of collecting them keeps a whole-buffer scan allocation
/// free (a `Vec` of 60 000 line slices would be ~1 MB of garbage per call).
pub fn lines(units: &[u16]) -> Lines<'_> {
    Lines {
        units,
        start: 0,
        done: false,
    }
}

/// Finds the next `\n` unit in `units[from..]`; `None` when there is none.
///
/// `slice::iter().position(...)` on `u16` cannot use a byte `memchr`, and every batch scan
/// walks the whole buffer line by line, so the search runs two units per step.
fn find_newline(units: &[u16], from: usize) -> Option<usize> {
    let len = units.len();
    let needle = b'\n' as u16;
    let mut index = from;

    while index + 1 < len {
        if units[index] == needle {
            return Some(index);
        }
        if units[index + 1] == needle {
            return Some(index + 1);
        }
        index += 2;
    }

    if index < len && units[index] == needle {
        return Some(index);
    }

    None
}

pub struct Lines<'a> {
    units: &'a [u16],
    start: usize,
    done: bool,
}

impl<'a> Iterator for Lines<'a> {
    type Item = &'a [u16];

    fn next(&mut self) -> Option<Self::Item> {
        if self.done {
            return None;
        }

        let units = self.units;

        if self.start > units.len() {
            self.done = true;
            return None;
        }

        match find_newline(units, self.start) {
            Some(position) => {
                let line = &units[self.start..position];

                self.start = position + 1;

                Some(line)
            }

            None => {
                self.done = true;

                if self.start < units.len() {
                    Some(&units[self.start..])
                } else {
                    None
                }
            }
        }
    }
}

/// Iterates the lines of a buffer the way a Kotlin list of lines joined with '\n' reads
/// back: always at least one line, and a trailing newline produces a final empty line
/// (`"a\n"` is `["a", ""]`, `""` is `[""]`). The MCP batch scanners use this so their
/// line indices line up with the `List<String>` the Kotlin caller joined.
pub fn lines_keep_trailing(units: &[u16]) -> LinesKeepTrailing<'_> {
    LinesKeepTrailing {
        units,
        start: 0,
        done: false,
    }
}

pub struct LinesKeepTrailing<'a> {
    units: &'a [u16],
    start: usize,
    done: bool,
}

impl<'a> Iterator for LinesKeepTrailing<'a> {
    type Item = &'a [u16];

    fn next(&mut self) -> Option<Self::Item> {
        if self.done {
            return None;
        }

        let units = self.units;

        if self.start > units.len() {
            self.done = true;
            return None;
        }

        match find_newline(units, self.start) {
            Some(position) => {
                let line = &units[self.start..position];

                self.start = position + 1;

                Some(line)
            }

            None => {
                self.done = true;

                Some(&units[self.start..])
            }
        }
    }
}

/// Splits on `\n`; a trailing newline does not produce an extra line.
pub fn split(units: &[u16]) -> Vec<&[u16]> {
    lines(units).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn parse(line: &str) -> Option<ParsedLine> {
        let units: Vec<u16> = line.encode_utf16().collect();

        parse_line(&units)
    }

    fn slice(line: &str, field: Slice) -> String {
        let units: Vec<u16> = line.encode_utf16().collect();

        String::from_utf16(&units[field.0 as usize..(field.0 + field.1) as usize]).unwrap()
    }

    #[test]
    fn parse_lines_into_limited_rejects_before_allocating() {
        let units: Vec<u16> = "\n".repeat(3_000_000).encode_utf16().collect();
        let mut out = vec![42_i64];

        assert!(!parse_lines_into_limited(&units, &mut out, 65_536));
        assert!(out.is_empty());

        let small: Vec<u16> = "a\nb".encode_utf16().collect();
        assert!(parse_lines_into_limited(&small, &mut out, 2));
        assert_eq!(out.len(), 2 * RECORD_STRIDE);

        assert!(!parse_lines_into_limited(&small, &mut out, 0));
        assert!(out.is_empty());

        // Exactly at the limit succeeds (and produces the same records as unlimited parsing).
        let mut unlimited = Vec::new();
        parse_lines_into(&small, &mut unlimited);
        assert!(parse_lines_into_limited(&small, &mut out, 2));
        assert_eq!(out, unlimited);

        // One line over the limit fails and leaves `out` empty.
        assert!(!parse_lines_into_limited(&small, &mut out, 1));
        assert!(out.is_empty());

        // Trailing newline keeps its trailing empty line: "a\n" is 2 lines, not 1.
        let trailing: Vec<u16> = "a\n".encode_utf16().collect();
        assert!(!parse_lines_into_limited(&trailing, &mut out, 1));
        assert!(parse_lines_into_limited(&trailing, &mut out, 2));
        assert_eq!(out.len(), 2 * RECORD_STRIDE);
    }

    #[test]
    fn lines_keep_trailing_matches_a_joined_kotlin_list() {
        let split = |text: &str| -> Vec<String> {
            let units: Vec<u16> = text.encode_utf16().collect();
            lines_keep_trailing(&units)
                .map(|line| String::from_utf16(line).unwrap())
                .collect()
        };

        assert_eq!(split(""), vec![""]);
        assert_eq!(split("a"), vec!["a"]);
        assert_eq!(split("a\n"), vec!["a", ""]);
        assert_eq!(split("a\nb"), vec!["a", "b"]);
        assert_eq!(split("a\n\nb"), vec!["a", "", "b"]);
        assert_eq!(split("\n"), vec!["", ""]);
    }

    #[test]
    fn parses_a_standard_epoch_line() {
        let line = "1701850000.123456789 10234 1234 5678 I Tag: message";
        let parsed = parse(line).expect("parses");

        assert_eq!(parsed.date_and_time, 1701850000123);
        assert_eq!(slice(line, parsed.uid), "10234");
        assert_eq!(slice(line, parsed.pid), "1234");
        assert_eq!(slice(line, parsed.tid), "5678");
        assert_eq!(parsed.level, LEVEL_INFO);
        assert_eq!(slice(line, parsed.tag), "Tag");
        assert_eq!(slice(line, parsed.content), "message");
    }

    #[test]
    fn parses_a_line_without_a_fraction() {
        let parsed = parse("1701850000 10234 1234 5678 E Foo: crash").expect("parses");

        assert_eq!(parsed.date_and_time, 1701850000000);
        assert_eq!(parsed.level, LEVEL_ERROR);
    }

    #[test]
    fn fraction_is_right_padded_to_milliseconds() {
        let at = |line: &str| parse(line).map(|parsed| parsed.date_and_time);

        assert_eq!(at("1701850000.5 1 1 1 I T: x"), Some(1701850000500));
        assert_eq!(at("1701850000.05 1 1 1 I T: x"), Some(1701850000050));
        assert_eq!(at("1701850000.123456789 1 1 1 I T: x"), Some(1701850000123));
        assert_eq!(at("1701850000. 1 1 1 I T: x"), None);
    }

    #[test]
    fn tag_keeps_inner_spaces_and_drops_the_padding() {
        let line = "1701850000.1 1 1 1 W My Tag: boom";

        assert_eq!(slice(line, parse(line).unwrap().tag), "My Tag");

        let padded = "1701850000.1 1 1 1 W Tag     : message";

        assert_eq!(slice(padded, parse(padded).unwrap().tag), "Tag");
        assert_eq!(slice(padded, parse(padded).unwrap().content), "message");
    }

    #[test]
    fn blank_tag_is_a_record_with_an_empty_tag() {
        // logcat prints `I : message` for a raw __android_log_write with an empty tag (the
        // iptables dump in a real device log, for instance): it is a record, not continuation
        let line = "1701850000.1 1 1 1 I : handleDnsAndIcmpPrioByMark: command = *filter";
        let parsed = parse(line).expect("parses");

        assert_eq!(slice(line, parsed.tag), "");
        assert_eq!(slice(line, parsed.content), "handleDnsAndIcmpPrioByMark: command = *filter");

        // padded empty tag ("I        : message"): the padding is trimmed away as well
        let padded = "1701850000.1 1 1 1 I        : message";
        let parsed = parse(padded).expect("parses");

        assert_eq!(slice(padded, parsed.tag), "");
        assert_eq!(slice(padded, parsed.content), "message");

        // without a colon there is no tag/content split at all
        assert!(parse("1701850000.1 1 1 1 I no colon here").is_none());
    }

    #[test]
    fn empty_content_is_allowed() {
        let line = "1701850000 1 1 1 I T:";
        let parsed = parse(line).expect("parses");

        assert_eq!(slice(line, parsed.content), "");
    }

    #[test]
    fn named_uid_is_parsed() {
        let line = "1701850000.1 u0_a123 1000 1000 D ActivityManager: x";
        let parsed = parse(line).expect("parses");

        assert_eq!(slice(line, parsed.uid), "u0_a123");
        assert_eq!(slice(line, parsed.pid), "1000");
    }

    #[test]
    fn assert_level_maps_to_fatal() {
        assert_eq!(
            parse("1701850000 1 1 1 A T: x").unwrap().level,
            LEVEL_FATAL
        );
    }

    #[test]
    fn rejects_non_log_lines() {
        assert!(parse("--------- beginning of main").is_none());
        assert!(parse("    at com.example.Thing.run(Thing.kt:12)").is_none());
        assert!(parse("").is_none());
    }

    #[test]
    fn rejects_the_legacy_threadtime_format() {
        assert!(parse("01-01 12:34:56.789  1234  5678 I Tag     : message").is_none());
    }

    #[test]
    fn batch_records_mark_the_lines_it_cannot_parse() {
        let text = "1701850000 1 1 1 I T: x\n--------- beginning of main\n1701850000 1 1 1 E T: y";
        let units: Vec<u16> = text.encode_utf16().collect();
        let records = parse_lines(&units);

        assert_eq!(records.len(), 3 * RECORD_STRIDE);
        assert!(records[0] > 0);
        assert_eq!(records[RECORD_STRIDE], -1);
        assert!(records[2 * RECORD_STRIDE] > 0);
    }

    #[test]
    fn trims_like_kotlin_string_trim() {
        // Kotlin's trim() strips Character.isWhitespace OR Character.isSpaceChar: ASCII controls,
        // all Unicode space separators (including NBSP) and the line/paragraph separators.
        // Slices must point into the ORIGINAL line.
        for raw in [
            "  1701850000 1 2 3 E Tag: boom\r\n",
            "\t1701850000 1 2 3 E Tag: boom  ",
            "\r1701850000 1 2 3 E Tag: boom\r",
            "\u{00A0}1701850000 1 2 3 E Tag: boom\u{00A0}",
            "\u{3000}1701850000 1 2 3 E Tag: boom\u{2028}",
        ] {
            let parsed = parse(raw).expect("trims and parses");
            assert_eq!(parsed.date_and_time, 1701850000000);
            assert_eq!(slice(raw, parsed.uid), "1");
            assert_eq!(slice(raw, parsed.pid), "2");
            assert_eq!(slice(raw, parsed.tid), "3");
            assert_eq!(parsed.level, LEVEL_ERROR);
            assert_eq!(slice(raw, parsed.tag), "Tag");
            assert_eq!(slice(raw, parsed.content), "boom");
        }
    }

    #[test]
    fn tag_trailing_non_ascii_blank_is_trimmed_like_kotlin_trim_end() {
        let line = "1701850000 1 2 3 I Tag\u{00A0}  : msg";
        let parsed = parse(line).expect("parses");
        assert_eq!(slice(line, parsed.tag), "Tag");
    }

    #[test]
    fn parse_lines_keeps_a_trailing_empty_line() {
        // "a\n" joined from a Kotlin List<String> of two lines ("a", "") must produce two
        // records so the native batch path stays aligned with the caller's index.
        let units: Vec<u16> = "1701850000 1 2 3 I Tag: a\n".encode_utf16().collect();
        let records = parse_lines(&units);

        assert_eq!(records.len(), 2 * RECORD_STRIDE);
        assert!(records[0] > 0);
        assert_eq!(records[RECORD_STRIDE], -1);
    }

    /// Host-side throughput measurement (run with `cargo test --release -- --ignored --nocapture`).
    /// Used to decide where a JNI crossing pays off: a single-line call costs an extra JNI
    /// round-trip, while one batch call amortises it over thousands of lines.
    #[test]
    #[ignore]
    fn bench_parse_buffer() {
        let mut text = String::with_capacity(50_000 * 64);
        for i in 0..50_000u32 {
            text.push_str("1701850000.123456789 10234 1234 5678 I ActivityManager: ");
            text.push_str(&i.to_string());
            text.push_str(" foreground\n");
        }
        let mut units: Vec<u16> = text.encode_utf16().collect();
        // parse_lines_into keeps a trailing empty line (like a joined Kotlin list); drop the
        // generator's final newline so the benchmark measures exactly the 50k log lines.
        if units.last() == Some(&(b'\n' as u16)) {
            units.pop();
        }
        let mut records = Vec::new();
        let rounds = 5u32;
        let start = std::time::Instant::now();
        for _ in 0..rounds {
            parse_lines_into(&units, &mut records);
        }
        let elapsed = start.elapsed();
        let per_round = elapsed / rounds;
        let lines = 50_000.0;
        println!(
            "Rust parse_lines_into: {:.2} ms / 50k lines ({:.3} us/line, {:.1} MB/s UTF-16)",
            per_round.as_secs_f64() * 1000.0,
            per_round.as_secs_f64() * 1_000_000.0 / lines,
            (units.len() * 2) as f64 / per_round.as_secs_f64() / 1_000_000.0,
        );
        assert_eq!(records.len(), 50_000 * RECORD_STRIDE);
        assert!(records[0] > 0);
    }
}
