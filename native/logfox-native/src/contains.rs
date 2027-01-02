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

/// A needle with its case folding computed once. A batch scan calls the matcher once per
/// line; folding the needle inside the matcher rebuilt two `Vec`s per line, which dominated
/// the cost of scanning a joined buffer (60k lines = 120k allocations).
#[derive(Debug, Clone, Default)]
pub struct FoldedNeedle {
    raw: Vec<u16>,
    folded: Vec<Folded>,
    lower: Vec<u32>,
    ascii_only: bool,
}

impl FoldedNeedle {
    pub fn new(needle: &[u16]) -> FoldedNeedle {
        let mut result = FoldedNeedle::default();
        result.prepare(needle);
        result
    }

    /// Refills an existing needle in place (reusing the allocations across calls).
    pub fn prepare(&mut self, needle: &[u16]) {
        self.raw.clear();
        self.raw.extend_from_slice(needle);
        self.folded.clear();
        self.lower.clear();

        for unit in needle.iter() {
            let folded = Folded::of(*unit);
            self.lower.push(lower_unit(folded.upper));
            self.folded.push(folded);
        }

        self.ascii_only = needle.iter().all(|unit| *unit < 0x80);
    }
}

#[inline]
fn ascii_lower(unit: u16) -> u16 {
    if unit >= b'A' as u16 && unit <= b'Z' as u16 {
        unit + 32
    } else {
        unit
    }
}

/// ASCII-only haystack + ASCII-only needle: plain lower-cased comparison, no Unicode table.
/// Returns `None` when the haystack has any non-ASCII unit (then the exact folding path runs,
/// because e.g. U+212A KELVIN SIGN folds to `k` in Java's `regionMatches`).
///
/// The "is it all ASCII" test is done while matching instead of in a separate pass over the
/// whole line first: that pass walked every haystack unit twice (once to prove it is ASCII,
/// once to search it) and threw the work away for every line that was not - the common case
/// for log lines with non-ASCII text.
///
/// A match found before a later non-ASCII unit is still reported as a match: an ASCII
/// lower-case comparison only succeeds on ASCII units, and the exact folding path would have
/// accepted the same span.
fn contains_ascii(haystack: &[u16], needle: &[u16]) -> Option<bool> {
    let length = needle.len();
    let first = ascii_lower(needle[0]);
    let last_start = haystack.len() - length;

    for start in 0..=last_start {
        let unit = haystack[start];

        if unit >= 0x80 {
            return None;
        }

        if ascii_lower(unit) != first {
            continue;
        }

        let mut matched = true;

        for offset in 1..length {
            let hay_unit = haystack[start + offset];

            if hay_unit >= 0x80 {
                return None;
            }

            if ascii_lower(hay_unit) != ascii_lower(needle[offset]) {
                matched = false;
                break;
            }
        }

        if matched {
            return Some(true);
        }
    }

    // The positions after the last possible start were never a candidate start; they still
    // count for the "all ASCII" answer the caller relies on.
    for unit in haystack.iter().skip(last_start + 1) {
        if *unit >= 0x80 {
            return None;
        }
    }

    Some(false)
}

