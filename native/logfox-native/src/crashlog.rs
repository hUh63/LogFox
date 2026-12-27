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
    unit >= 0x30 && unit <= 0x39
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

    for position in index..index + count {
        if !is_digit(units[position]) {
            return None;
        }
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
/// timestamp; returns the body start index.
fn prefix_after_stamp(units: &[u16], index: usize, with_uid: bool) -> Option<usize> {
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
    i = take_digits(units, i, 1, 10)?;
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

    Some(body)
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

/// `^\s*[VDIWEFAS]\s+[^\s:]{1,64}:(?:\s([\s\S]*))?$`
fn brief_body_start(units: &[u16]) -> Option<usize> {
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

    after_brief_colon(units, i)
}

/// `^\s*[VDIWEFAS]/[^(:]{1,64}\(\s*\d+\):(?:\s([\s\S]*))?$`
fn brief_pid_body_start(units: &[u16]) -> Option<usize> {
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

    if i >= units.len() || units[i] != b')' as u16 {
        return None;
    }

    i += 1;

    if i >= units.len() || units[i] != b':' as u16 {
        return None;
    }

    after_brief_colon(units, i)
}

/// Body start index after a standard logcat prefix, or `None` when the line has no standard
/// prefix (the same gating as `CrashLogAnalyzer.bodyOf`: only digit-led lines try the
/// timestamp formats and only whitespace/level-led lines try the brief formats).
pub fn strip_prefix_body_start(units: &[u16]) -> Option<usize> {
    let first = match units.first() {
        Some(first) => *first,
        None => return None,
    };

    if is_digit(first) {
        if units.len() > 2 && is_digit(units[1]) && units[2] == b'-' as u16 {
            let stamp = take_threadtime(units, 0)?;

            if let Some(body) = prefix_after_stamp(units, stamp, true) {
                return Some(body);
            }

            prefix_after_stamp(units, stamp, false)
        } else {
            let stamp = take_epoch(units, 0)?;

            if let Some(body) = prefix_after_stamp(units, stamp, true) {
                return Some(body);
            }

            prefix_after_stamp(units, stamp, false)
        }
    } else if is_level(first) || is_space(first) {
        if let Some(body) = brief_body_start(units) {
            return Some(body);
        }

        brief_pid_body_start(units)
    } else {
        None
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
}
