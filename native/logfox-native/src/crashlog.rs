//! Crash-log line prefix stripping.
//!
//! Mirrors the six standard logcat prefix formats `CrashLogAnalyzer.bodyOf` used to match with
//! regexes (`threadtime` / `epoch`, with or without the uid column, and the `brief` /
//! `brief pid` forms) as a single linear scan over UTF-16 code units. Each function returns the
//! index in the line where the body starts; the body is the rest of the line. `None` means
//! "no standard prefix recognised" and the Kotlin side keeps its own fallbacks.
//!
//! Character classes follow the Java regex defaults the Kotlin patterns relied on: `\s` is
//! `[ \t\n\x0B\f\r]`, `\d` is ASCII `[0-9]`.

fn is_space(unit: u16) -> bool {
    matches!(unit, 0x20 | 0x09 | 0x0A | 0x0B | 0x0C | 0x0D)
}

fn is_digit(unit: u16) -> bool {
    matches!(unit, 0x30..=0x39)
}

/// Log levels accepted by the prefixes: V D I W E F A S.
fn is_level(unit: u16) -> bool {
    matches!(
        unit,
        0x56 | 0x44 | 0x49 | 0x57 | 0x45 | 0x46 | 0x41 | 0x53
    )
}

/// `\s+` starting at `index`; returns the first index after the run.
fn skip_spaces_plus(units: &[u16], index: usize) -> Option<usize> {
    let mut i = index;

    while i < units.len() && is_space(units[i]) {
        i += 1;
    }

    if i == index {
        None
    } else {
        Some(i)
    }
}

/// `\d{min,max}` (greedy, like the regex engines); returns the index after the digits.
fn take_digits(units: &[u16], index: usize, min: usize, max: usize) -> Option<usize> {
    let mut i = index;

    while i < units.len() && i - index < max && is_digit(units[i]) {
        i += 1;
    }

    if i - index < min {
        None
    } else {
        Some(i)
    }
}

/// Exactly `count` digits.
fn take_fixed_digits(units: &[u16], index: usize, count: usize) -> Option<usize> {
    if index + count > units.len() {
        return None;
    }

    if units[index..index + count].iter().any(|&unit| !is_digit(unit)) {
        return None;
    }

    Some(index + count)
}

/// `\d{9,}(?:\.\d{1,9})?` — the epoch timestamp.
fn take_epoch(units: &[u16], index: usize) -> Option<usize> {
    let mut i = index;

    while i < units.len() && is_digit(units[i]) {
        i += 1;
    }

    if i - index < 9 {
        return None;
    }

    if i < units.len() && units[i] == b'.' as u16 {
        let mut k = i + 1;
        let digits_start = k;

        while k < units.len() && is_digit(units[k]) {
            k += 1;
        }

        let digits = k - digits_start;

        // `\d{1,9}` followed by `\s+`: 0 digits or more than 9 digits cannot match
        if digits == 0 || digits > 9 {
            return None;
        }

        return Some(k);
    }

    Some(i)
}

/// `\d\d-\d\d\s+\d\d:\d\d:\d\d\.\d+` — the threadtime timestamp.
fn take_threadtime(units: &[u16], index: usize) -> Option<usize> {
    let mut i = take_fixed_digits(units, index, 2)?;

    if i >= units.len() || units[i] != b'-' as u16 {
        return None;
    }

    i = take_fixed_digits(units, i + 1, 2)?;
    i = skip_spaces_plus(units, i)?;
    i = take_fixed_digits(units, i, 2)?;

    if i >= units.len() || units[i] != b':' as u16 {
        return None;
    }

    i = take_fixed_digits(units, i + 1, 2)?;

    if i >= units.len() || units[i] != b':' as u16 {
        return None;
    }

    i = take_fixed_digits(units, i + 1, 2)?;

    if i >= units.len() || units[i] != b'.' as u16 {
        return None;
    }

    i += 1;
    let digits_start = i;

    while i < units.len() && is_digit(units[i]) {
        i += 1;
    }

    if i == digits_start {
        return None;
    }

    Some(i)
}

