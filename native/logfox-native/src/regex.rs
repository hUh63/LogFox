//! Linear-time regular expression engine: a Rust port of
//! `app/src/main/kotlin/com/f0x1d/logfox/mcp/impl/regex/LinearRegex.kt`.
//!
//! The Kotlin engine is a Thompson NFA simulated with a Pike VM: one state set per input
//! character, so a match costs `O(length x states)` for every pattern - including `(a+)+$`,
//! which makes a backtracking engine (`java.util.regex`) exponential in the input length.
//!
//! This port keeps the *semantics* of the Kotlin engine exactly:
//!
//! * the same Thompson construction (same parser, same `MAX_REPEAT` 64, same `MAX_STATES`
//!   10 000, same "unsupported" constructs: backreferences, lookaround, group modifiers,
//!   misplaced anchors),
//! * the same simulation loop, including `^`/`$` anchoring, the "restart at every position"
//!   rule of an unanchored search, and the per-match work budget (`MAX_WORK_PER_MATCH`
//!   4 000 000 state visits, checked every 64 positions),
//! * matching over UTF-16 code units, because that is what `java.lang.Char` (and therefore the
//!   Kotlin engine) sees. Input is expanded to UTF-16 units before scanning, so an astral
//!   character is two units here exactly as it is there.
//!
//! What differs is only how the work is expressed: flat `i32` arrays instead of `ArrayList`,
//! a pre-merged, sorted range table per character class, and a 128-bit ASCII bitmap per
//! matcher so the inner test for ASCII input is one shift-and-mask instead of a range walk.
//! Merging the ranges of one class cannot change which characters the class accepts, and the
//! bitmap is built from the merged set - both are pure lookups on the same set.

/// Marker for an accepting state in the state sets.
const ACCEPT: i32 = -2;

/// "No outgoing edge".
const NO_STATE: i32 = -1;

/// Repetition bounds are expanded at compile time; this keeps the NFA small.
const MAX_REPEAT: u32 = 64;

/// Upper bound of NFA states (nested quantifiers multiply: `(a{64}){64}` is ~4160 states,
/// one more level is 262 144). Same bound as the Kotlin engine.
pub const MAX_STATES: usize = 10_000;

/// Work one match may do before the pattern is called too expensive.
pub const MAX_WORK_PER_MATCH: u64 = 4_000_000;

/// Steps between two budget checks (a power of two, it is used as a mask).
const WORK_CHECK_EVERY: usize = 64;

/// Deepest group nesting the recursive descent parser accepts. Deeper patterns are reported
/// as unsupported (the Kotlin parser keeps its own behaviour) instead of overflowing the
/// native stack, which a `panic`/SIGSEGV in an `extern "system"` function cannot survive.
const MAX_NESTING_DEPTH: usize = 64;

/// Deepest state chain [`Compiler::clone_state`] walks recursively. A chain this long would
/// overflow the calling thread's native stack, which an `extern "system"` entry point cannot
/// survive (SIGSEGV, not catchable); such patterns are reported as unsupported instead.
const MAX_CLONE_DEPTH: usize = 512;

/// A pattern construct the linear engine cannot express, or a pattern too large to compile.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Unsupported(pub String);

impl Unsupported {
    fn new(reason: &str) -> Self {
        Unsupported(reason.to_string())
    }
}

impl std::fmt::Display for Unsupported {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "linear regex engine cannot handle {}", self.0)
    }
}

/// Result of one match attempt.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Outcome {
    Matched,
    NoMatch,
    /// The run hit [`MAX_WORK_PER_MATCH`].
    BudgetExceeded,
}

/// One character class: a set of code-unit ranges, optionally negated, or "any character".
///
/// `ascii` is a bitmap of the merged range set over `0..128`; it is the fast path for ASCII
/// input (log lines are almost entirely ASCII) and never changes the accepted set: it is built
/// from the same ranges the slow path walks.
#[derive(Clone, Copy)]
pub(crate) struct Matcher {
    /// Offset into the merged range pool (in `u32` slots, two per range).
    lo: u32,
    /// Number of ranges.
    len: u32,
    negated: bool,
    any: bool,
    ascii: u128,
}

/// The line terminators `java.util.regex` excludes from `.` and accepts before at `$`.
#[inline]
fn is_line_terminator(code: u32) -> bool {
    matches!(code, 0x0A | 0x0D | 0x85 | 0x2028 | 0x2029)
}

/// Whether `$` (non-MULTILINE) may match at `position`: end of input, before a single final
/// line terminator, or before a final CRLF pair (at the CR, never between CR and LF).
fn end_anchor_allowed(anchored_end: bool, text: &[u16], position: usize) -> bool {
    if !anchored_end {
        return true;
    }

    let length = text.len();

    if position == length {
        return true;
    }

    if length >= 1 && position == length - 1 {
        let last = text[length - 1] as u32;

        return is_line_terminator(last)
            && !(last == 0x0A && length >= 2 && text[length - 2] == b'\r' as u16);
    }

    if length >= 2 && position == length - 2 {
        return text[position] == b'\r' as u16 && text[position + 1] == b'\n' as u16;
    }

    false
}

impl Matcher {
    #[inline]
    fn matches(&self, code: u32, ranges: &[u32], ignore_case: bool) -> bool {
        if self.any {
            // `.` is "any character except a line terminator" in java.util.regex (LF, CR, NEL,
            // U+2028, U+2029), not only LF.
            return !is_line_terminator(code);
        }

        let mut hit = self.hit(code, ranges);

        if !hit && ignore_case {
            // Same order as the Kotlin matcher: plain, lowercase, uppercase
            let lower = lower_unit(code);

            if lower != code {
                hit = self.hit(lower, ranges);
            }

            if !hit {
                let upper = upper_unit(code);

                if upper != code {
                    hit = self.hit(upper, ranges);
                }
            }
        }

        hit != self.negated
    }

    #[inline]
    fn hit(&self, code: u32, ranges: &[u32]) -> bool {
        if code < 128 {
            return (self.ascii >> code) & 1 != 0;
        }

        let base = self.lo as usize;
        let count = self.len as usize;

        let mut index = 0;

        while index < count {
            let low = ranges[base + index * 2];
            let high = ranges[base + index * 2 + 1];

            if code >= low && code <= high {
                return true;
            }

            index += 1;
        }

        false
    }
}

/// Simple (1:1) lowercase mapping, like `java.lang.Character.toLowerCase(char)` which is what
/// Kotlin's `Char.lowercaseChar()` uses. Full case folding (`to_lowercase` can expand to
/// several characters) is deliberately not used: the NFA consumes one code unit per step.
#[inline]
pub(crate) fn lower_unit(code: u32) -> u32 {
    if code < 128 {
        if (b'A' as u32..=b'Z' as u32).contains(&code) {
            code + 32
        } else {
            code
        }
    } else {
        match char::from_u32(code) {
            // Only a 1:1 mapping is the same thing as Java's Character.toLowerCase(char).
            // Rust's full mapping expands a few code points to several characters; taking the
            // first one of those produced verdicts the Kotlin engine can never reproduce.
            Some(c) => {
                let mut mapped = c.to_lowercase();
                match (mapped.next(), mapped.next()) {
                    (Some(first), None) => first as u32,
                    // Java does a 1:1 (simple) mapping where Rust's full mapping expands:
                    // U+0130 LATIN CAPITAL LETTER I WITH DOT ABOVE -> 'i', and the Greek
                    // iota-subscript letters (U+1F88.. -> U+1F80.., U+1FBC -> U+1FB3, ...).
                    // Without this the native `contains` scan missed lines the Kotlin
                    // engine matched.
                    _ => simple_lower_fallback(code),
                }
            }
            None => code,
        }
    }
}

/// Simple (1:1) lowercase mapping of characters whose full mapping expands, matching
/// `java.lang.Character.toLowerCase(char)`.
fn simple_lower_fallback(code: u32) -> u32 {
    match code {
        0x0130 => 0x0069,             // İ -> i
        0x1F88..=0x1F8F => code - 8,  // ᾈ..ᾏ -> ᾀ..ᾇ
        0x1F98..=0x1F9F => code - 8,  // ᾘ..ᾟ -> ᾐ..ᾗ
        0x1FA8..=0x1FAF => code - 8,  // ᾨ..ᾯ -> ᾠ..ᾧ
        0x1FBC => 0x1FB3,             // ᾼ -> ᾳ
        0x1FCC => 0x1FC3,             // ῌ -> ῃ
        0x1FFC => 0x1FF3,             // ῼ -> ῳ
        _ => code,
    }
}

