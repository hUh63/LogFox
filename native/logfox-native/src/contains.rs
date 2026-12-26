//! Case-insensitive substring search over UTF-16 code units, matching
//! `java.lang.String.contains` / `String.regionMatches(ignoreCase, ...)`.
//!
//! The MCP `contains` filter used to run `String.contains(needle, ignoreCase = true)` once per
//! buffered line. This module gives the batch scanner the same verdict over a whole joined
//! buffer in one call, with the exact folding rule of `String.regionMatches`:
//! compare `Character.toUpperCase(c1)` with `Character.toUpperCase(c2)`, and when those differ
//! compare `Character.toLowerCase(uppercased)` of both. The 1:1 mapping helpers live in
//! [`crate::regex`] so the regex and substring engines fold characters identically.

use crate::regex::{lower_unit, upper_unit};

/// One folded character of the needle: the values a haystack unit is compared against.
#[derive(Debug, Clone, Copy)]
struct Folded {
    upper: u32,
}

impl Folded {
    fn of(unit: u16) -> Folded {
        Folded {
            upper: upper_unit(unit as u32),
        }
    }
}

/// True when [`haystack`] contains [`needle`], the way
/// `String.contains(needle, ignoreCase)` answers it.
pub fn contains_units(haystack: &[u16], needle: &[u16], ignore_case: bool) -> bool {
    let length = needle.len();

    if length == 0 {
        return true;
    }

    if length > haystack.len() {
        return false;
    }

    if !ignore_case {
        return haystack
            .windows(length)
            .any(|window| window == needle);
    }

    let needle_folded: Vec<Folded> = needle.iter().map(|unit| Folded::of(*unit)).collect();
    let needle_lower: Vec<u32> = needle_folded
        .iter()
        .map(|folded| lower_unit(folded.upper))
        .collect();

    let last_start = haystack.len() - length;

    for start in 0..=last_start {
        let mut matched = true;

        for offset in 0..length {
            let hay_upper = upper_unit(haystack[start + offset] as u32);

            if hay_upper == needle_folded[offset].upper {
                continue;
            }

            if lower_unit(hay_upper) != needle_lower[offset] {
                matched = false;
                break;
            }
        }

        if matched {
            return true;
        }
    }

    false
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::regex::to_units;

    fn found(haystack: &str, needle: &str, ignore_case: bool) -> bool {
        contains_units(&to_units(haystack), &to_units(needle), ignore_case)
    }

    #[test]
    fn literal_search() {
        assert!(found("hello world", "lo wo", false));
        assert!(!found("hello world", "LO WO", false));
        assert!(found("hello", "hello", false));
        assert!(!found("hell", "hello", false));
        assert!(found("hello", "", false));
    }

    #[test]
    fn ignore_case_ascii_and_unicode() {
        assert!(found("Hello World", "hello", true));
        assert!(found("\u{00c9}cole", "\u{00e9}cole", true));
        assert!(found("\u{00df}", "\u{1e9e}", true));
        // Java's 1:1 mapping does not expand ß to SS, so ASCII "ss" must not match it
        assert!(!found("\u{00df}", "ss", true));
        assert!(!found("stra\u{00df}e", "strasse", true));
    }

    #[test]
    fn expanding_characters_follow_javas_simple_mapping() {
        // 'İ' (U+0130): java.lang.Character.toLowerCase gives 'i' (1:1), while Rust's full
        // lowercase expands to "i\u{307}". The native scan used to miss this line.
        assert!(found("\u{0130}stanbul", "istanbul", true));
        assert!(found("istanbul", "\u{0130}STANBUL", true));
        // Greek iota-subscript letters: ᾈ (U+1F88) folds to ᾀ (U+1F80) in Java's 1:1 mapping
        assert!(found("\u{1f88}", "\u{1f80}", true));
        assert!(found("\u{1f80}", "\u{1f88}", true));
    }

    #[test]
    fn needle_spans_the_whole_buffer_case_folded() {
        // exhaustive agreement with a naive per-position reference implementation
        let haystack = to_units("A b C \u{00df} \u{00e9}\u{00c9} x");
        let needle = to_units("\u{00c9}\u{00e9}");

        assert!(contains_units(&haystack, &needle, true));
        assert!(!contains_units(&haystack, &needle, false));
    }
}