/// `\s+(?:\S{1,32}\s+)?\d{1,10}\s+\d{1,10}\s+[VDIWEFAS]\s+(.*?):\s?` starting right after the
/// timestamp; returns the body start index plus the prefix PID (0 when it overflows `i32`,
/// mirroring the Kotlin `toIntOrNull() ?: 0` on the regex group).
fn prefix_after_stamp(units: &[u16], index: usize, with_uid: bool) -> Option<(usize, i32)> {
    let mut i = skip_spaces_plus(units, index)?;

    if with_uid {
        let field_start = i;
        let mut count = 0;

        while i < units.len() && !is_space(units[i]) && count < 32 {
            i += 1;
            count += 1;
        }

        if count == 0 {
            return None;
        }

        // The run is longer than 32 characters: `\S{1,32}` cannot reach the following `\s+`
        if i < units.len() && !is_space(units[i]) {
            return None;
        }

        i = skip_spaces_plus(units, i)?;

        if field_start == i {
            return None;
        }
    }

    // pid and tid columns
    let pid_start = i;
    i = take_digits(units, i, 1, 10)?;
    let pid = digits_to_pid(&units[pid_start..i]);
    i = skip_spaces_plus(units, i)?;
    i = take_digits(units, i, 1, 10)?;
    i = skip_spaces_plus(units, i)?;

    if i >= units.len() || !is_level(units[i]) {
        return None;
    }

    i += 1;
    i = skip_spaces_plus(units, i)?;

    // Tag `(.*?):` up to the first colon on the line
    let mut colon = i;

    while colon < units.len() && units[colon] != b':' as u16 {
        // `.` of the Kotlin regex never matches a line break
        if units[colon] == 0x0A {
            return None;
        }

        colon += 1;
    }

    if colon >= units.len() || units[colon] != b':' as u16 {
        return None;
    }

    let mut body = colon + 1;

    if body < units.len() && is_space(units[body]) {
        body += 1;
    }

    Some((body, pid))
}

/// The Kotlin regexes capture the pid group as a string and parse it with
/// `toIntOrNull() ?: 0`: any value above `i32::MAX` (or a `u64` overflow) becomes 0.
fn digits_to_pid(digits: &[u16]) -> i32 {
    let mut value: u64 = 0;

    for &digit in digits {
        value = value.saturating_mul(10).saturating_add((digit & 0x0F) as u64);
    }

    if value > i32::MAX as u64 {
        0
    } else {
        value as i32
    }
}

/// `:(?:\s([\s\S]*))?$` of the brief formats: the body start, or the end of the line when the
/// optional group did not match (the body is the empty string).
fn after_brief_colon(units: &[u16], colon: usize) -> Option<usize> {
    if colon + 1 >= units.len() {
        return Some(units.len());
    }

    if is_space(units[colon + 1]) {
        Some(colon + 2)
    } else {
        None
    }
}

/// `^\s*[VDIWEFAS]\s+[^\s:]{1,64}:(?:\s([\s\S]*))?$` - the brief format carries no PID.
fn brief_body_start(units: &[u16]) -> Option<(usize, i32)> {
    let mut i = 0;

    while i < units.len() && is_space(units[i]) {
        i += 1;
    }

    if i >= units.len() || !is_level(units[i]) {
        return None;
    }

    i += 1;
    i = skip_spaces_plus(units, i)?;

    let tag_start = i;

    while i < units.len() && i - tag_start < 65 && !is_space(units[i]) && units[i] != b':' as u16 {
        i += 1;
    }

    let tag_len = i - tag_start;

    if tag_len == 0 || tag_len > 64 {
        return None;
    }

    if i >= units.len() || units[i] != b':' as u16 {
        return None;
    }

    after_brief_colon(units, i).map(|body| (body, 0))
}

