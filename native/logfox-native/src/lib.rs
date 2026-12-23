//! Native hot paths for LogFox.
//!
//! Two pure-Rust, allocation-light implementations of code that runs per log line:
//!
//! * [`regex`] - the linear-time (Thompson NFA + Pike VM) regular expression engine of
//!   `app/.../mcp/impl/regex/LinearRegex.kt`, able to scan a whole buffer of lines in one call;
//! * [`logline`] - the strict fast path of
//!   `feature/logging/impl/.../data/LogLineFastParser.kt`.
//!
//! Both are exposed to Kotlin through the JNI class `com.f0x1d.logfox.nativebridge.LogFoxNative`
//! (see the `Java_...` entry points at the bottom). The Kotlin side treats every entry point as
//! optional: `System.loadLibrary` failing, a pattern this engine cannot compile, or a handle
//! that was already released all mean "fall back to the Kotlin implementation", never "crash".

pub mod logline;
pub mod regex;

use std::collections::HashMap;
use std::sync::{Arc, Mutex, OnceLock};

use regex::{CompiledRegex, Outcome, Runner};

/// Status codes of the packed `int[]` a scan returns.
pub const STATUS_OK: i32 = 0;
pub const STATUS_BUDGET_EXCEEDED: i32 = 1;
pub const STATUS_INVALID_HANDLE: i32 = 2;

/// Result of one batch scan.
pub struct ScanOutput {
    pub state_count: u32,
    pub matched: Vec<u32>,
    pub budget_exceeded_line: Option<u32>,
}

struct Registry {
    next_handle: u64,
    entries: HashMap<u64, Arc<CompiledRegex>>,
}

fn registry() -> &'static Mutex<Registry> {
    static REGISTRY: OnceLock<Mutex<Registry>> = OnceLock::new();

    REGISTRY.get_or_init(|| {
        Mutex::new(Registry {
            // 0 means "this engine cannot handle that pattern", so handles start at 1
            next_handle: 1,
            entries: HashMap::new(),
        })
    })
}

fn lock_registry() -> std::sync::MutexGuard<'static, Registry> {
    // A poisoned registry (a panic while it was locked) must not take the engine down
    registry().lock().unwrap_or_else(|error| error.into_inner())
}

/// Compiles `pattern` and returns its handle, or 0 when this engine cannot handle it
/// (backreference, lookaround, group modifier, misplaced anchor, bound above 64, more than
/// 10 000 states, syntax error).
pub fn compile_handle(pattern: &str, ignore_case: bool) -> u64 {
    compile_units_handle(&regex::to_units(pattern), ignore_case)
}

/// Same as [`compile_handle`] over UTF-16 code units.
pub fn compile_units_handle(pattern: &[u16], ignore_case: bool) -> u64 {
    let compiled = match CompiledRegex::compile_units(pattern, ignore_case) {
        Ok(compiled) => compiled,
        Err(_) => return 0,
    };

    let mut registry = lock_registry();

    let handle = registry.next_handle;

    registry.next_handle += 1;
    registry.entries.insert(handle, Arc::new(compiled));

    handle
}

/// Drops a compiled pattern. Safe to call twice and with an unknown handle.
pub fn release_handle(handle: u64) {
    if handle == 0 {
        return;
    }

    lock_registry().entries.remove(&handle);
}

fn lookup(handle: u64) -> Option<Arc<CompiledRegex>> {
    if handle == 0 {
        return None;
    }

    lock_registry().entries.get(&handle).cloned()
}

/// Number of NFA states of a handle (0 when the handle is unknown).
pub fn state_count(handle: u64) -> u32 {
    match lookup(handle) {
        Some(compiled) => compiled.state_count() as u32,
        None => 0,
    }
}

thread_local! {
    /// UTF-16 expansion of the last string passed in, reused across calls.
    static UNITS: std::cell::RefCell<Vec<u16>> = const { std::cell::RefCell::new(Vec::new()) };
    /// Simulation scratch buffers, one per calling thread.
    static RUNNER: std::cell::RefCell<Runner> = std::cell::RefCell::new(Runner::new());
    /// Flat parse records, reused across calls.
    static RECORDS: std::cell::RefCell<Vec<i64>> = const { std::cell::RefCell::new(Vec::new()) };
}

