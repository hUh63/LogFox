//! The «only credentials / secrets» log filter (`LogSecretFocus`) as one linear scan.
//!
//! When the filter is enabled every buffered line ran four `java.util.regex` patterns: a JWT
//! (`eyJ...`), a labelled secret (`password=...`), a hex digest (32..128) and a long base64
//! blob (40+). None of them needs the regex engine: they are ASCII character classes with
//! boundary checks, reproduced here over UTF-16 code units exactly like the Kotlin patterns
//! (which are case-sensitive except for the `(?i)` label prefix, ASCII whitespace is `\s`).

/// Same verdict as `LogSecretFocus.matches` for the content of a line.
pub fn contains_secret(units: &[u16]) -> bool {
    if units.len() < 16 {
        return false;
    }

    if contains_jwt(units) {
        return true;
    }

    // contains_labeled_secret already requires `=` or `:` right after the label; a separate
    // whole-line has_separator() pre-pass only added another linear scan of every line.
    if contains_labeled_secret(units) {
        return true;
    }

    if units.len() >= 32 && contains_hex_digest(units) {
        return true;
    }

    if units.len() >= 40 && contains_long_base64(units) {
        return true;
    }

    false
}

#[inline]
fn is_b64url(unit: u16) -> bool {
    // [A-Za-z0-9_-]
    matches!(unit, 0x41..=0x5A | 0x61..=0x7A | 0x30..=0x39 | 0x2D | 0x5F)
}

/// `eyJ[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}`
fn contains_jwt(units: &[u16]) -> bool {
    let length = units.len();

    if length < 23 {
        return false;
    }

    let mut index = 0;

    while index + 3 <= length {
        if units[index] == 0x65 && units[index + 1] == 0x79 && units[index + 2] == 0x4A {
            let mut cursor = index + 3;
            let first = cursor;

            while cursor < length && is_b64url(units[cursor]) {
                cursor += 1;
            }

            if cursor - first >= 6 && cursor < length && units[cursor] == 0x2E {
                cursor += 1;
                let second = cursor;

                while cursor < length && is_b64url(units[cursor]) {
                    cursor += 1;
                }

                if cursor - second >= 6 && cursor < length && units[cursor] == 0x2E {
                    cursor += 1;
                    let third = cursor;

                    while cursor < length && is_b64url(units[cursor]) {
                        cursor += 1;
                    }

                    if cursor - third >= 6 {
                        return true;
                    }
                }
            }
        }

        index += 1;
    }

    false
}

const LABELS: [&[u8]; 12] = [
    b"password",
    b"passwd",
    b"pwd",
    b"secret",
    b"token",
    b"apikey",
    b"api_key",
    b"authorization",
    b"private_key",
    b"privatekey",
    b"access_key",
    b"accesskey",
];

#[inline]
fn ascii_lower(unit: u16) -> u16 {
    if (0x41..=0x5A).contains(&unit) {
        unit + 0x20
    } else {
        unit
    }
}

fn starts_with_label(units: &[u16], from: usize, label: &[u8]) -> bool {
    if from + label.len() > units.len() {
        return false;
    }

    for (offset, byte) in label.iter().enumerate() {
        if ascii_lower(units[from + offset]) != *byte as u16 {
            return false;
        }
    }

    true
}

/// Java regex `\s` (ASCII whitespace only: space, tab, LF, VT, FF, CR).
#[inline]
fn is_ascii_space(unit: u16) -> bool {
    matches!(unit, 0x20 | 0x09 | 0x0A | 0x0B | 0x0C | 0x0D)
}

/// `(?i)(?:password|passwd|pwd|secret|token|apikey|api_key|authorization|private_?key|access_?key)\s*[=:]\s*\S{4,}`
fn contains_labeled_secret(units: &[u16]) -> bool {
    let length = units.len();
    let mut index = 0;

    while index < length {
        // Every label starts with p, s, t or a: one branch per position instead of trying all
        // twelve labels (12 x lower-cased first-char compares) at every single character.
        if !matches!(ascii_lower(units[index]), 0x70 | 0x73 | 0x74 | 0x61) {
            index += 1;
            continue;
        }

        for label in LABELS.iter() {
            if !starts_with_label(units, index, label) {
                continue;
            }

            let mut cursor = index + label.len();

            while cursor < length && is_ascii_space(units[cursor]) {
                cursor += 1;
            }

            if cursor >= length || (units[cursor] != 0x3D && units[cursor] != 0x3A) {
                continue;
            }

            cursor += 1;

            while cursor < length && is_ascii_space(units[cursor]) {
                cursor += 1;
            }

            let value_start = cursor;

            while cursor < length && !is_ascii_space(units[cursor]) {
                cursor += 1;
            }

            if cursor - value_start >= 4 {
                return true;
            }
        }

        index += 1;
    }

    false
}

#[inline]
fn is_hex(unit: u16) -> bool {
    matches!(unit, 0x30..=0x39 | 0x41..=0x46 | 0x61..=0x66)
}