/// `^\s*[VDIWEFAS]/[^(:]{1,64}\(\s*\d+\):(?:\s([\s\S]*))?$`; also captures the PID in
/// parentheses (the Kotlin `briefPidNumber` group).
fn brief_pid_body_start(units: &[u16]) -> Option<(usize, i32)> {
    let mut i = 0;

    while i < units.len() && is_space(units[i]) {
        i += 1;
    }

    if i >= units.len() || !is_level(units[i]) {
        return None;
    }

    i += 1;

    if i >= units.len() || units[i] != b'/' as u16 {
        return None;
    }

    i += 1;
    let tag_start = i;

    while i < units.len() && i - tag_start < 65 && units[i] != b'(' as u16 && units[i] != b':' as u16
    {
        i += 1;
    }

    let tag_len = i - tag_start;

    if tag_len == 0 || tag_len > 64 {
        return None;
    }

    if i >= units.len() || units[i] != b'(' as u16 {
        return None;
    }

    i += 1;

    // `\s*`
    while i < units.len() && is_space(units[i]) {
        i += 1;
    }

    let digits_start = i;

    while i < units.len() && is_digit(units[i]) {
        i += 1;
    }

    if i == digits_start {
        return None;
    }

    let pid = digits_to_pid(&units[digits_start..i]);

    if i >= units.len() || units[i] != b')' as u16 {
        return None;
    }

    i += 1;

    if i >= units.len() || units[i] != b':' as u16 {
        return None;
    }

    after_brief_colon(units, i).map(|body| (body, pid))
}

/// Body start index after a standard logcat prefix plus the prefix PID (0 = none), or `None`
/// when the line has no standard prefix (the same gating as `CrashLogAnalyzer.bodyOf`: only
/// digit-led lines try the timestamp formats and only whitespace/level-led lines try the brief
/// formats).
pub fn strip_prefix_parts(units: &[u16]) -> Option<(usize, i32)> {
    let first = *units.first()?;

    if is_digit(first) {
        if units.len() > 2 && is_digit(units[1]) && units[2] == b'-' as u16 {
            let stamp = take_threadtime(units, 0)?;

            if let Some(parts) = prefix_after_stamp(units, stamp, true) {
                return Some(parts);
            }

            prefix_after_stamp(units, stamp, false)
        } else {
            let stamp = take_epoch(units, 0)?;

            if let Some(parts) = prefix_after_stamp(units, stamp, true) {
                return Some(parts);
            }

            prefix_after_stamp(units, stamp, false)
        }
    } else if is_level(first) || is_space(first) {
        if let Some(parts) = brief_body_start(units) {
            return Some(parts);
        }

        brief_pid_body_start(units)
    } else {
        None
    }
}

/// Body start index only (see [`strip_prefix_parts`]): the JNI entry point and the Kotlin
/// `bodyOf` fallback only ever needed the body offset.
pub fn strip_prefix_body_start(units: &[u16]) -> Option<usize> {
    strip_prefix_parts(units).map(|(body, _pid)| body)
}


// ── Single-pass crash-line scan ──────────────────────────────────────────────
//
// CrashLogAnalyzer used to walk a crash dump with four separate passes and asked this crate
// (or the Kotlin regexes) for the body start of every line of every pass: one JNI call plus one
// UTF-16 copy per line, per pass, on a dump that can be 1 MB. `scan_crash_lines` answers all
// per-line questions in ONE linear pass over the whole text and the Kotlin side then only does
// the semantic work (frames, causes, headline) on the lines the flags selected.

/// Body (after the standard logcat prefix, trimmed) is empty.
pub const CRASH_LINE_BLANK: i32 = 1;
/// Trimmed body starts with `at ` / `at\t` - a Java stack frame candidate.
pub const CRASH_LINE_JAVA_FRAME: i32 = 2;
/// Trimmed body starts with `#` - a native (`#00 pc ...`) stack frame candidate.
pub const CRASH_LINE_NATIVE_FRAME: i32 = 4;
/// Trimmed body only holds letters / digits / `_` / `$` / `.` - an exception-class candidate.
pub const CRASH_LINE_EXCEPTION_CANDIDATE: i32 = 8;