/// Scans every `\n`-separated line of a UTF-16 buffer; `None` when the handle is unknown.
///
/// This is what the JNI entry points call: the units handed in are what `java.lang.String`
/// holds, so no transcoding happens anywhere on the path.
pub fn scan_units(handle: u64, units: &[u16]) -> Option<ScanOutput> {
    let compiled = lookup(handle)?;

    RUNNER.with(|runner| {
        let result = compiled.scan_lines(units, &mut runner.borrow_mut());

        Some(ScanOutput {
            state_count: compiled.state_count() as u32,
            matched: result.matched,
            budget_exceeded_line: result.budget_exceeded_at,
        })
    })
}

/// `containsMatchIn` for one UTF-16 buffer; `None` when the handle is unknown.
pub fn matches_units(handle: u64, units: &[u16]) -> Option<Outcome> {
    let compiled = lookup(handle)?;

    RUNNER.with(|runner| Some(runner.borrow_mut().execute(&compiled, units)))
}

/// Scans every `\n`-separated line of `text`; `None` when the handle is unknown.
///
/// The line split is `logline::split` (a trailing newline produces no extra line), which is what
/// the Kotlin caller does with `String.lines()` before joining: the concatenation is lossless
/// for the shapes the tools pass.
pub fn scan_text(handle: u64, text: &str) -> Option<ScanOutput> {
    let units = regex::to_units(text);

    scan_units(handle, &units)
}

/// `containsMatchIn` for a single text; `None` when the handle is unknown.
pub fn matches_text(handle: u64, text: &str) -> Option<Outcome> {
    let units = regex::to_units(text);

    matches_units(handle, &units)
}

/// Parses every `\n`-separated line of `text` into flat records (12 `i64` per line).
pub fn parse_lines_text(text: &str) -> Vec<i64> {
    let units = regex::to_units(text);

    logline::parse_lines(&units)
}

// ---------------------------------------------------------------------------------------------
// JNI entry points: com.f0x1d.logfox.nativebridge.LogFoxNative
//
// A Kotlin `object` declares these as `external fun`, i.e. instance methods of the singleton, so
// the second argument is the object reference (`JObject`) - for a `@JvmStatic`/static native
// method it would be the class reference, which is the same pointer type.
// ---------------------------------------------------------------------------------------------

use jni::objects::{JObject, JString};
use jni::sys::{jboolean, jint, jintArray, jlong, jlongArray, jsize};
use jni::JNIEnv;

/// Runs `body`, turning a panic into `on_panic` instead of unwinding into the JVM (which would
/// abort the process: unwinding past `extern "system"` is not allowed).
fn guarded<R>(on_panic: R, body: impl FnOnce() -> R) -> R {
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(body)) {
        Ok(value) => value,
        Err(_) => on_panic,
    }
}

/// Reads a JNI string as UTF-16 code units in one copy (`GetStringLength` + `GetStringRegion`).
///
/// This is the reason the engine matches over code units rather than over Rust `char`s: the
/// bytes `java.lang.String` holds *are* the input of the Kotlin engine, so copying them is the
/// whole conversion - no modified-UTF-8 decoding, no re-encoding, no surrogate games. It is also
/// the cheapest way to get a JNI string into Rust: one `memcpy` from the JVM heap.
fn read_utf16(env: &mut JNIEnv, text: &JString, out: &mut Vec<u16>) -> bool {
    let raw = env.get_native_interface();

    unsafe {
        // `raw` points at the JNIEnv variable, which holds the pointer to the function table
        let table: *const jni::sys::JNINativeInterface_ = *raw;

        let get_length = match (*table).GetStringLength {
            Some(function) => function,
            None => return false,
        };

        let get_region = match (*table).GetStringRegion {
            Some(function) => function,
            None => return false,
        };

        let string = text.as_raw();

        let length = get_length(raw, string);

        if length < 0 {
            return false;
        }

        let length = length as usize;

        out.clear();
        out.resize(length, 0);

        if length > 0 {
            get_region(raw, string, 0, length as jsize, out.as_mut_ptr());
        }
    }

    true
}

/// `LogFoxNative.nativeCompile(pattern: String, ignoreCase: Boolean): Long`
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeCompile<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    pattern: JString<'local>,
    ignore_case: jboolean,
) -> jlong {
    guarded(0, || {
        UNITS.with(|units| {
            let mut units = units.borrow_mut();

            if !read_utf16(&mut env, &pattern, &mut units) {
                return 0;
            }

            compile_units_handle(&units, ignore_case != 0) as jlong
        })
    })
}