/// Simple (1:1) uppercase mapping of characters whose full mapping expands, matching
/// `java.lang.Character.toUpperCase(char)`.
fn simple_upper_fallback(code: u32) -> u32 {
    match code {
        0x1F80..=0x1F87 => code + 8,  // ᾀ..ᾇ -> ᾈ..ᾏ
        0x1F90..=0x1F97 => code + 8,  // ᾐ..ᾗ -> ᾘ..ᾟ
        0x1FA0..=0x1FA7 => code + 8,  // ᾠ..ᾧ -> ᾨ..ᾯ
        0x1FB3 => 0x1FBC,             // ᾳ -> ᾼ
        0x1FC3 => 0x1FCC,             // ῃ -> ῌ
        0x1FF3 => 0x1FFC,             // ῳ -> ῼ
        _ => code,
    }
}

/// Simple (1:1) uppercase mapping, the counterpart of [`lower_unit`].
#[inline]
pub(crate) fn upper_unit(code: u32) -> u32 {
    if code < 128 {
        if (b'a' as u32..=b'z' as u32).contains(&code) {
            code - 32
        } else {
            code
        }
    } else {
        match char::from_u32(code) {
            // See lower_unit: 'ß'.to_uppercase() is "SS" in Rust, while Java's
            // Character.toUpperCase('ß') is 'ß' itself, so a full expansion must be ignored
            // (taking its first char made 'ß' match an ASCII 'S' under ignore_case).
            Some(c) => {
                let mut mapped = c.to_uppercase();
                match (mapped.next(), mapped.next()) {
                    (Some(first), None) => first as u32,
                    _ => simple_upper_fallback(code),
                }
            }
            None => code,
        }
    }
}

/// A compiled pattern.
pub struct CompiledRegex {
    out1: Vec<i32>,
    out2: Vec<i32>,
    /// Matcher index per state, or [`NO_STATE`] for an epsilon state.
    matcher_of: Vec<i32>,
    matchers: Vec<Matcher>,
    /// Merged, sorted range pairs shared by all matchers.
    ranges: Vec<u32>,
    ignore_case: bool,
    start: i32,
    anchored_start: bool,
    anchored_end: bool,
    /// Is the closure of the start state accepting (a pattern that matches the empty string)?
    start_accept: bool,
    /// Which ASCII characters can be consumed by the closure of the start state. Used to skip
    /// input positions where no match could possibly begin; see the scan loop.
    start_ascii: u128,
}

impl CompiledRegex {
    /// Compiles `pattern`.
    ///
    /// `Err` means "this engine cannot handle that pattern" (backreference, lookaround, group
    /// modifier, misplaced anchor, repetition bound above 64, more than 10 000 states, or a
    /// syntax error) - the caller keeps its own behaviour in that case.
    pub fn compile(pattern: &str, ignore_case: bool) -> Result<CompiledRegex, Unsupported> {
        CompiledRegex::compile_units(&to_units(pattern), ignore_case)
    }

    /// Same as [`CompiledRegex::compile`] over UTF-16 code units (what a JNI string already is).
    pub fn compile_units(units: &[u16], ignore_case: bool) -> Result<CompiledRegex, Unsupported> {
        let mut parser = Parser {
            pat: units,
            index: 0,
            matcher_of: Vec::new(),
            out1: Vec::new(),
            out2: Vec::new(),
            matchers: Vec::new(),
            raw: Vec::new(),
            anchored_start: false,
            anchored_end: false,
            depth: 0,
        };

        let start = parser.parse()?;

        let Parser {
            out1,
            out2,
            matcher_of,
            matchers,
            raw,
            anchored_start,
            anchored_end,
            ..
        } = parser;

        let (merged, matchers) = finalize_matchers(&matchers, &raw);

        let mut compiled = CompiledRegex {
            out1,
            out2,
            matcher_of,
            matchers,
            ranges: merged,
            ignore_case,
            start,
            anchored_start,
            anchored_end,
            start_accept: false,
            start_ascii: 0,
        };

        let (states, accept) = compiled.start_closure();

        compiled.start_accept = accept;
        compiled.start_ascii = compiled.ascii_mask_of(&states);

        Ok(compiled)
    }

    /// The states the closure of the start state consists of, and whether it is accepting.
    fn start_closure(&self) -> (Vec<i32>, bool) {
        let states = self.matcher_of.len();

        let mut marks = vec![0u32; states];
        let mut generation = 0u32;
        let mut stack = vec![0i32; states + 4];
        let mut target: Vec<i32> = Vec::with_capacity(states);
        let mut accept = false;

        closure(
            self,
            &mut marks,
            &mut generation,
            &mut stack,
            &mut target,
            &mut accept,
            &[self.start],
        );

        (target, accept)
    }

    /// The set of ASCII characters at least one of `states` accepts, as a bitmap.
    fn ascii_mask_of(&self, states: &[i32]) -> u128 {
        let mut mask = 0u128;

        for code in 0u32..128 {
            for state in states.iter() {
                let matcher_index = self.matcher_of[*state as usize];

                if matcher_index >= 0
                    && self.matchers[matcher_index as usize].matches(code, &self.ranges, self.ignore_case)
                {
                    mask |= 1u128 << code;
                    break;
                }
            }
        }

        mask
    }

    /// Number of NFA states (the Kotlin engine reports the same number as `stateCount`, and
    /// `SafeRegex` uses it as the compiled weight of its cache).
    pub fn state_count(&self) -> usize {
        self.matcher_of.len()
    }

    pub fn is_ignore_case(&self) -> bool {
        self.ignore_case
    }

    /// `containsMatchIn`: does `text` contain a match?
    ///
    /// `text` is taken as UTF-16 code units, which is what the Kotlin engine matches over.
    pub fn is_match(&self, text: &[u16], runner: &mut Runner) -> Outcome {
        runner.execute(self, text)
    }

    /// Scans every `\n`-separated line of `units`.
    ///
    /// The split matches a Kotlin list of lines joined with '\n' ([`crate::logline::lines_keep_trailing`]):
    /// a trailing newline means the last line is the empty string (the joined text of
    /// `["a", ""]` is `"a\n"`), and empty text is one empty line. The Kotlin caller used to
    /// give up on a batch scan whenever the last line was empty because the plain splitter
    /// dropped that line and every index after it would have been shifted.
    ///
    /// Returns the indices of the lines that match. The scan stops at the first line that
    /// exceeds the work budget, reporting it as [`ScanResult::budget_exceeded_at`].
    pub fn scan_lines(&self, units: &[u16], runner: &mut Runner) -> ScanResult {
        let mut matched = Vec::new();
        let budget_exceeded_at = self.scan_lines_into(units, runner, &mut matched);

        ScanResult {
            matched,
            budget_exceeded_at,
        }
    }

    /// Same as [`CompiledRegex::scan_lines`], but appends the matching line indices to
    /// `matched` instead of allocating a `Vec`: the batch scanner keeps one thread-local
    /// buffer and copies straight into the JVM `int[]` (no intermediate `Vec<jint>`).
    pub fn scan_lines_into(
        &self,
        units: &[u16],
        runner: &mut Runner,
        matched: &mut Vec<u32>,
    ) -> Option<u32> {
        let mut budget_exceeded_at = None;

        for (index, line) in crate::logline::lines_keep_trailing(units).enumerate() {
            match runner.execute(self, line) {
                Outcome::Matched => matched.push(index as u32),
                Outcome::NoMatch => {}
                Outcome::BudgetExceeded => {
                    budget_exceeded_at = Some(index as u32);
                    break;
                }
            }
        }

        budget_exceeded_at
    }
}


/// Work budget of one [`CompiledRegex::find_ranges`] search (state visits over the whole text).
/// Above it the call answers `None` and the caller keeps its own highlight engine: a highlight
/// is never worth a main-thread stall.
pub const MAX_RANGE_WORK: u64 = 2_000_000;

/// Reusable buffers of the span VM ([`CompiledRegex::find_ranges`]).
///
/// One per thread instead of one per match: `marks` is a zero-filled `Vec<u32>` with one slot
/// per NFA state (up to 40 KB for a 10 000-state pattern) and the three thread lists were
/// allocated fresh on every match of every highlighted line.
struct SpanScratch {
    marks: Vec<u32>,
    generation: u32,
    stack: Vec<i32>,
    current: Vec<(i32, u32)>,
    next: Vec<(i32, u32)>,
}

impl SpanScratch {
    fn new() -> Self {
        SpanScratch {
            marks: Vec::new(),
            generation: 0,
            stack: Vec::new(),
            current: Vec::new(),
            next: Vec::new(),
        }
    }