/// Number of `i32` values per line in the output of [`scan_crash_lines`].
pub const CRASH_LINE_RECORD: usize = 4;

fn is_body_space(unit: u16) -> bool {
    matches!(unit, 0x20 | 0x09 | 0x0B | 0x0C | 0x0D)
}

fn is_exception_unit(unit: u16) -> bool {
    if unit >= 0x80 {
        // Superset of `\p{L}\p{N}` for non-ASCII text: never a false negative
        return unit != 0xFEFF && unit != 0x00A0;
    }

    matches!(
        unit,
        0x30..=0x39 | 0x41..=0x5A | 0x61..=0x7A | 0x5F | 0x24 | 0x2E
    )
}

/// Appends `[line_start, body_start_relative, flags, prefix_pid]` for every line of `units`.
///
/// `line_start` is the absolute UTF-16 index of the first code unit of the line (0 and every
/// index right after a `\n`); `body_start_relative` is the index *within the line* where the
/// body begins after a standard prefix (`strip_prefix_body_start`), or -1 when the line has no
/// standard prefix (the Kotlin fallbacks handle those); `prefix_pid` is the PID parsed out of
/// the standard prefix (`E/Tag( 1234):` included), 0 when absent — the same value the Kotlin
/// `prefixPidOf` regexes produce, without one or two regex finds and a `MatchResult` per line.
/// The split is the same one the Kotlin `forEachLineInRange` uses: lines never include the
/// `\n`, a trailing `\n` yields a final empty line, and a `\r` before the `\n` stays on the
/// line.
pub fn scan_crash_lines(units: &[u16], out: &mut Vec<i32>) {
    out.clear();

    let length = units.len();

    if length == 0 {
        out.extend_from_slice(&[0, -1, CRASH_LINE_BLANK, 0]);
        return;
    }

    let mut line_start = 0usize;
    let mut index = 0usize;

    loop {
        while index < length && units[index] != b'\n' as u16 {
            index += 1;
        }

        let line_end = index;
        let line = &units[line_start..line_end];

        let (body_relative, prefix_pid, body_from) = match strip_prefix_parts(line) {
            Some((relative, pid)) => (relative as i32, pid, relative),
            None => (-1, 0, 0),
        };

        let body = &line[body_from..];

        let mut trim_start = 0usize;
        let mut trim_end = body.len();

        while trim_start < trim_end && is_body_space(body[trim_start]) {
            trim_start += 1;
        }

        while trim_end > trim_start && is_body_space(body[trim_end - 1]) {
            trim_end -= 1;
        }

        let trimmed = &body[trim_start..trim_end];

        let mut flags = 0i32;

        if trimmed.is_empty() {
            flags |= CRASH_LINE_BLANK;
        } else {
            if trimmed.len() > 3
                && trimmed[0] == b'a' as u16
                && trimmed[1] == b't' as u16
                && (trimmed[2] == b' ' as u16 || trimmed[2] == 0x09)
            {
                flags |= CRASH_LINE_JAVA_FRAME;
            }

            if trimmed[0] == b'#' as u16 {
                flags |= CRASH_LINE_NATIVE_FRAME;
            }

            let mut candidate = true;

            for &unit in trimmed {
                if !is_exception_unit(unit) {
                    candidate = false;
                    break;
                }
            }

            if candidate {
                flags |= CRASH_LINE_EXCEPTION_CANDIDATE;
            }
        }

        out.push(line_start as i32);
        out.push(body_relative);
        out.push(flags);
        out.push(prefix_pid);

        if index >= length {
            // The text ended right after this line (no trailing newline)
            break;
        }

        // Skip the '\n': the next line starts here. A trailing '\n' produces one final empty
        // line, exactly like Kotlin's split of "a\n" into ["a", ""].
        line_start = index + 1;
        index = line_start;
    }
}

#[cfg(test)]
mod tests {
    use super::strip_prefix_body_start;

    fn body(text: &str) -> Option<String> {
        let units: Vec<u16> = text.encode_utf16().collect();

        strip_prefix_body_start(&units).map(|start| String::from_utf16_lossy(&units[start..]))
    }