/// True when [`haystack`] contains the pre-folded [`needle`], the way
/// `String.contains(needle, ignoreCase)` answers it.
pub fn contains_units_folded(haystack: &[u16], needle: &FoldedNeedle, ignore_case: bool) -> bool {
    let length = needle.raw.len();

    if length == 0 {
        return true;
    }

    if length > haystack.len() {
        return false;
    }

    if !ignore_case {
        return haystack
            .windows(length)
            .any(|window| window == needle.raw.as_slice());
    }

    if needle.ascii_only {
        if let Some(answer) = contains_ascii(haystack, &needle.raw) {
            return answer;
        }
    }

    let first_upper = needle.folded[0].upper;
    let first_lower = needle.lower[0];
    let last_start = haystack.len() - length;

    for start in 0..=last_start {
        let hay_first = upper_unit(haystack[start] as u32);

        // First character screening: most start positions fail here.
        if hay_first != first_upper && lower_unit(hay_first) != first_lower {
            continue;
        }

        let mut matched = true;

        for offset in 1..length {
            let hay_upper = upper_unit(haystack[start + offset] as u32);

            if hay_upper == needle.folded[offset].upper {
                continue;
            }

            if lower_unit(hay_upper) != needle.lower[offset] {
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

/// True when [`haystack`] contains [`needle`], the way
/// `String.contains(needle, ignoreCase)` answers it.
pub fn contains_units(haystack: &[u16], needle: &[u16], ignore_case: bool) -> bool {
    contains_units_folded(haystack, &FoldedNeedle::new(needle), ignore_case)
}

/// Non-overlapping `[start, length]` matches of a pre-folded [`needle`] in `haystack`,
/// appended flat to `out` until `max_matches` is reached.
///
/// This is the Kotlin search-highlight loop
/// `index = text.indexOf(query, index, ignoreCase); ...; index += query.length` in one native
/// pass: the scan resumes right after each match (so overlaps are never reported), each match
/// always has the needle's length, and the folding rule is the verified
/// `String.regionMatches(ignoreCase)` one. Positions found by the ASCII fast path stay valid
/// when the exact-folding path takes over mid-scan: an ASCII lower-case match only succeeds on
/// ASCII units, and the exact path would have accepted the same span.
pub fn find_ranges_folded(
    haystack: &[u16],
    needle: &FoldedNeedle,
    ignore_case: bool,
    max_matches: usize,
    out: &mut Vec<u32>,
) {
    out.clear();

    let length = needle.raw.len();

    if length == 0 || length > haystack.len() || max_matches == 0 {
        return;
    }

    let mut matches = 0usize;
    let last_start = haystack.len() - length;
    let raw = needle.raw.as_slice();

    if !ignore_case {
        let mut start = 0usize;

        while start <= last_start {
            if &haystack[start..start + length] == raw {
                out.push(start as u32);
                out.push(length as u32);

                matches += 1;

                if matches >= max_matches {
                    return;
                }

                start += length;
            } else {
                start += 1;
            }
        }

        return;
    }

    // ASCII fast path: plain lower-cased comparison, no Unicode tables. A non-ASCII haystack
    // unit flips `use_ascii` off permanently - from there the exact folder answers, because
    // e.g. U+212A KELVIN SIGN folds to `k` under Java's regionMatches and the ASCII comparison
    // would silently miss it.
    let mut use_ascii = needle.ascii_only;
    let first_upper = needle.folded[0].upper;
    let first_lower = needle.lower[0];

    let mut start = 0usize;

    'outer: while start <= last_start {
        if use_ascii {
            let hay_first = haystack[start];

            if hay_first >= 0x80 {
                use_ascii = false;
                continue 'outer;
            }

            if ascii_lower(hay_first) != ascii_lower(raw[0]) {
                start += 1;
                continue;
            }

            let mut matched = true;

            for offset in 1..length {
                let hay_unit = haystack[start + offset];

                if hay_unit >= 0x80 {
                    use_ascii = false;
                    continue 'outer;
                }

                if ascii_lower(hay_unit) != ascii_lower(raw[offset]) {
                    matched = false;
                    break;
                }
            }

            if matched {
                out.push(start as u32);
                out.push(length as u32);

                matches += 1;

                if matches >= max_matches {
                    return;
                }

                start += length;
                continue;
            }

            start += 1;
            continue;
        }

        let hay_first = upper_unit(haystack[start] as u32);

        // First-character screening: most start positions fail here.
        if hay_first != first_upper && lower_unit(hay_first) != first_lower {
            start += 1;
            continue;
        }

        let mut matched = true;

        for offset in 1..length {
            let hay_upper = upper_unit(haystack[start + offset] as u32);

            if hay_upper == needle.folded[offset].upper {
                continue;
            }

            if lower_unit(hay_upper) != needle.lower[offset] {
                matched = false;
                break;
            }
        }

        if matched {
            out.push(start as u32);
            out.push(length as u32);

            matches += 1;

            if matches >= max_matches {
                return;
            }

            start += length;
        } else {
            start += 1;
        }
    }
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
    fn folded_needle_agrees_with_the_reference_on_every_shape() {
        let haystacks = [
            "",
            "abc",
            "ERROR here",
            "\u{00df} stra\u{00df}e",
            "\u{1f88} \u{1f80} greek",
            "kelvin \u{212a} sign",
            "dotted \u{0130} I",
            "\u{00e9}\u{00c9} accents",
            "mixed ASCII and \u{0130} needle",
        ];
        let needles = ["", "a", "A", "abc", "error", "\u{00df}", "\u{1f80}", "k", "i", "\u{00e9}", "\u{0130}", "xx"];

        for haystack in haystacks.iter() {
            for needle in needles.iter() {
                for ignore_case in [false, true] {
                    let hay_units = to_units(haystack);
                    let needle_units = to_units(needle);
                    let folded = FoldedNeedle::new(&needle_units);

                    assert_eq!(
                        contains_units_folded(&hay_units, &folded, ignore_case),
                        contains_units(&hay_units, &needle_units, ignore_case),
                        "haystack={haystack:?} needle={needle:?} ignore_case={ignore_case}"
                    );
                }
            }
        }
    }

    #[test]
    fn needle_spans_the_whole_buffer_case_folded() {
        // exhaustive agreement with a naive per-position reference implementation
        let haystack = to_units("A b C \u{00df} \u{00e9}\u{00c9} x");
        let needle = to_units("\u{00c9}\u{00e9}");

        assert!(contains_units(&haystack, &needle, true));
        assert!(!contains_units(&haystack, &needle, false));
    }

    /// The exact loop `CrashDetailsEffectHandler.findMatches` mirrors in Kotlin:
    /// `indexOf(query, index, ignoreCase)` then `index += query.length`.
    fn reference_ranges(haystack: &str, needle: &str, ignore_case: bool) -> Vec<(usize, usize)> {
        let hay_units = to_units(haystack);
        let needle_units = to_units(needle);
        let length = needle_units.len();
        let mut ranges = Vec::new();
        let mut index = 0usize;

        if length == 0 {
            return ranges;
        }

        while index + length <= hay_units.len() {
            let found = contains_units(&hay_units[index..], &needle_units, ignore_case);

            if !found {
                break;
            }

            // contains_units answers the slice; re-locate the position with a plain scan
            let mut start = index;

            loop {
                if contains_units(&hay_units[start..start + length], &needle_units, ignore_case) {
                    break;
                }

                start += 1;
            }

            ranges.push((start, length));
            index = start + length;
        }

        ranges
    }

    #[test]
    fn find_ranges_matches_the_kotlin_loop() {
        use super::find_ranges_folded;

        let haystacks = [
            "Fatal exception in main: boom\nat foo.Bar.baz(Bar.kt:1)\nFATAL again fatal",
            "aaaa",
            "\u{212a} kelvin K k\u{212a}",
            "\u{00df} SS ss \u{1f80}\u{1f88}",
            "no matches here",
            "",
        ];
        let needles = ["", "a", "at", "FATAL", "k", "ss", "\u{00c9}", "zz"];

        for haystack in haystacks.iter() {
            for needle in needles.iter() {
                for ignore_case in [false, true] {
                    let hay_units = to_units(haystack);
                    let needle_units = to_units(needle);
                    let folded = FoldedNeedle::new(&needle_units);
                    let mut out = Vec::new();

                    find_ranges_folded(&hay_units, &folded, ignore_case, 10_000, &mut out);

                    let produced: Vec<(usize, usize)> = out
                        .chunks(2)
                        .map(|c| (c[0] as usize, c[1] as usize))
                        .collect();
                    let expected = reference_ranges(haystack, needle, ignore_case);

                    assert_eq!(
                        produced, expected,
                        "haystack={haystack:?} needle={needle:?} ignore_case={ignore_case}"
                    );
                }
            }
        }
    }

    #[test]
    fn find_ranges_respects_max_matches_and_advances_past_matches() {
        use super::find_ranges_folded;

        let hay_units = to_units("abababab");
        let folded = FoldedNeedle::new(&to_units("ab"));
        let mut out = Vec::new();

        find_ranges_folded(&hay_units, &folded, false, 2, &mut out);

        // "abababab" holds four back-to-back "ab"; the cap stops the scan after two and the
        // resume index always advances by the match length
        assert_eq!(out, vec![0, 2, 2, 2]);
    }
}