    /// Makes room for `states` matchers and empties the thread lists.
    ///
    /// Growing keeps the old marks: every one of them carries a generation older than the next
    /// one [`bump_generation`] hands out, so they read as "not visited".
    fn prepare(&mut self, states: usize) {
        if self.marks.len() < states {
            self.marks.resize(states, 0);
        }

        self.stack.clear();
        self.current.clear();
        self.next.clear();
    }
}

thread_local! {
    static SPAN_SCRATCH: std::cell::RefCell<SpanScratch> =
        std::cell::RefCell::new(SpanScratch::new());
}

impl CompiledRegex {
    /// Leftmost-first match spans of `text`, at most `max_matches`, as UTF-16 code-unit offsets.
    ///
    /// This is the span-producing sibling of [`CompiledRegex::is_match`]: a Pike VM over the
    /// same NFA where every thread also carries the position its match started at, kept in
    /// priority order (`out1` before `out2`, so a greedy `e*` keeps consuming before it takes
    /// the exit). A thread that reaches the accept state records the match; threads behind it
    /// (lower priority) are dropped, threads before it keep running, which is what turns a
    /// greedy `a.*b` into the longer span and an alternation `foo|foobar` into `foo`.
    ///
    /// `None` means the work budget ran out - the caller falls back to its own engine.
    pub fn find_ranges(&self, text: &[u16], max_matches: usize) -> Option<Vec<(u32, u32)>> {
        let mut out: Vec<(u32, u32)> = Vec::new();

        if self.matcher_of.is_empty() || max_matches == 0 {
            return Some(out);
        }

        let states = self.matcher_of.len();

        SPAN_SCRATCH.with(|cell| {
            let mut guard = cell.borrow_mut();
            let scratch: &mut SpanScratch = &mut guard;

            scratch.prepare(states);

            let mut from = 0usize;

            // One budget for the whole call: it used to restart at every match, so a line
            // with ten highlights could do ten times MAX_RANGE_WORK of work - exactly the
            // main-thread stall the budget exists to prevent.
            let mut work: u64 = 0;

            while out.len() < max_matches && from <= text.len() {
                match self.find_from(text, from, scratch, &mut work, &mut out) {
                    Some(Some((start, end))) => {
                        // An empty match would otherwise repeat at the same position forever
                        from = if end == start { end as usize + 1 } else { end as usize };
                    }
                    Some(None) => break,
                    None => return None,
                }
            }

            Some(out)
        })
    }

    /// One leftmost-first match at or after `from`, appended to `out`.
    ///
    /// `None` = budget exceeded, `Some(None)` = no match, `Some(Some(span))` = match found.
    fn find_from(
        &self,
        text: &[u16],
        from: usize,
        scratch: &mut SpanScratch,
        budget: &mut u64,
        out: &mut Vec<(u32, u32)>,
    ) -> Option<Option<(u32, u32)>> {
        let length = text.len();

        // `^` only holds at the very beginning of the text
        if self.anchored_start && from > 0 {
            return Some(None);
        }

        // Reused buffers: `marks` is kept across matches and calls (the generation check makes
        // stale entries invisible), the vectors are cleared but keep their capacity.
        let marks: &mut Vec<u32> = &mut scratch.marks;
        let generation: &mut u32 = &mut scratch.generation;
        let stack: &mut Vec<i32> = &mut scratch.stack;
        let current: &mut Vec<(i32, u32)> = &mut scratch.current;
        let next: &mut Vec<(i32, u32)> = &mut scratch.next;

        stack.clear();
        current.clear();
        next.clear();

        let mut work: u64 = *budget;

        let mut matched: Option<(u32, u32)> = None;
        let mut position = from;

        let mut current_generation = bump_generation(generation, marks);

        add_span_thread(
            self,
            current,
            self.start,
            position as u32,
            marks,
            current_generation,
            stack,
            &mut work,
        );

        loop {
            let mut next_generation = 0u32;
            let mut next_started = false;
            let mut accepted: Option<u32> = None;

            let mut index = 0usize;

            while index < current.len() {
                let (state, start) = current[index];

                index += 1;

                if state == ACCEPT {
                    if end_anchor_allowed(self.anchored_end, text, position) {
                        accepted = Some(start);
                    }

                    // Lower-priority threads can only produce a worse (later or shorter)
                    // match: the ones already in `next` stay, the rest are dropped.
                    break;
                }

                if position == length {
                    // Nothing left to consume. A later accepting thread in this list still
                    // counts (the greedy branch keeps the match open until the input ends), so
                    // skip this one instead of stopping the scan.
                    continue;
                }

                let matcher_index = self.matcher_of[state as usize];

                if matcher_index < 0 {
                    continue;
                }

                let code = text[position] as u32;

                if !self.matchers[matcher_index as usize].matches(code, &self.ranges, self.ignore_case)
                {
                    continue;
                }

                let out_state = self.out1[state as usize];

                if out_state == NO_STATE {
                    continue;
                }

                if !next_started {
                    next_generation = bump_generation(generation, marks);
                    next_started = true;
                }

                add_span_thread(
                    self,
                    next,
                    out_state,
                    start,
                    marks,
                    next_generation,
                    stack,
                    &mut work,
                );
            }

            if let Some(start) = accepted {
                matched = Some((start, position as u32));
            }

            if position == length || work > MAX_RANGE_WORK {
                break;
            }

            current.clear();
            std::mem::swap(current, next);

            position += 1;

            // Unanchored search: a match may begin here, at the lowest priority. Once a match
            // has been found no later start can beat it (leftmost wins), so it stops.
            if matched.is_none() && !self.anchored_start {
                current_generation = if next_started {
                    next_generation
                } else {
                    bump_generation(generation, marks)
                };

                add_span_thread(
                    self,
                    current,
                    self.start,
                    position as u32,
                    marks,
                    current_generation,
                    stack,
                    &mut work,
                );
            }

            if current.is_empty() && (matched.is_some() || self.anchored_start) {
                break;
            }
        }

        *budget = work;

        if work > MAX_RANGE_WORK {
            return None;
        }

        if let Some(span) = matched {
            out.push(span);
        }

        Some(matched)
    }
}

fn bump_generation(generation: &mut u32, marks: &mut [u32]) -> u32 {
    *generation = generation.wrapping_add(1);

    if *generation == 0 {
        marks.fill(0);
        *generation = 1;
    }

    *generation
}

/// Expands `start_pc` into `list` in priority order, skipping states already marked with `gen`
/// in this step. `out1` is expanded before `out2` (a greedy split keeps its consuming branch
/// first), the iterative stack pushes them in reverse so the first one comes off first.
#[allow(clippy::too_many_arguments)]
fn add_span_thread(
    re: &CompiledRegex,
    list: &mut Vec<(i32, u32)>,
    start_pc: i32,
    start: u32,
    marks: &mut [u32],
    generation: u32,
    stack: &mut Vec<i32>,
    work: &mut u64,
) {
    stack.clear();
    stack.push(start_pc);

    while let Some(state) = stack.pop() {
        *work += 1;

        if state == ACCEPT {
            list.push((ACCEPT, start));
            continue;
        }

        if state == NO_STATE {
            continue;
        }

        let index = state as usize;

        if marks[index] == generation {
            continue;
        }

        marks[index] = generation;

        if re.matcher_of[index] >= 0 {
            list.push((state, start));
            continue;
        }

        let first = re.out1[index];
        let second = re.out2[index];

        if second != NO_STATE {
            stack.push(second);
        }

        if first != NO_STATE {
            stack.push(first);
        }
    }
}

/// Lines that matched, plus the first line that hit the work budget (if any).
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct ScanResult {
    pub matched: Vec<u32>,
    pub budget_exceeded_at: Option<u32>,
}

/// Per-thread scratch buffers for one run. Allocated once and reused across lines and calls,
/// which is the whole point of batching: the Kotlin engine keeps one of these per thread per
/// compiled pattern (`ThreadLocal<Run>`), this keeps one per calling thread in Rust.
pub struct Runner {
    marks: Vec<u32>,
    generation: u32,
    stack: Vec<i32>,
    out_seeds: Vec<i32>,
    current: Vec<i32>,
    next: Vec<i32>,
    start_seeds: [i32; 1],
}

impl Default for Runner {
    fn default() -> Self {
        Runner::new()
    }
}

impl Runner {
    pub fn new() -> Self {
        Runner {
            marks: Vec::new(),
            generation: 0,
            stack: Vec::new(),
            out_seeds: Vec::new(),
            current: Vec::new(),
            next: Vec::new(),
            start_seeds: [0],
        }
    }