    #[test]
    fn threadtime_forms() {
        assert_eq!(
            body("12-20 02:47:12.123  1234  5678 E AndroidRuntime: FATAL EXCEPTION: main").as_deref(),
            Some("FATAL EXCEPTION: main")
        );
        assert_eq!(
            body("12-20 02:47:12.123  10123  1234  5678 E AndroidRuntime: body").as_deref(),
            Some("body")
        );
        assert_eq!(
            body("12-20 02:47:12.123  1234  5678 E AndroidRuntime:no space").as_deref(),
            Some("no space")
        );
    }

    #[test]
    fn epoch_forms() {
        assert_eq!(
            body("1701850000.123  1234  5678 E AndroidRuntime: msg").as_deref(),
            Some("msg")
        );
        assert_eq!(
            body("1701850000.123 10234 1234 5678 E AndroidRuntime: msg").as_deref(),
            Some("msg")
        );
        assert_eq!(
            body("1701850000123 10234 1234 5678 W tag: x: y").as_deref(),
            Some("x: y")
        );
    }

    #[test]
    fn brief_forms() {
        assert_eq!(
            body("E AndroidRuntime: java.lang.RuntimeException: x").as_deref(),
            Some("java.lang.RuntimeException: x")
        );
        assert_eq!(body("E AndroidRuntime:").as_deref(), Some(""));
        assert_eq!(body("E/AndroidRuntime( 1234): msg").as_deref(), Some("msg"));
        assert_eq!(body("  W/ActivityManager(1234): start").as_deref(), Some("start"));
    }

    #[test]
    fn unprefixed_lines_are_not_stripped() {
        assert_eq!(body("    at com.foo.Bar.baz(Bar.kt:12)"), None);
        assert_eq!(body("#00 pc 0000abcd /system/lib/libc.so"), None);
        assert_eq!(body("java.lang.NullPointerException: boom"), None);
        assert_eq!(body(""), None);
        // Digits that are not a timestamp do not match an epoch
        assert_eq!(body("1234 only four"), None);
    }

    #[test]
    fn scan_crash_lines_reports_prefix_body_and_flags() {
        use super::{scan_crash_lines, CRASH_LINE_BLANK, CRASH_LINE_EXCEPTION_CANDIDATE,
                    CRASH_LINE_JAVA_FRAME, CRASH_LINE_NATIVE_FRAME};

        let text = "12-28 10:00:00.123  1234  1234 E AndroidRuntime: java.lang.IllegalStateException: boom\n    at com.foo.Bar.baz(Bar.kt:1)\n#00 pc 0000000000001234  /system/lib64/libc.so\n12-28 10:00:00.124  1234  1234 E AndroidRuntime:     \nplain continuation line";

        let units: Vec<u16> = text.encode_utf16().collect();
        let mut out = Vec::new();
        scan_crash_lines(&units, &mut out);

        assert_eq!(out.len() % 4, 0);
        assert_eq!(out.chunks(4).count(), 5);

        let rows: Vec<(i32, i32, i32, i32)> =
            out.chunks(4).map(|c| (c[0], c[1], c[2], c[3])).collect();

        // Line 0: prefixed, body starts after "AndroidRuntime: ", exception candidate
        assert_eq!(rows[0].0, 0);
        assert!(rows[0].1 > 0);
        let body_start = rows[0].1 as usize;
        assert!(text[body_start..].starts_with("java.lang.IllegalStateException"));
        assert!(!(rows[0].2 & CRASH_LINE_EXCEPTION_CANDIDATE != 0));
        assert_eq!(rows[0].3, 1234);

        // Line 1: unprefixed `    at ...` -> no standard prefix, Java frame flag
        assert_eq!(rows[1].1, -1);
        assert_eq!(rows[1].3, 0);
        assert!(rows[1].2 & CRASH_LINE_JAVA_FRAME != 0);

        // Line 2: native frame
        assert_eq!(rows[2].1, -1);
        assert!(rows[2].2 & CRASH_LINE_NATIVE_FRAME != 0);

        // Line 3: prefixed but body only whitespace -> blank
        assert!(rows[3].1 > 0);
        assert_eq!(rows[3].3, 1234);
        assert!(rows[3].2 & CRASH_LINE_BLANK != 0);

        // Line 4: plain continuation
        assert_eq!(rows[4].1, -1);
        assert_eq!(rows[4].3, 0);
        assert_eq!(rows[4].2 & CRASH_LINE_JAVA_FRAME, 0);
    }