/// `(?<![0-9a-fA-F])[0-9a-fA-F]{32,128}(?![0-9a-fA-F])`: a maximal run of 32..128 hex chars.
fn contains_hex_digest(units: &[u16]) -> bool {
    let length = units.len();
    let mut index = 0;

    while index < length {
        if !is_hex(units[index]) {
            index += 1;
            continue;
        }

        let start = index;

        while index < length && is_hex(units[index]) {
            index += 1;
        }

        let run = index - start;

        if (32..=128).contains(&run) {
            return true;
        }
    }

    false
}

#[inline]
fn is_base64(unit: u16) -> bool {
    // [A-Za-z0-9+/]
    matches!(unit, 0x41..=0x5A | 0x61..=0x7A | 0x30..=0x39 | 0x2B | 0x2F)
}

#[inline]
fn is_base64_or_pad(unit: u16) -> bool {
    is_base64(unit) || unit == 0x3D
}

/// `(?<![A-Za-z0-9+/])[A-Za-z0-9+/]{40,}={0,2}(?![A-Za-z0-9+/=])`
fn contains_long_base64(units: &[u16]) -> bool {
    let length = units.len();
    let mut index = 0;

    while index < length {
        if !is_base64(units[index]) {
            index += 1;
            continue;
        }

        let start = index;

        while index < length && is_base64(units[index]) {
            index += 1;
        }

        let run = index - start;

        if run >= 40 {
            let mut cursor = index;
            let mut pads = 0;

            while cursor < length && pads < 2 && units[cursor] == 0x3D {
                cursor += 1;
                pads += 1;
            }

            if cursor >= length || !is_base64_or_pad(units[cursor]) {
                return true;
            }
        }
    }

    false
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hit(text: &str) -> bool {
        contains_secret(&text.encode_utf16().collect::<Vec<u16>>())
    }

    #[test]
    fn length_guard_matches_kotlin() {
        assert!(!hit("pwd=abcd"));
        assert!(hit("INFO pwd=abcd tail"));
    }

    #[test]
    fn jwt_needs_three_segments_of_six() {
        assert!(hit("INFO eyJabcdef.abcdef.abcdef tail"));
        assert!(hit("INFO eyJabcdefghij.klmnop.qrstuv tail"));
        assert!(!hit("INFO eyJabcde.abcdef.abcdef tail"));
        assert!(!hit("INFO eyJabcdef.abcde.abcdef tail"));
        assert!(!hit("INFO eyJabcdef.abcdef.abcde tail"));
        assert!(!hit("INFO eyJabcdef.abcdef tail"));
    }

    #[test]
    fn labeled_secret_is_ascii_case_insensitive_with_spacing() {
        assert!(hit("INFO password = abcd"));
        assert!(hit("INFO PASSWORD:abcd"));
        assert!(hit("INFO Token  :  abcd"));
        assert!(hit("INFO api_key=abcd"));
        assert!(hit("INFO apiKey=abcd"));
        assert!(hit("INFO private_key = abcd"));
        assert!(hit("INFO privatekey=abcd"));
        assert!(hit("INFO access_key=abcd"));
        assert!(hit("INFO accesskey=abcd"));
        assert!(hit("INFO authorization: Bearer"));
        assert!(!hit("INFO password=abc"));
        assert!(!hit("INFO password abcd"));
        assert!(!hit("INFO private key=abcd"));
        assert!(!hit("INFO pass=abcd"));
        assert!(!hit("INFO password==ab"));
    }

    #[test]
    fn hex_digest_is_a_run_of_32_to_128() {
        assert!(hit(&format!("INFO {}", "a".repeat(32))));
        assert!(hit(&format!("INFO {}", "F".repeat(128))));
        assert!(!hit(&format!("INFO {}", "a".repeat(31))));
        // A 129-char hex run still matches the long-base64 rule (hex chars are base64 chars)
        assert!(hit(&format!("INFO {}", "a".repeat(129))));
        // ... so check the upper bound of the hex rule itself
        assert!(!contains_hex_digest(&"a".repeat(129).encode_utf16().collect::<Vec<u16>>()));
        assert!(hit(&format!("INFO xg{}gz", "0123456789abcdef".repeat(2))));
    }

    #[test]
    fn long_base64_needs_40_and_valid_padding() {
        // Use 'Z' (a base64 letter that is not a hex digit): 'A'..'F' would also trigger the
        // hex-digest rule, which would hide whether the base64 rule itself matched.
        assert!(hit(&format!("INFO {}!!", "Z".repeat(40))));
        assert!(hit(&format!("INFO {}== tail", "QUJD".repeat(10))));
        assert!(!hit(&format!("INFO {}", "Z".repeat(39))));
        assert!(!hit(&format!("INFO {}===", "Z".repeat(40))));
        assert!(!hit(&format!("INFO {}==x", "Z".repeat(40))));
        // The Kotlin lookbehind only excludes [A-Za-z0-9+/], so a preceding '=' is allowed.
        assert!(hit(&format!("INFO ={}", "Z".repeat(40))));
    }
}