    fn prepare(&mut self, states: usize) {
        if self.marks.len() < states {
            self.marks.resize(states, 0);
        }

        if self.stack.len() < states + 4 {
            self.stack.resize(states + 4, 0);
        }

        if self.out_seeds.len() < states + 1 {
            self.out_seeds.resize(states + 1, 0);
        }

        // reserve(additional) guarantees len + additional, and len is 0 here, so
        // reserve(states - capacity) was a no-op that left the push loop to reallocate.
        if self.current.capacity() < states {
            self.current.reserve_exact(states);
        }

        if self.next.capacity() < states {
            self.next.reserve_exact(states);
        }
    }

    /// One `containsMatchIn` run over `text` (UTF-16 code units).
    ///
    /// Mirrors `LinearRegex.Run.execute` step for step: the accept check (including the `$`
    /// rule that also accepts before a trailing newline), the "add the start state again at
    /// every position" rule of an unanchored search, the work counter and its check every
    /// [`WORK_CHECK_EVERY`] positions, and the early exit when a character was not consumed.
    #[allow(unused_assignments)]
    pub fn execute(&mut self, re: &CompiledRegex, text: &[u16]) -> Outcome {
        let states = re.matcher_of.len();

        if states == 0 {
            return Outcome::NoMatch;
        }

        self.prepare(states);

        let Runner {
            marks,
            generation,
            stack,
            out_seeds,
            current,
            next,
            start_seeds,
        } = self;

        start_seeds[0] = re.start;

        current.clear();
        next.clear();

        let mut current_accept = false;
        let mut next_accept;

        closure(
            re,
            marks,
            generation,
            stack,
            current,
            &mut current_accept,
            start_seeds,
        );

        let length = text.len();
        let mut position = 0usize;
        let mut work = 0u64;

        // The current set *is* the closure of the start state (nothing in flight): every position
        // whose character no start state accepts restarts from that same closure, so those
        // positions can be skipped without changing any state set - see the skip below.
        let mut at_rest = true;

        // The closure of the start state is already inside the current set, so merging it again
        // at the next position (which the engine does for an unanchored search) would add
        // nothing. Both flags are pure bookkeeping: they never change which states are in the
        // sets, only how much work is spent arriving at them.
        let mut start_merged = true;

        loop {
            let accept_allowed = end_anchor_allowed(re.anchored_end, text, position);

            if accept_allowed && current_accept {
                return Outcome::Matched;
            }

            if position == length {
                return Outcome::NoMatch;
            }

            if !re.anchored_start && position > 0 && !start_merged {
                // A new start position begins here: merge its closure into the current set
                closure(
                    re,
                    marks,
                    generation,
                    stack,
                    current,
                    &mut current_accept,
                    start_seeds,
                );

                start_merged = true;
            }

            if at_rest && !re.anchored_start && !re.start_accept {
                // Nothing is in flight and the start state cannot accept the empty string, so a
                // position whose character no start state accepts yields exactly the "nothing
                // consumed" branch below: same set, same accept flag, just without the closure
                // and the state walk. Log lines are ASCII, so the bitmap decides almost every
                // position of a filter like `[A-Z][a-z]+Exception` (which then starts a match on
                // the capital letters only).
                let from = position;

                while position < length {
                    let code = text[position] as u32;

                    if code < 128 && (re.start_ascii >> code) & 1 == 0 {
                        position += 1;
                    } else {
                        break;
                    }
                }

                if position == length {
                    return Outcome::NoMatch;
                }

                // Skipped positions never ran the work counter; the budget is a bound on the
                // work actually done, and skipping did none. With nothing in flight and the start
                // state unable to accept, no skipped position could have matched.
                if position != from {
                    work += 0;
                }
            }

            let code = text[position] as u32;

            work += current.len() as u64;

            if (position & (WORK_CHECK_EVERY - 1)) == 0 && work > MAX_WORK_PER_MATCH {
                return Outcome::BudgetExceeded;
            }

            let mut out_count = 0usize;

            for &state in current.iter() {
                let matcher_index = re.matcher_of[state as usize];

                if matcher_index < 0 {
                    continue;
                }

                if !re.matchers[matcher_index as usize].matches(code, &re.ranges, re.ignore_case) {
                    continue;
                }

                let out = re.out1[state as usize];

                if out != NO_STATE {
                    out_seeds[out_count] = out;
                    out_count += 1;
                }
            }

            if out_count == 0 {
                // Nothing consumed this character; only a restart at the next position helps
                if re.anchored_start {
                    return Outcome::NoMatch;
                }

                position += 1;

                current.clear();
                current_accept = false;

                closure(
                    re,
                    marks,
                    generation,
                    stack,
                    current,
                    &mut current_accept,
                    start_seeds,
                );

                at_rest = true;
                start_merged = true;

                continue;
            }

            next.clear();
            next_accept = false;

            closure(
                re,
                marks,
                generation,
                stack,
                next,
                &mut next_accept,
                &out_seeds[..out_count],
            );

            std::mem::swap(current, next);

            current_accept = next_accept;
            next_accept = false;
            at_rest = false;
            start_merged = false;

            position += 1;
        }
    }
}

/// Adds the epsilon closure of `seeds` to `target`: consuming states and the accept marker end
/// up in the set, epsilon splits are expanded. Safe on a non-empty set (states already there are
/// not added twice) - the generation-marked equivalent of the Kotlin `addClosure`.
#[allow(clippy::too_many_arguments)]
fn closure(
    re: &CompiledRegex,
    marks: &mut [u32],
    generation: &mut u32,
    stack: &mut [i32],
    target: &mut Vec<i32>,
    target_accept: &mut bool,
    seeds: &[i32],
) {
    *generation = generation.wrapping_add(1);

    if *generation == 0 {
        marks.fill(0);
        *generation = 1;
    }

    let gen = *generation;

    for &state in target.iter() {
        marks[state as usize] = gen;
    }

    let mut top = 0usize;

    for &seed in seeds {
        if seed == ACCEPT {
            *target_accept = true;
            continue;
        }

        if marks[seed as usize] == gen {
            continue;
        }

        marks[seed as usize] = gen;
        stack[top] = seed;
        top += 1;
    }

    while top > 0 {
        top -= 1;

        let state = stack[top];

        if re.matcher_of[state as usize] >= 0 {
            target.push(state);
            continue;
        }

        let first = re.out1[state as usize];

        if first == ACCEPT {
            *target_accept = true;
        } else if first != NO_STATE && marks[first as usize] != gen {
            marks[first as usize] = gen;
            stack[top] = first;
            top += 1;
        }

        let second = re.out2[state as usize];

        if second == ACCEPT {
            *target_accept = true;
        } else if second != NO_STATE && marks[second as usize] != gen {
            marks[second as usize] = gen;
            stack[top] = second;
            top += 1;
        }
    }
}

/// Merges the ranges of every matcher (sort + merge overlapping/adjacent pairs) into one flat
/// pool and builds each matcher's ASCII bitmap from the merged set.
fn finalize_matchers(matchers: &[Matcher], raw: &[u32]) -> (Vec<u32>, Vec<Matcher>) {
    let mut merged: Vec<u32> = Vec::with_capacity(raw.len());
    let mut out = Vec::with_capacity(matchers.len());

    let mut scratch: Vec<(u32, u32)> = Vec::new();

    for matcher in matchers {
        let base = matcher.lo as usize;
        let count = matcher.len as usize;

        scratch.clear();

        for index in 0..count {
            scratch.push((raw[base + index * 2], raw[base + index * 2 + 1]));
        }

        scratch.sort_unstable();

        let lo = merged.len() as u32;
        let mut len = 0u32;

        for (low, high) in scratch.iter() {
            // `merged` always ends on a complete pair, so the last slot is the previous high end
            let last = merged.len().wrapping_sub(1);

            if len > 0 && merged[last] >= *low {
                if *high > merged[last] {
                    merged[last] = *high;
                }

                continue;
            }

            merged.push(*low);
            merged.push(*high);
            len += 1;
        }

        let mut ascii = 0u128;

        for code in 0u32..128 {
            let mut hit = false;
            let mut index = 0;

            while index < len as usize {
                let low = merged[lo as usize + index * 2];
                let high = merged[lo as usize + index * 2 + 1];

                if code >= low && code <= high {
                    hit = true;
                    break;
                }

                index += 1;
            }

            if hit {
                ascii |= 1u128 << code;
            }
        }

        out.push(Matcher {
            lo,
            len,
            negated: matcher.negated,
            any: matcher.any,
            ascii,
        });
    }

    (merged, out)
}

/// Expands a `&str` into the UTF-16 code units `java.lang.Char` (and the Kotlin engine) sees.
pub fn to_units(text: &str) -> Vec<u16> {
    let mut units = Vec::with_capacity(text.len().min(1 << 20));

    push_units(text, &mut units);

    units
}