    #[test]
    fn scan_crash_lines_matches_per_line_body_start() {
        use super::{scan_crash_lines, strip_prefix_body_start};

        let text = "1701850000.123  10123  1234  5678 E AndroidRuntime: FATAL EXCEPTION: main\nE AndroidRuntime: Process: com.foo, PID: 1234\nE/AndroidRuntime( 1234): java.lang.RuntimeException: x\nno prefix";
        let units: Vec<u16> = text.encode_utf16().collect();
        let mut out = Vec::new();
        scan_crash_lines(&units, &mut out);

        let all_units: Vec<u16> = text.encode_utf16().collect();

        for record in out.chunks(4) {
            let start = record[0] as usize;
            let line_end = all_units[start..]
                .iter().position(|&u| u == b'\n' as u16).map(|p| start + p).unwrap_or(units.len());
            let expected = strip_prefix_body_start(&units[start..line_end]);
            assert_eq!(record[1], expected.map(|v| v as i32).unwrap_or(-1));
        }

        // Prefix PIDs: epoch+uid carries pid 1234 (10123 is the uid), the plain brief
        // carries none, the brief-with-pid form carries 1234, unprefixed lines carry none
        assert_eq!(out[3], 1234);
        assert_eq!(out[7], 0);
        assert_eq!(out[11], 1234);
        assert_eq!(out[15], 0);
    }

    #[test]
    fn prefix_pid_matches_kotlin_regex_semantics() {
        use super::strip_prefix_parts;

        fn pid(text: &str) -> i32 {
            let units: Vec<u16> = text.encode_utf16().collect();
            strip_prefix_parts(&units).map(|(_, pid)| pid).unwrap_or(0)
        }

        // epoch + uid + pid + tid + level + tag
        assert_eq!(pid("1701850000.123 10234 1234 5678 I Tag: body"), 1234);
        // epoch + pid + tid
        assert_eq!(pid("1701850000 1234 5678 E Tag: body"), 1234);
        // threadtime + uid
        assert_eq!(pid("12-28 10:00:00.123 10234 1234 5678 I Tag: body"), 1234);
        // threadtime
        assert_eq!(pid("12-28 10:00:00.123 1234 5678 E Tag: body"), 1234);
        // brief without pid
        assert_eq!(pid("E AndroidRuntime: body"), 0);
        // brief with pid
        assert_eq!(pid("E/AndroidRuntime( 1234): body"), 1234);
        assert_eq!(pid("E/AndroidRuntime(1234): body"), 1234);
        // overflow -> 0, like `toIntOrNull() ?: 0`
        assert_eq!(pid("1701850000.123 10234 9999999999 5678 I Tag: body"), 0);
        // unprefixed lines never carry a pid
        assert_eq!(pid("    at com.foo.Bar.baz(Bar.kt:1)"), 0);
        assert_eq!(pid(""), 0);
    }

    #[test]
    fn scan_crash_lines_trailing_newline_yields_empty_line() {
        use super::{scan_crash_lines, CRASH_LINE_BLANK};

        let units: Vec<u16> = "token=abcd1234efgh\n".encode_utf16().collect();
        let mut out = Vec::new();
        scan_crash_lines(&units, &mut out);
        // "token=..." has no standard prefix; the trailing '\n' makes a final empty line
        assert_eq!(out.len(), 8);
        assert_eq!(out[4], units.len() as i32);
        assert_eq!(out[5], -1);
        assert!(out[6] & CRASH_LINE_BLANK != 0);
        assert_eq!(out[7], 0);
    }
}