/// `LogFoxNative.nativeFree(handle: Long)`
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeFree<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    guarded((), || release_handle(handle as u64));
}

/// `LogFoxNative.nativeStateCount(handle: Long): Int`
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeStateCount<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jint {
    guarded(0, || state_count(handle as u64) as jint)
}

/// `LogFoxNative.nativeMatches(handle: Long, text: String): Int`
///
/// 1 = match, 0 = no match, -1 = unknown handle, -2 = work budget exceeded.
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeMatches<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    text: JString<'local>,
) -> jint {
    guarded(-1, || {
        UNITS.with(|units| {
            let mut units = units.borrow_mut();

            if !read_utf16(&mut env, &text, &mut units) {
                return -1;
            }

            match matches_units(handle as u64, &units) {
                None => -1,
                Some(Outcome::Matched) => 1,
                Some(Outcome::NoMatch) => 0,
                Some(Outcome::BudgetExceeded) => -2,
            }
        })
    })
}

/// `LogFoxNative.nativeScan(handle: Long, text: String): IntArray?`
///
/// Packed layout: `[status, stateCount, matchCount, problemLine, ...matchedLineIndices]`.
/// `status`: 0 = ok, 1 = work budget exceeded (`problemLine` is the line), 2 = unknown handle.
/// Returns null when the handle is unknown or the result array could not be created.
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeScan<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    text: JString<'local>,
) -> jintArray {
    guarded(std::ptr::null_mut(), || {
        let scan = UNITS.with(|units| {
            let mut units = units.borrow_mut();

            if !read_utf16(&mut env, &text, &mut units) {
                return None;
            }

            scan_units(handle as u64, &units)
        });

        let scan = match scan {
            Some(scan) => scan,
            // The handle was released under us: the caller falls back to the Kotlin engine
            None => return std::ptr::null_mut(),
        };

        let mut values: Vec<jint> = Vec::with_capacity(scan.matched.len() + 4);

        values.push(match scan.budget_exceeded_line {
            Some(_) => STATUS_BUDGET_EXCEEDED,
            None => STATUS_OK,
        });
        values.push(scan.state_count as jint);
        values.push(scan.matched.len() as jint);
        values.push(match scan.budget_exceeded_line {
            Some(line) => line as jint,
            None => -1,
        });

        for line in scan.matched.iter() {
            values.push(*line as jint);
        }

        new_int_array(&mut env, &values)
    })
}

fn new_int_array<'local>(env: &mut JNIEnv<'local>, values: &[jint]) -> jintArray {
    let array = match env.new_int_array(values.len() as jsize) {
        Ok(array) => array,
        Err(_) => return std::ptr::null_mut(),
    };

    if env.set_int_array_region(&array, 0, values).is_err() {
        return std::ptr::null_mut();
    }

    array.into_raw()
}

/// `LogFoxNative.nativeParseLines(text: String): LongArray?`
///
/// Flat records of [`logline::RECORD_STRIDE`] `Long`s per `\n`-separated line:
/// `[dateAndTime(-1 = not this format), uidOff, uidLen, pidOff, pidLen, tidOff, tidLen, level,
/// tagOff, tagLen, contentOff, contentLen]`, offsets in UTF-16 code units from the line start.
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeParseLines<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    text: JString<'local>,
) -> jlongArray {
    guarded(std::ptr::null_mut(), || {
        RECORDS.with(|cell| {
            let mut records = cell.borrow_mut();

            if !fill_records(&mut env, &text, &mut records) {
                return std::ptr::null_mut();
            }

            let array = match env.new_long_array(records.len() as jsize) {
                Ok(array) => array,
                Err(_) => return std::ptr::null_mut(),
            };

            if env.set_long_array_region(&array, 0, &records).is_err() {
                return std::ptr::null_mut();
            }

            array.into_raw()
        })
    })
}

/// Reads the JNI string and parses its lines into `out`; false when it cannot be read.
fn fill_records(env: &mut JNIEnv, text: &JString, out: &mut Vec<i64>) -> bool {
    UNITS.with(|units| {
        let mut units = units.borrow_mut();

        if !read_utf16(env, text, &mut units) {
            return false;
        }

        logline::parse_lines_into(&units, out);

        true
    })
}