/// Same as [`to_units`], into a reusable buffer.
pub fn push_units(text: &str, units: &mut Vec<u16>) {
    units.clear();

    if text.is_ascii() {
        units.reserve(text.len());

        for byte in text.as_bytes() {
            units.push(*byte as u16);
        }

        return;
    }

    units.reserve(text.len());

    for character in text.chars() {
        let mut buffer = [0u16; 2];

        for unit in character.encode_utf16(&mut buffer) {
            units.push(*unit);
        }
    }
}

/// Splits a UTF-16 buffer on `\n`, mirroring `String.lines()` for the shapes the callers pass
/// (lines joined with `\n`): a trailing `\n` produces no empty last line.
pub fn split_lines(units: &[u16]) -> Vec<&[u16]> {
    crate::logline::split(units)
}

/// A fragment of the NFA under construction: its entry state plus the outgoing edges that
/// still need patching.
struct Fragment {
    start: i32,
    outs: Vec<i32>,
}

/// Recursive-descent parser that emits NFA states directly (Thompson construction with patched
/// outgoing edges). A line-for-line port of `LinearRegex.Parser`.
struct Parser<'a> {
    pat: &'a [u16],
    index: usize,

    matcher_of: Vec<i32>,
    out1: Vec<i32>,
    out2: Vec<i32>,
    matchers: Vec<Matcher>,
    raw: Vec<u32>,

    anchored_start: bool,
    anchored_end: bool,
    /// Group nesting level currently being parsed (bounded by [`MAX_NESTING_DEPTH`]).
    depth: usize,
}

fn is_digit(unit: u16) -> bool {
    if unit < 128 {
        (b'0' as u16..=b'9' as u16).contains(&unit)
    } else {
        char::from_u32(unit as u32)
            .map(|c| c.is_numeric())
            .unwrap_or(false)
    }
}

fn is_letter_or_digit(unit: u16) -> bool {
    if unit < 128 {
        (unit as u8).is_ascii_alphanumeric()
    } else {
        char::from_u32(unit as u32)
            .map(|c| c.is_alphanumeric())
            .unwrap_or(false)
    }
}

impl<'a> Parser<'a> {
    fn peek(&self) -> Option<u16> {
        self.pat.get(self.index).copied()
    }

    fn take(&mut self) -> u16 {
        let unit = self.pat[self.index];
        self.index += 1;
        unit
    }

    fn starts_with(&self, text: &str, at: usize) -> bool {
        let mut index = at;

        for character in text.chars() {
            // the literals used here are ASCII, one unit each
            match self.pat.get(index) {
                Some(unit) if *unit == character as u16 => index += 1,
                _ => return false,
            }
        }

        true
    }

    /// Adds a state with no matcher (an epsilon state).
    fn add_epsilon(&mut self) -> Result<i32, Unsupported> {
        self.add_state_with(NO_STATE)
    }

    fn add_state_with(&mut self, matcher_index: i32) -> Result<i32, Unsupported> {
        if self.matcher_of.len() >= MAX_STATES {
            return Err(Unsupported::new("pattern too large"));
        }

        let state = self.matcher_of.len() as i32;

        self.matcher_of.push(matcher_index);
        self.out1.push(NO_STATE);
        self.out2.push(NO_STATE);

        Ok(state)
    }

    /// Adds a matcher to the pool and a state that consumes it.
    fn add_matcher_state(&mut self, matcher: Matcher) -> Result<i32, Unsupported> {
        if self.matcher_of.len() >= MAX_STATES {
            return Err(Unsupported::new("pattern too large"));
        }

        self.matchers.push(matcher);

        self.add_state_with(self.matchers.len() as i32 - 1)
    }

    fn push_matcher(&mut self, ranges: &[u32], negated: bool, any: bool) -> Matcher {
        let lo = self.raw.len() as u32;

        self.raw.extend_from_slice(ranges);

        Matcher {
            lo,
            len: (ranges.len() / 2) as u32,
            negated,
            any,
            ascii: 0,
        }
    }

    fn literal_matcher(&mut self, code: u16) -> Matcher {
        let lo = self.raw.len() as u32;

        self.raw.push(code as u32);
        self.raw.push(code as u32);

        Matcher {
            lo,
            len: 1,
            negated: false,
            any: false,
            ascii: 0,
        }
    }

    fn parse(&mut self) -> Result<i32, Unsupported> {
        if self.peek() == Some(b'^' as u16) {
            self.index += 1;
            self.anchored_start = true;
        }

        let first = self.alternation()?;

        if self.index != self.pat.len() {
            if self.pat[self.index] == b'$' as u16 && self.index == self.pat.len() - 1 {
                self.index += 1;
                self.anchored_end = true;
            } else {
                return Err(Unsupported(format!(
                    "unexpected '{}'",
                    char::from_u32(self.pat[self.index] as u32).unwrap_or('?')
                )));
            }
        }

        self.patch(&first.outs, ACCEPT)?;

        Ok(first.start)
    }

    fn alternation(&mut self) -> Result<Fragment, Unsupported> {
        let mut current = self.sequence()?;

        while self.peek() == Some(b'|' as u16) {
            self.index += 1;

            let other = self.sequence()?;
            let split = self.add_epsilon()?;

            self.out1[split as usize] = current.start;
            self.out2[split as usize] = other.start;

            let mut outs = current.outs.clone();
            outs.extend_from_slice(&other.outs);

            current = Fragment { start: split, outs };
        }

        Ok(current)
    }

    fn sequence(&mut self) -> Result<Fragment, Unsupported> {
        let mut start = NO_STATE;
        let mut outs: Vec<i32> = Vec::new();

        loop {
            let unit = match self.peek() {
                Some(unit) => unit,
                None => break,
            };

            if unit == b'|' as u16 || unit == b')' as u16 {
                break;
            }

            if unit == b'$' as u16 && self.index + 1 == self.pat.len() {
                self.index += 1;
                self.anchored_end = true;
                break;
            }

            let atom = self.atom()?;
            let atom = self.quantifier(atom)?;

            if start == NO_STATE {
                start = atom.start;
                outs = atom.outs;
            } else {
                self.patch(&outs, atom.start)?;
                outs = atom.outs;
            }
        }

        if start == NO_STATE {
            // Empty alternative: match the empty string
            let state = self.add_epsilon()?;

            return Ok(Fragment {
                start: state,
                outs: vec![state],
            });
        }

        Ok(Fragment { start, outs })
    }

    fn atom(&mut self) -> Result<Fragment, Unsupported> {
        let unit = match self.peek() {
            Some(unit) => unit,
            None => return Err(Unsupported::new("unexpected end")),
        };

        if unit == b'(' as u16 {
            if self.depth >= MAX_NESTING_DEPTH {
                return Err(Unsupported::new("nesting too deep"));
            }

            self.depth += 1;
            self.index += 1;

            if self.starts_with("?:", self.index) {
                self.index += 2;
            } else if self.starts_with("?<", self.index) {
                // (?<name>...) is a named capturing group. Lookbehind is (?<=...) / (?<!...).
                let after = self.index + 2;

                if self.pat.get(after) == Some(&(b'=' as u16))
                    || self.pat.get(after) == Some(&(b'!' as u16))
                {
                    return Err(Unsupported::new("lookaround"));
                }

                let mut cursor = after;
                let first = match self.pat.get(cursor) {
                    Some(unit) => *unit,
                    None => return Err(Unsupported::new("named group without '>'")),
                };

                let is_ascii_letter = |unit: u16| {
                    (unit >= b'a' as u16 && unit <= b'z' as u16)
                        || (unit >= b'A' as u16 && unit <= b'Z' as u16)
                };

                if !is_ascii_letter(first) {
                    return Err(Unsupported::new("invalid named group name"));
                }

                cursor += 1;

                while cursor < self.pat.len() && self.pat[cursor] != b'>' as u16 {
                    let unit = self.pat[cursor];

                    if !is_ascii_letter(unit) && !(unit >= b'0' as u16 && unit <= b'9' as u16) {
                        return Err(Unsupported::new("invalid named group name"));
                    }

                    cursor += 1;
                }

                if cursor >= self.pat.len() {
                    return Err(Unsupported::new("named group without '>'"));
                }

                self.index = cursor + 1;
            } else if self.peek() == Some(b'?' as u16) {
                return Err(Unsupported::new("group modifiers"));
            }

            let inner = self.alternation()?;

            if self.peek() != Some(b')' as u16) {
                return Err(Unsupported::new("unbalanced ("));
            }

            self.index += 1;
            self.depth -= 1;

            return Ok(inner);
        }

        if unit == b'[' as u16 {
            return self.char_class();
        }

        if unit == b'.' as u16 {
            self.index += 1;

            let matcher = self.push_matcher(&[], false, true);
            let state = self.add_matcher_state(matcher)?;

            return Ok(Fragment {
                start: state,
                outs: vec![state],
            });
        }

        if unit == b'\\' as u16 {
            self.index += 1;

            let matcher = self.escape()?;
            let state = self.add_matcher_state(matcher)?;

            return Ok(Fragment {
                start: state,
                outs: vec![state],
            });
        }

        if unit == b'*' as u16
            || unit == b'+' as u16
            || unit == b'?' as u16
            || unit == b'{' as u16
        {
            return Err(Unsupported::new("nothing to repeat"));
        }

        if unit == b'^' as u16 || unit == b'$' as u16 {
            return Err(Unsupported::new("anchor inside the pattern"));
        }

        self.index += 1;

        let matcher = self.literal_matcher(unit);
        let state = self.add_matcher_state(matcher)?;

        Ok(Fragment {
            start: state,
            outs: vec![state],
        })
    }

    fn escape(&mut self) -> Result<Matcher, Unsupported> {
        if self.peek().is_none() {
            return Err(Unsupported::new("unexpected end"));
        }

        let unit = self.take();

        if unit < 128 && b"dswDSW".contains(&(unit as u8)) {
            return Ok(class_escape(unit as u8, self));
        }

        if is_digit(unit) {
            return Err(Unsupported::new("backreference"));
        }

        let code = match unit {
            _ if unit == b'n' as u16 => 10,
            _ if unit == b't' as u16 => 9,
            _ if unit == b'r' as u16 => 13,
            _ if unit == b'f' as u16 => 12,
            _ if unit == b'v' as u16 => 11,
            _ if unit == b'0' as u16 => 0,
            _ => {
                if is_letter_or_digit(unit) {
                    return Err(Unsupported::new("escape"));
                }

                unit as u32
            }
        };

        Ok(self.literal_matcher_code(code))
    }

    fn literal_matcher_code(&mut self, code: u32) -> Matcher {
        let lo = self.raw.len() as u32;

        self.raw.push(code);
        self.raw.push(code);

        Matcher {
            lo,
            len: 1,
            negated: false,
            any: false,
            ascii: 0,
        }
    }

    fn char_class(&mut self) -> Result<Fragment, Unsupported> {
        self.take(); // [

        let mut negated = false;

        if self.peek() == Some(b'^' as u16) {
            self.take();
            negated = true;
        }

        let mut ranges: Vec<u32> = Vec::new();
        let mut first = true;

        loop {
            let unit = match self.peek() {
                Some(unit) => unit,
                None => return Err(Unsupported::new("unbalanced [")),
            };

            if unit == b']' as u16 && !first {
                self.take();
                break;
            }

            first = false;

            let low: u32;

            if unit == b'\\' as u16 {
                self.take();

                let next = match self.peek() {
                    Some(next) => next,
                    None => return Err(Unsupported::new("dangling escape in class")),
                };

                if next < 128 && b"dswDSW".contains(&(next as u8)) {
                    self.take();

                    let matcher = class_escape(next as u8, self);

                    if matcher.negated {
                        return Err(Unsupported::new("negated class inside class"));
                    }

                    let base = matcher.lo as usize;

                    for index in 0..matcher.len as usize {
                        ranges.push(self.raw[base + index * 2]);
                        ranges.push(self.raw[base + index * 2 + 1]);
                    }

                    continue;
                }

                self.take();

                low = match next {
                    _ if next == b'n' as u16 => 10,
                    _ if next == b't' as u16 => 9,
                    _ if next == b'r' as u16 => 13,
                    _ => next as u32,
                };
            } else {
                self.take();
                low = unit as u32;
            }

            let has_range = self.peek() == Some(b'-' as u16)
                && self.index + 1 < self.pat.len()
                && self.pat[self.index + 1] != b']' as u16;

            if has_range {
                self.take();

                let high = self.take() as u32;

                ranges.push(low);
                ranges.push(high);
            } else {
                ranges.push(low);
                ranges.push(low);
            }
        }

        let matcher = self.push_matcher(&ranges, negated, false);
        let state = self.add_matcher_state(matcher)?;

        Ok(Fragment {
            start: state,
            outs: vec![state],
        })
    }

    fn quantifier(&mut self, atom: Fragment) -> Result<Fragment, Unsupported> {
        let unit = match self.peek() {
            Some(unit) => unit,
            None => return Ok(atom),
        };

        if unit != b'*' as u16
            && unit != b'+' as u16
            && unit != b'?' as u16
            && unit != b'{' as u16
        {
            return Ok(atom);
        }

        self.index += 1;

        let low: u32;
        let high: Option<u32>;

        if unit == b'*' as u16 {
            low = 0;
            high = None;
        } else if unit == b'+' as u16 {
            low = 1;
            high = None;
        } else if unit == b'?' as u16 {
            low = 0;
            high = Some(1);
        } else {
            let close = match self.pat[self.index..].iter().position(|c| *c == b'}' as u16) {
                Some(offset) => self.index + offset,
                None => return Err(Unsupported::new("unclosed {")),
            };

            let body = &self.pat[self.index..close];

            self.index = close + 1;

            let comma = body.iter().position(|c| *c == b',' as u16);

            match comma {
                Some(position) => {
                    low = parse_repetition(&body[..position])?;

                    let upper = &body[position + 1..];

                    high = if upper.is_empty() {
                        None
                    } else {
                        Some(parse_repetition(upper)?)
                    };
                }

                None => {
                    low = parse_repetition(body)?;
                    high = Some(low);
                }
            }
        }

        // Lazy/possessive marker: same language, and only "does it match" is asked
        if let Some(marker) = self.peek() {
            if marker == b'?' as u16 || marker == b'+' as u16 {
                self.index += 1;
            }
        }

        if low > MAX_REPEAT || high.map(|value| value > MAX_REPEAT).unwrap_or(false) {
            return Err(Unsupported::new("repetition bound above 64"));
        }

        self.apply_quantifier(&atom, low, high)
    }

    fn apply_quantifier(
        &mut self,
        atom: &Fragment,
        low: u32,
        high: Option<u32>,
    ) -> Result<Fragment, Unsupported> {
        // 1) the required copies
        let mut entry = NO_STATE;
        let mut tail: Vec<i32> = Vec::new();

        for _ in 0..low {
            let copy = self.clone_fragment(atom)?;

            if entry == NO_STATE {
                entry = copy.start;
            } else {
                self.patch(&tail, copy.start)?;
            }

            tail = copy.outs;
        }

        let high = match high {
            None => {
                let split = self.add_epsilon()?;

                if entry == NO_STATE {
                    // X* enters at the split, so zero repetitions are allowed
                    let copy = self.clone_fragment(atom)?;

                    self.out1[split as usize] = copy.start;
                    self.patch(&copy.outs, split)?;

                    return Ok(Fragment {
                        start: split,
                        outs: vec![split],
                    });
                }

                // X+ must enter at the body, otherwise a path could reach the loop exit without
                // ever consuming the atom
                self.out1[split as usize] = entry;
                self.patch(&tail, split)?;

                return Ok(Fragment {
                    start: entry,
                    outs: vec![split],
                });
            }

            Some(high) => high,
        };

        // X{low,high}: (high - low) optional copies, each behind its own split
        let mut outs: Vec<i32> = tail;

        if entry == NO_STATE {
            // No required copy: an epsilon state leads to the first split
            entry = self.add_epsilon()?;
            outs = vec![entry];
        }

        for _ in low..high {
            let split = self.add_epsilon()?;
            let copy = self.clone_fragment(atom)?;

            self.out1[split as usize] = copy.start;
            self.patch(&outs, split)?;

            let mut next_outs = copy.outs.clone();
            next_outs.push(split);

            outs = next_outs;
        }

        Ok(Fragment { start: entry, outs })
    }

    /// Deep copy of the atom's own states, so a repetition can be entered again.
    ///
    /// `mapping` is keyed by the *original* state id (the Kotlin `cloneFragment` uses a
    /// `HashMap<Int, Int>` for the same job): a state shared by two paths inside the fragment
    /// must be copied once, or the two copies would stop being the same state.
    fn clone_fragment(&mut self, atom: &Fragment) -> Result<Fragment, Unsupported> {
        let mut mapping: std::collections::HashMap<i32, i32> = std::collections::HashMap::new();

        let start = self.clone_state(atom.start, &mut mapping, 0)?;

        let mut outs = Vec::with_capacity(atom.outs.len());

        for out in atom.outs.iter() {
            outs.push(self.clone_state(*out, &mut mapping, 0)?);
        }

        Ok(Fragment { start, outs })
    }

    fn clone_state(
        &mut self,
        state: i32,
        mapping: &mut std::collections::HashMap<i32, i32>,
        depth: usize,
    ) -> Result<i32, Unsupported> {
        if state == ACCEPT || state == NO_STATE {
            return Ok(state);
        }

        if depth > MAX_CLONE_DEPTH {
            return Err(Unsupported::new("fragment too deep to clone"));
        }

        if let Some(copy) = mapping.get(&state) {
            return Ok(*copy);
        }

        let matcher_index = self.matcher_of[state as usize];
        let copy = self.add_state_with(matcher_index)?;

        mapping.insert(state, copy);

        let first = self.out1[state as usize];
        let second = self.out2[state as usize];

        let first_copy = self.clone_state(first, mapping, depth + 1)?;
        let second_copy = self.clone_state(second, mapping, depth + 1)?;

        self.out1[copy as usize] = first_copy;
        self.out2[copy as usize] = second_copy;

        Ok(copy)
    }

    fn patch(&mut self, outs: &[i32], target: i32) -> Result<(), Unsupported> {
        for out in outs.iter() {
            if *out == NO_STATE || *out == ACCEPT {
                continue;
            }

            let index = *out as usize;

            if self.out1[index] == NO_STATE {
                self.out1[index] = target;
            } else {
                self.out2[index] = target;
            }
        }

        Ok(())
    }
}

/// `\d \w \s` and their negations, in the exact range layout of the Kotlin engine.
fn class_escape(unit: u8, parser: &mut Parser<'_>) -> Matcher {
    let upper = unit.is_ascii_uppercase();

    match unit.to_ascii_lowercase() {
        b'd' => parser.push_matcher(&[b'0' as u32, b'9' as u32], upper, false),

        b'w' => parser.push_matcher(
            &[
                b'0' as u32,
                b'9' as u32,
                b'a' as u32,
                b'z' as u32,
                b'A' as u32,
                b'Z' as u32,
                b'_' as u32,
                b'_' as u32,
            ],
            upper,
            false,
        ),

        _ => parser.push_matcher(&[9, 13, 32, 32], upper, false),
    }
}

/// `{n}` / `{n,m}` bounds: digits only (a negative or signed bound is nonsense, and the Kotlin
/// engine's `toIntOrNull` accepted `+3` only by accident - it is rejected here).
fn parse_repetition(body: &[u16]) -> Result<u32, Unsupported> {
    if body.is_empty() || body.len() > 9 {
        return Err(Unsupported::new("bad repetition"));
    }

    let mut value: u32 = 0;

    for unit in body {
        if !(b'0' as u16..=b'9' as u16).contains(unit) {
            return Err(Unsupported::new("bad repetition"));
        }

        value = value * 10 + (*unit - b'0' as u16) as u32;
    }

    Ok(value)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn matched(pattern: &str, ignore_case: bool, text: &str) -> bool {
        let compiled = CompiledRegex::compile(pattern, ignore_case)
            .unwrap_or_else(|error| panic!("{pattern}: {error}"));

        let mut runner = Runner::new();

        match compiled.is_match(&to_units(text), &mut runner) {
            Outcome::Matched => true,
            Outcome::NoMatch => false,
            Outcome::BudgetExceeded => panic!("{pattern}: budget exceeded"),
        }
    }

    #[test]
    fn literals_and_classes() {
        assert!(matched("abc", true, "xxabcxx"));
        assert!(!matched("abc", true, "xxabxx"));
        assert!(matched("^abc", true, "abc def"));
        assert!(!matched("^abc", true, "x abc"));
        assert!(matched("abc$", true, "xx abc"));
        assert!(!matched("abc$", true, "abc x"));
        assert!(matched("[a-c]+x", true, "zzabcbx"));
        assert!(!matched("[^a-c]", true, "abcabc"));
        assert!(matched(r"\d+\.\d+", true, "took 12.5ms"));
        assert!(matched(r"\w+@\w+", true, "mail me@host"));
        assert!(matched(r"\s", true, "a b"));
        assert!(!matched(r"\S", true, "   "));
        assert!(matched(r"\D", true, "5x"));
        assert!(!matched(r"\D", true, "512"));
        assert!(matched("a|b|c", true, "zzc"));
        assert!(matched("(?:ab)+c", true, "ababc"));
        assert!(matched("a{2,3}b", true, "aaab"));
        assert!(!matched("a{2,3}b", true, "ab"));
        assert!(matched("a{2}b", true, "aab"));
        assert!(matched("a+?b", true, "aab"));
        assert!(matched(".*needle.*", true, "a needle here"));
        assert!(matched(".", true, "x"));
        assert!(!matched(".", true, "\n"));
    }

    #[test]
    fn ignore_case_only_when_asked() {
        assert!(matched("ERROR", true, "an error happened"));
        assert!(!matched("ERROR", false, "an error happened"));
        assert!(matched("[A-Z]+", true, "abc"));
        assert!(matched(r"\S+", true, "x"));
    }

    #[test]
    fn dollar_also_accepts_before_a_trailing_newline() {
        // java.util.regex semantics, kept by the Kotlin engine
        assert!(matched("abc$", true, "abc\n"));
    }

    #[test]
    fn dot_and_dollar_follow_java_line_terminators() {
        for terminator in ["\r", "\u{0085}", "\u{2028}", "\u{2029}"] {
            assert!(!matched(".", true, terminator), "dot must exclude {terminator:?}");
            assert!(matched("a$", true, &format!("a{terminator}")));
        }

        // CRLF is one terminator: `$` is before the CR and at the end, never between CR and LF.
        assert!(matched("a$", true, "a\r\n"));
        assert!(!matched("a\r$", true, "a\r\n"));
        assert!(matched("a\r\n$", true, "a\r\n"));
        assert!(!matched("a.$", true, "a\r\n"));
    }

    #[test]
    fn named_groups_compile_like_capturing_groups() {
        assert!(matched(r"(?<ts>\d{2}):\s(?<msg>.*)", true, "12: boom"));
        assert!(matched("(?<x>a)+b", true, "aaab"));
        assert!(matched("(?<x>a+)+$", true, "aaaa"));
        assert!(!matched("(?<x>a+)+$", true, "aaaab"));

        // Named groups are still plain capturing groups for the risk analyzer; lookbehind and
        // invalid names stay unsupported.
        assert!(CompiledRegex::compile("(?<=abc)x", true).is_err());
        assert!(CompiledRegex::compile("(?<!abc)x", true).is_err());
        assert!(CompiledRegex::compile("(?<1bad>a)", true).is_err());
        assert!(CompiledRegex::compile("(?<missing", true).is_err());
    }

    #[test]
    fn anchors_inside_a_pattern_are_unsupported() {
        assert!(CompiledRegex::compile("a^b", true).is_err());
        assert!(CompiledRegex::compile("a$b", true).is_err());
    }

    #[test]
    fn backtracking_bombs_stay_linear() {
        let text = format!("{}b", "a".repeat(3000));

        assert!(!matched("(a+)+$", true, &text));
        assert!(!matched("(a|aa)+$", true, &text));
        assert!(matched("(a+)+$", true, &"a".repeat(200)));
        assert!(matched("(a|aa)+$", true, &"a".repeat(200)));
    }

    #[test]
    fn unsupported_constructs_are_rejected_not_guessed() {
        for pattern in [r"(a)\1", "(?=abc)", "(?!abc)", "(?<=abc)", "(?<!abc)", r"\p{L}", "a^b"] {
            assert!(
                CompiledRegex::compile(pattern, true).is_err(),
                "{pattern} must be rejected"
            );
        }
    }

    #[test]
    fn nested_bounds_above_the_state_limit_are_rejected() {
        // (a{64}){64} is ~4160 states and fits; one more level is 262 144 and must not compile
        let large = CompiledRegex::compile("(a{64}){64}", true).expect("4160 states");

        assert!(large.state_count() > 4000 && large.state_count() <= MAX_STATES);

        assert!(CompiledRegex::compile("((a{64}){64}){64}", true).is_err());
        assert!(CompiledRegex::compile("a{65}", true).is_err());
    }

    #[test]
    fn astral_characters_are_two_code_units() {
        // "😀" is one Rust char but two UTF-16 code units, exactly like java.lang.Char
        assert!(matched("^..$", true, "😀"));
        assert!(!matched("^.$", true, "😀"));
    }

    #[test]
    fn full_case_expansions_do_not_match_like_java() {
        // Java's Character.toUpperCase(char) is a 1:1 table: 'ß' stays 'ß' and 'ﬁ' stays 'ﬁ',
        // so an ASCII 'S'/'FI' must not match them under ignore_case (Rust's full mapping
        // expands ß to "SS", which made the native engine disagree with the Kotlin one).
        assert!(!matched("S", true, "ß"));
        assert!(!matched("s", true, "ß"));
        assert!(!matched("FI", true, "ﬁ"));
        assert!(!matched("fi", true, "ﬁ"));
        // ordinary ASCII and single-character Unicode folding still works
        assert!(matched("error", true, "An ERROR here"));
        assert!(matched("\u{00e9}", true, "\u{00c9}t\u{00e9}"));
    }

    #[test]
    fn batch_scan_sees_a_trailing_empty_line() {
        // The Kotlin caller joins a list of lines with '\n': ["a", ""] is "a\n" and
        // [""] is "". A trailing newline therefore produces one more (empty) line.
        let compiled = CompiledRegex::compile("^$", false).unwrap();
        let mut runner = Runner::new();

        let units = to_units("a\n");
        assert_eq!(compiled.scan_lines(&units, &mut runner).matched, vec![1]);

        let units = to_units("");
        assert_eq!(compiled.scan_lines(&units, &mut runner).matched, vec![0]);

        let units = to_units("a\n\nb");
        assert_eq!(compiled.scan_lines(&units, &mut runner).matched, vec![1]);
    }

    #[test]
    fn deep_group_nesting_is_rejected_instead_of_overflowing_the_stack() {
        let depth = 400;
        let pattern = format!("{}a{}", "(".repeat(depth), ")".repeat(depth));

        assert!(CompiledRegex::compile(&pattern, false).is_err());

        // just under the limit still compiles and matches
        let shallow = format!("{}a{}", "(".repeat(16), ")".repeat(16));
        assert!(CompiledRegex::compile(&shallow, false).is_ok());
    }

    #[test]
    fn batch_scan_reports_line_indices() {
        let compiled = CompiledRegex::compile("error", true).unwrap();

        let text = "line one\nan ERROR here\nnothing\nerror again";
        let units = to_units(text);

        let mut runner = Runner::new();
        let result = compiled.scan_lines(&units, &mut runner);

        assert_eq!(result.matched, vec![1, 3]);
        assert!(result.budget_exceeded_at.is_none());
    }

    #[test]
    fn batch_scan_matches_per_line_verdicts() {
        // The batch path must agree with calling `is_match` on each line: the MCP tools only
        // use it as a faster way to reach the same candidate indices.
        let lines = [
            "plain line",
            "",
            "ERROR in the middle",
            "😀 emoji and error",
            "error at the end",
            "nothing here",
            "ERROR",
        ];
        let text = lines.join("\n");
        let units = to_units(&text);

        for pattern in [
            "error",
            "^error",
            "error$",
            ".*",
            "^$",
            "e.r",
            "(error|nothing)+",
            "[a-z]+ error",
        ] {
            let compiled = CompiledRegex::compile(pattern, true).unwrap();

            let mut batch_runner = Runner::new();
            let batch = compiled.scan_lines(&units, &mut batch_runner);
            assert!(
                batch.budget_exceeded_at.is_none(),
                "{pattern} must not hit the budget"
            );

            let mut per_line_runner = Runner::new();
            let expected: Vec<u32> = lines
                .iter()
                .enumerate()
                .filter(|(_, line)| {
                    compiled.is_match(&to_units(*line), &mut per_line_runner) == Outcome::Matched
                })
                .map(|(index, _)| index as u32)
                .collect();

            assert_eq!(batch.matched, expected, "pattern {pattern}");
        }
    }

    #[test]
    #[ignore]
    fn bench_batch_scan_vs_per_line() {
        // Measured by the release workflow (`cargo test --release -- --ignored --nocapture`):
        // 10 000 lines x ~120 chars, one batch `scan_lines` call vs 10 000 `is_match` calls on
        // the same lines (they pay the per-line UTF-16 conversion the JNI path also pays).
        let line = "2026-12-25 12:34:56.789  1234  1234 E SomeTag: some error text here and a bit more of it";
        let lines: Vec<&str> = (0..10_000).map(|_| line).collect();
        let text = lines.join("\n");
        let compiled = CompiledRegex::compile("error\\s+text", true).unwrap();

        let units = to_units(&text);
        let mut runner = Runner::new();

        let started = std::time::Instant::now();
        let batch = compiled.scan_lines(&units, &mut runner);
        let batch_time = started.elapsed();

        let started = std::time::Instant::now();
        let mut matched = 0usize;
        for line in &lines {
            if compiled.is_match(&to_units(*line), &mut runner) == Outcome::Matched {
                matched += 1;
            }
        }
        let per_line_time = started.elapsed();

        assert_eq!(batch.matched.len(), matched);
        assert_eq!(matched, lines.len());
        assert!(batch.budget_exceeded_at.is_none());

        println!(
            "scan_lines: {:?} ({} lines matched) vs per-line is_match + to_units: {:?}",
            batch_time,
            batch.matched.len(),
            per_line_time
        );
    }

    #[test]
    fn budget_is_reported_instead_of_hanging() {
        // ~4160 states over a 4000 character line: far past the 4 000 000 state visit budget
        let compiled = CompiledRegex::compile("(a{64}){64}", true).unwrap();
        let line = "a".repeat(4000);

        let mut runner = Runner::new();

        assert_eq!(
            compiled.is_match(&to_units(&line), &mut runner),
            Outcome::BudgetExceeded
        );
    }

    #[test]
    fn state_counts_match_the_kotlin_engine() {
        // The Kotlin engine reports stateCount == nfa.matchers.size; the numbers below were
        // read off LinearRegex.stateCount for the same patterns.
        let cases = [
            ("abc", 3usize),
            ("a+", 3),
            ("a{3}", 4),
            ("(a|b)c", 4),
            ("[a-z]+", 3),
            ("^ab$", 2),
            ("a?", 4),
        ];

        for (pattern, states) in cases {
            let compiled = CompiledRegex::compile(pattern, true).unwrap();

            assert_eq!(compiled.state_count(), states, "{pattern}");
        }
    }

    #[test]
    fn find_ranges_reports_greedy_spans() {
        let units = |s: &str| to_units(s);

        // plain literal, all occurrences
        let compiled = CompiledRegex::compile("abc", false).unwrap();
        assert_eq!(
            compiled.find_ranges(&units("abc x abc"), 64),
            Some(vec![(0, 3), (6, 9)])
        );

        // greedy repetition takes the longest span
        let compiled = CompiledRegex::compile("a.*b", false).unwrap();
        assert_eq!(compiled.find_ranges(&units("a1b2b"), 64), Some(vec![(0, 5)]));

        // alternation is leftmost-first, not longest
        let compiled = CompiledRegex::compile("foo|foobar", false).unwrap();
        assert_eq!(compiled.find_ranges(&units("xfoobarx"), 64), Some(vec![(1, 4)]));

        // lazy markers are ignored by this engine (same language, greedy spans); the caller
        // keeps the Kotlin highlight for those patterns
        let compiled = CompiledRegex::compile("a.*?b", false).unwrap();
        assert_eq!(compiled.find_ranges(&units("a1b2b"), 64), Some(vec![(0, 5)]));

        // ignore_case reaches the spans too
        let compiled = CompiledRegex::compile("ab", true).unwrap();
        assert_eq!(compiled.find_ranges(&units("xxABab"), 64), Some(vec![(2, 4), (4, 6)]));

        // max_matches caps the answer
        let compiled = CompiledRegex::compile("a", false).unwrap();
        assert_eq!(compiled.find_ranges(&units("aaaa"), 2), Some(vec![(0, 1), (1, 2)]));

        // anchored at the start: only the first position can match
        let compiled = CompiledRegex::compile("^ab", false).unwrap();
        assert_eq!(compiled.find_ranges(&units("ab ab"), 64), Some(vec![(0, 2)]));
        assert_eq!(compiled.find_ranges(&units("xab"), 64), Some(vec![]));
    }

    #[test]
    fn find_ranges_matches_the_verdicts_of_is_match() {
        let cases = [
            ("abc", "xxabcxx", true),
            ("a+b", "aaab", true),
            ("a+b", "aaa", false),
            ("[0-9]{2,3}", "x1234", true),
            ("^foo", "foo", true),
            ("^foo", "xfoo", false),
            ("foo$", "barfoo", true),
            ("foo$", "foobar", false),
        ];

        let mut runner = Runner::new();

        for (pattern, text, expected) in cases {
            let compiled = CompiledRegex::compile(pattern, false).unwrap();
            let units = to_units(text);

            let verdict = compiled.is_match(&units, &mut runner) == Outcome::Matched;
            let ranges = compiled.find_ranges(&units, 64).unwrap();

            assert_eq!(verdict, expected, "is_match {pattern} on {text}");
            assert_eq!(!ranges.is_empty(), expected, "find_ranges {pattern} on {text}");
        }
    }
}
