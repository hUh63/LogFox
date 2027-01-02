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

pub mod apk_keywords;
pub mod contains;
pub mod crashlog;
pub mod dex;
pub mod logline;
pub mod pcap;
pub mod proguard;
pub mod regex;
pub mod secret;

use std::cell::RefCell;
use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock, RwLock};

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

fn registry() -> &'static RwLock<Registry> {
    static REGISTRY: OnceLock<RwLock<Registry>> = OnceLock::new();

    REGISTRY.get_or_init(|| {
        RwLock::new(Registry {
            // 0 means "this engine cannot handle that pattern", so handles start at 1
            next_handle: 1,
            entries: HashMap::new(),
        })
    })
}

/// Writing side: compile / release. A poisoned registry (a panic while it was locked) must
/// not take the engine down.
fn write_registry() -> std::sync::RwLockWriteGuard<'static, Registry> {
    registry().write().unwrap_or_else(|error| error.into_inner())
}

/// Reading side: every scan looks its handle up; concurrent scans no longer serialize on one
/// mutex.
fn read_registry() -> std::sync::RwLockReadGuard<'static, Registry> {
    registry().read().unwrap_or_else(|error| error.into_inner())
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

    let mut registry = write_registry();

    let handle = registry.next_handle;

    registry.next_handle += 1;
    registry.entries.insert(handle, Arc::new(compiled));

    handle
}

/// Bumped whenever a handle is released, so the per-thread lookup cache below drops the
/// entries it kept for released patterns instead of pinning them for the thread's lifetime.
static LOOKUP_GENERATION: AtomicU64 = AtomicU64::new(0);

thread_local! {
    /// Last handle looked up on this thread: a per-line scan looks its handle up on every
    /// call, which was a read lock + hash lookup + two `Arc` refcounts each time.
    static LAST_LOOKUP: RefCell<Option<(u64, u64, Arc<CompiledRegex>)>> = const { RefCell::new(None) };
}

/// Drops a compiled pattern. Safe to call twice and with an unknown handle.
pub fn release_handle(handle: u64) {
    if handle == 0 {
        return;
    }

    LOOKUP_GENERATION.fetch_add(1, Ordering::Relaxed);
    write_registry().entries.remove(&handle);
}

fn lookup(handle: u64) -> Option<Arc<CompiledRegex>> {
    if handle == 0 {
        return None;
    }

    let generation = LOOKUP_GENERATION.load(Ordering::Relaxed);
    let cached = LAST_LOOKUP.with(|slot| match &*slot.borrow() {
        Some((last_handle, last_generation, compiled))
            if *last_handle == handle && *last_generation == generation =>
        {
            Some(compiled.clone())
        }
        _ => None,
    });

    if cached.is_some() {
        return cached;
    }

    let found = read_registry().entries.get(&handle).cloned();

    if let Some(compiled) = &found {
        LAST_LOOKUP.with(|slot| {
            *slot.borrow_mut() = Some((handle, generation, compiled.clone()));
        });
    }

    found
}

/// Number of NFA states of a handle (0 when the handle is unknown).
pub fn state_count(handle: u64) -> u32 {
    match lookup(handle) {
        Some(compiled) => compiled.state_count() as u32,
        None => 0,
    }
}

/// Largest JNI string (in UTF-16 code units) this crate copies in one call. Bigger inputs
/// make the entry points answer "not available" so the Kotlin fallback runs; without a cap a
/// huge window made Rust's allocator abort the process on OOM, which `catch_unwind` cannot see.
const MAX_UNITS: usize = 4_000_000;

/// Max lines the `nativeParseLines` entry point will emit (12 i64 per line = 96 bytes/record).
const MAX_PARSE_LINES: usize = 65_536;

/// Scratch larger than this is released after the call: a `Vec::clear()` keeps its capacity,
/// so one huge request used to pin tens of MB per worker thread for the life of the process.
const PINNED_UNITS: usize = 1 << 18;
const PINNED_RECORDS: usize = 1 << 16;
/// A search needle is short; anything bigger is released after the call.
const NEEDLE_PINNED_UNITS: usize = 256;

fn release_large<T>(buffer: &mut Vec<T>, limit: usize) {
    if buffer.capacity() > limit {
        buffer.clear();
        buffer.shrink_to(limit);
    }
}

thread_local! {
    /// UTF-16 expansion of the last string passed in, reused across calls.
    static UNITS: std::cell::RefCell<Vec<u16>> = const { std::cell::RefCell::new(Vec::new()) };
    /// The `needle` argument of the last contains scan, reused instead of a fresh Vec per call.
    static NEEDLE: std::cell::RefCell<Vec<u16>> = const { std::cell::RefCell::new(Vec::new()) };
    /// The folded form of `NEEDLE`, computed once per scan instead of once per line.
    static NEEDLE_FOLDED: std::cell::RefCell<contains::FoldedNeedle> =
        std::cell::RefCell::new(contains::FoldedNeedle::default());
    /// Packed `int[]` scratch of the contains scan entry point, reused across calls.
    static MATCHED: std::cell::RefCell<Vec<jint>> = const { std::cell::RefCell::new(Vec::new()) };
    /// Matching line indices of the regex batch scan, written straight into the JVM array.
    static MATCHED_UNITS: std::cell::RefCell<Vec<u32>> = const { std::cell::RefCell::new(Vec::new()) };
    /// Packed `int[]` scratch of the findRanges entry point, reused across calls.
    static RANGE_VALUES: std::cell::RefCell<Vec<jint>> = const { std::cell::RefCell::new(Vec::new()) };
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

/// Scans every line of `units` and appends the matching line indices to `out`.
/// Returns `(nfa state count, budget-exceeded line)`; `None` when the handle is unknown.
pub fn scan_units_into(
    handle: u64,
    units: &[u16],
    out: &mut Vec<u32>,
) -> Option<(u32, Option<u32>)> {
    let compiled = lookup(handle)?;

    RUNNER.with(|runner| {
        let budget_exceeded_at = compiled.scan_lines_into(units, &mut runner.borrow_mut(), out);

        Some((compiled.state_count() as u32, budget_exceeded_at))
    })
}

/// `containsMatchIn` for one UTF-16 buffer; `None` when the handle is unknown.
pub fn matches_units(handle: u64, units: &[u16]) -> Option<Outcome> {
    let compiled = lookup(handle)?;

    RUNNER.with(|runner| Some(runner.borrow_mut().execute(&compiled, units)))
}

/// Indices of the `\n`-separated lines of `units` that carry a credential, as judged by
/// [`secret::contains_secret`].
///
/// The "only secrets" line filter used to call `nativeContainsSecret` once per buffered line:
/// one JNI round trip plus one UTF-16 copy per row. Scanning a joined chunk here turns that
/// into one call per chunk with the exact same per-line verdict.
pub fn scan_secret_lines(units: &[u16]) -> Vec<u32> {
    let mut matched = Vec::new();

    for (index, line) in logline::lines_keep_trailing(units).enumerate() {
        if secret::contains_secret(line) {
            matched.push(index as u32);
        }
    }

    matched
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
    let length: usize;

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

        let raw_length = get_length(raw, string);

        if raw_length < 0 {
            return false;
        }

        let raw_length = raw_length as usize;

        if raw_length > MAX_UNITS {
            // Too large to copy safely: the caller falls back to the Kotlin path
            return false;
        }

        length = raw_length;

        // `reserve` + copy into the spare capacity instead of `resize`: no zero-fill pass
        // over a buffer that `GetStringRegion` overwrites right away. The length is only
        // published after the pending-exception check below.
        out.clear();
        out.reserve(length);

        if length > 0 {
            let buffer = std::slice::from_raw_parts_mut(out.as_mut_ptr(), length);
            get_region(raw, string, 0, length as jsize, buffer.as_mut_ptr());
        }
    }

    // GetStringRegion has no return value: a failure (a pending OutOfMemoryError) leaves
    // the buffer uninitialised, and scanning garbage would answer "no match" as if it
    // succeeded. A pending exception means the copy did not happen, so report unreadable
    // instead (the length stays 0, so the buffer is never read).
    if env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
        return false;
    }

    if length > 0 {
        // SAFETY: GetStringRegion filled exactly `length` units and no exception is pending.
        unsafe {
            out.set_len(length);
        }
    }

    true
}

// ---- capture file analysis (pcap / pcapng / snoop) -----------------------------------------

fn pcap_registry() -> &'static Mutex<HashMap<u64, crate::pcap::PcapSession>> {
    static REGISTRY: OnceLock<Mutex<HashMap<u64, crate::pcap::PcapSession>>> = OnceLock::new();

    REGISTRY.get_or_init(|| Mutex::new(HashMap::new()))
}

static PCAP_NEXT_HANDLE: AtomicU64 = AtomicU64::new(1);

/// `LogFoxNative.nativePcapOpen(...): Long`
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativePcapOpen<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    max_file_bytes: jlong,
    max_packets: jint,
    max_streams: jint,
    max_stream_bytes: jint,
    max_dns_records: jint,
    max_http_transactions: jint,
) -> jlong {
    guarded(0, || {
        if max_file_bytes <= 0
            || max_packets <= 0
            || max_streams <= 0
            || max_stream_bytes <= 0
            || max_dns_records < 0
            || max_http_transactions < 0
        {
            return 0;
        }

        let limits = crate::pcap::Limits {
            max_file_bytes: max_file_bytes as u64,
            max_packets: max_packets as u32,
            max_streams: max_streams as usize,
            max_stream_bytes: max_stream_bytes as usize,
            max_dns_records: max_dns_records as usize,
            max_http_transactions: max_http_transactions as usize,
        };

        let handle = PCAP_NEXT_HANDLE.fetch_add(1, Ordering::Relaxed);

        pcap_registry()
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .insert(handle, crate::pcap::PcapSession::new(limits));

        handle as jlong
    })
}

/// `LogFoxNative.nativePcapFeed(handle: Long, data: ByteArray, offset: Int, length: Int, eof: Boolean): Int`
///
/// 0 = keep feeding, 1 = the parse failed (see nativePcapError), 2 = the parse ended early
/// (packet limit / file limit reached), -1 = unknown handle.
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativePcapFeed<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    data: jni::objects::JByteArray<'local>,
    offset: jint,
    length: jint,
    eof: jboolean,
) -> jint {
    guarded(-1, || {
        if handle <= 0 || offset < 0 || length < 0 {
            return -1;
        }

        let bytes = match env.convert_byte_array(&data) {
            Ok(bytes) => bytes,
            Err(_) => {
                let _ = env.exception_clear();

                return -1;
            }
        };

        let offset = offset as usize;
        let length = length as usize;

        if offset.saturating_add(length) > bytes.len() {
            return -1;
        }

        let slice = unsafe { std::slice::from_raw_parts(bytes.as_ptr().add(offset) as *const u8, length) };

        let mut registry = pcap_registry()
            .lock()
            .unwrap_or_else(|error| error.into_inner());

        match registry.get_mut(&(handle as u64)) {
            Some(session) => session.feed(slice, eof != 0),
            None => -1,
        }
    })
}

/// `LogFoxNative.nativePcapPackets(handle: Long): Int`
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativePcapPackets<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jint {
    guarded(0, || {
        let registry = pcap_registry()
            .lock()
            .unwrap_or_else(|error| error.into_inner());

        registry
            .get(&(handle as u64))
            .map(|session| session.packets() as jint)
            .unwrap_or(0)
    })
}

/// `LogFoxNative.nativePcapError(handle: Long): String?`
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativePcapError<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jni::sys::jstring {
    guarded(std::ptr::null_mut(), || {
        let registry = pcap_registry()
            .lock()
            .unwrap_or_else(|error| error.into_inner());

        let message = registry
            .get(&(handle as u64))
            .and_then(|session| session.error())
            .map(|text| text.to_string());

        drop(registry);

        match message {
            Some(text) => match env.new_string(text) {
                Ok(value) => value.into_raw(),
                Err(_) => {
                    let _ = env.exception_clear();
                    std::ptr::null_mut()
                }
            },
            None => std::ptr::null_mut(),
        }
    })
}

/// `LogFoxNative.nativePcapFinish(handle: Long, sourceName: String?, fileSize: Long): String`
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativePcapFinish<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    source_name: JObject<'local>,
    file_size: jlong,
) -> jni::sys::jstring {
    guarded(std::ptr::null_mut(), || {
        let name = if source_name.is_null() {
            None
        } else {
            let string = unsafe { JString::from_raw(source_name.as_raw()) };

            env.get_string(&string)
                .ok()
                .and_then(|value| value.to_str().ok().map(|text| text.to_string()))
        };

        let size = if file_size < 0 {
            None
        } else {
            Some(file_size as u64)
        };

        let mut registry = pcap_registry()
            .lock()
            .unwrap_or_else(|error| error.into_inner());

        let json = match registry.get_mut(&(handle as u64)) {
            Some(session) => session.finish(name, size),
            None => crate::pcap::error_to_json("unknown capture session"),
        };

        drop(registry);

        match env.new_string(json) {
            Ok(value) => value.into_raw(),
            Err(_) => {
                let _ = env.exception_clear();
                std::ptr::null_mut()
            }
        }
    })
}

/// `LogFoxNative.nativePcapClose(handle: Long)`
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativePcapClose<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    guarded((), || {
        pcap_registry()
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .remove(&(handle as u64));
    });
}

/// Reads a Java string into a Rust `String` (lossy for unpaired surrogates).
fn read_rust_string(env: &mut JNIEnv, text: &JString) -> Option<String> {
    let mut units = Vec::new();

    if !read_utf16(env, text, &mut units) {
        return None;
    }

    Some(String::from_utf16_lossy(&units))
}

fn new_jstring(env: &mut JNIEnv, text: String) -> jni::sys::jstring {
    match env.new_string(text) {
        Ok(value) => value.into_raw(),
        Err(_) => {
            let _ = env.exception_clear();
            std::ptr::null_mut()
        }
    }
}

fn read_limits(env: &mut JNIEnv, limits: &jni::objects::JIntArray) -> Option<Vec<i32>> {
    let length = match env.get_array_length(limits) {
        Ok(length) => length,
        Err(_) => return None,
    };

    if length <= 0 {
        return Some(Vec::new());
    }

    let mut values = vec![0i32; length as usize];

    match env.get_int_array_region(limits, 0, &mut values) {
        Ok(()) => Some(values),
        Err(_) => None,
    }
}

/// `LogFoxNative.nativeDexParse(bytes: ByteArray, dexName: String, limits: IntArray, verifyChecksum: Boolean): String?`
///
/// Parses one dex entry in Rust: header, class definitions, method bodies and the API
/// reference index. Returns a JSON document (`{"ok":true,"scan":{...}}` or
/// `{"ok":false,"error":"..."}`), or null when called with an unreadable argument.
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeDexParse<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    bytes: jni::objects::JByteArray<'local>,
    dex_name: JString<'local>,
    limits: jni::objects::JIntArray<'local>,
    verify_checksum: jboolean,
) -> jni::sys::jstring {
    guarded(std::ptr::null_mut(), || {
        let data = match env.convert_byte_array(&bytes) {
            Ok(data) => data,
            Err(_) => {
                let _ = env.exception_clear();
                return std::ptr::null_mut();
            }
        };

        let name = match read_rust_string(&mut env, &dex_name) {
            Some(name) => name,
            None => return std::ptr::null_mut(),
        };

        let limit_values = match read_limits(&mut env, &limits) {
            Some(values) => values,
            None => return std::ptr::null_mut(),
        };

        let limits = crate::dex::Limits::from_array(&limit_values);
        let slice = unsafe { std::slice::from_raw_parts(data.as_ptr() as *const u8, data.len()) };
        let json = crate::dex::parse_json(slice, &name, &limits, verify_checksum != 0);

        new_jstring(&mut env, json)
    })
}

/// `LogFoxNative.nativeDexParseClassMembers(bytes: ByteArray, classDataOff: Int, limits: IntArray): String?`
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeDexParseClassMembers<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    bytes: jni::objects::JByteArray<'local>,
    class_data_off: jint,
    limits: jni::objects::JIntArray<'local>,
) -> jni::sys::jstring {
    guarded(std::ptr::null_mut(), || {
        let data = match env.convert_byte_array(&bytes) {
            Ok(data) => data,
            Err(_) => {
                let _ = env.exception_clear();
                return std::ptr::null_mut();
            }
        };

        let limit_values = match read_limits(&mut env, &limits) {
            Some(values) => values,
            None => return std::ptr::null_mut(),
        };

        let limits = crate::dex::Limits::from_array(&limit_values);
        let slice = unsafe { std::slice::from_raw_parts(data.as_ptr() as *const u8, data.len()) };
        let json = crate::dex::class_members_json(slice, class_data_off, &limits);

        new_jstring(&mut env, json)
    })
}

/// `LogFoxNative.nativeDexScanStrings(bytes: ByteArray, needles: Array<String>, maxStrings: Int, limits: IntArray): String?`
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeDexScanStrings<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    bytes: jni::objects::JByteArray<'local>,
    needles: jni::objects::JObjectArray<'local>,
    max_strings: jint,
    limits: jni::objects::JIntArray<'local>,
) -> jni::sys::jstring {
    guarded(std::ptr::null_mut(), || {
        let data = match env.convert_byte_array(&bytes) {
            Ok(data) => data,
            Err(_) => {
                let _ = env.exception_clear();
                return std::ptr::null_mut();
            }
        };

        let count = match env.get_array_length(&needles) {
            Ok(count) => count,
            Err(_) => return std::ptr::null_mut(),
        };

        let mut values: Vec<String> = Vec::with_capacity(count.max(0) as usize);

        for index in 0..count {
            let element = match env.get_object_array_element(&needles, index) {
                Ok(element) => element,
                Err(_) => return std::ptr::null_mut(),
            };

            if element.is_null() {
                continue;
            }

            let text = JString::from(element);

            match read_rust_string(&mut env, &text) {
                Some(value) => values.push(value),
                None => return std::ptr::null_mut(),
            }
        }

        let limit_values = match read_limits(&mut env, &limits) {
            Some(values) => values,
            None => return std::ptr::null_mut(),
        };

        let limits = crate::dex::Limits::from_array(&limit_values);
        let slice = unsafe { std::slice::from_raw_parts(data.as_ptr() as *const u8, data.len()) };
        let json = crate::dex::scan_strings_json(slice, &values, max_strings, &limits);

        new_jstring(&mut env, json)
    })
}

/// `LogFoxNative.nativeDexSearchStrings(bytes: ByteArray, query: String, regex: Boolean, ignoreCase: Boolean, maxResults: Int, maxLength: Int, maxStrings: Int, limits: IntArray): String?`
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeDexSearchStrings<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    bytes: jni::objects::JByteArray<'local>,
    query: JString<'local>,
    regex_mode: jboolean,
    ignore_case: jboolean,
    max_results: jint,
    max_length: jint,
    max_strings: jint,
    limits: jni::objects::JIntArray<'local>,
) -> jni::sys::jstring {
    guarded(std::ptr::null_mut(), || {
        let data = match env.convert_byte_array(&bytes) {
            Ok(data) => data,
            Err(_) => {
                let _ = env.exception_clear();
                return std::ptr::null_mut();
            }
        };

        let query_text = match read_rust_string(&mut env, &query) {
            Some(value) => value,
            None => return std::ptr::null_mut(),
        };

        let limit_values = match read_limits(&mut env, &limits) {
            Some(values) => values,
            None => return std::ptr::null_mut(),
        };

        let limits = crate::dex::Limits::from_array(&limit_values);
        let slice = unsafe { std::slice::from_raw_parts(data.as_ptr() as *const u8, data.len()) };
        let json = crate::dex::search_strings_json(
            slice,
            &query_text,
            regex_mode != 0,
            ignore_case != 0,
            max_results,
            max_length,
            max_strings,
            &limits,
        );

        new_jstring(&mut env, json)
    })
}

/// `LogFoxNative.nativeApkKeywordScan(bytes: ByteArray, length: Int, keywords: Array<String>): IntArray?`
///
/// Single-pass ASCII case-folded multi-keyword scan of raw dex bytes (`bytes[0 until length]`).
/// Returns the sorted indices of the keywords found in `keywords`, or null when called with
/// unreadable arguments.
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeApkKeywordScan<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    bytes: jni::objects::JByteArray<'local>,
    length: jint,
    keywords: jni::objects::JObjectArray<'local>,
) -> jni::sys::jintArray {
    guarded(std::ptr::null_mut(), || {
        let array_len = match env.get_array_length(&bytes) {
            Ok(len) => len,
            Err(_) => return std::ptr::null_mut(),
        };

        if length < 0 || length > array_len {
            return std::ptr::null_mut();
        }

        // Only copy the valid prefix: the Kotlin caller reuses a growing read buffer whose
        // capacity can exceed the number of bytes actually read from a zip entry.
        let mut data = vec![0u8; length as usize];

        if length > 0 {
            if let Err(_) = env.get_byte_array_region(&bytes, 0, unsafe {
                std::slice::from_raw_parts_mut(data.as_mut_ptr() as *mut i8, data.len())
            }) {
                let _ = env.exception_clear();
                return std::ptr::null_mut();
            }
        }

        let count = match env.get_array_length(&keywords) {
            Ok(count) => count,
            Err(_) => return std::ptr::null_mut(),
        };

        let mut values: Vec<String> = Vec::with_capacity(count.max(0) as usize);

        for index in 0..count {
            let element = match env.get_object_array_element(&keywords, index) {
                Ok(element) => element,
                Err(_) => return std::ptr::null_mut(),
            };

            if element.is_null() {
                return std::ptr::null_mut();
            }

            match read_rust_string(&mut env, &JString::from(element)) {
                Some(value) => values.push(value),
                None => return std::ptr::null_mut(),
            }
        }

        let matcher = match crate::apk_keywords::KeywordMatcher::new(&values) {
            Some(matcher) => matcher,
            None => return std::ptr::null_mut(),
        };

        let hits: Vec<i32> = matcher.scan(&data).into_iter().map(|index| index as i32).collect();

        match env.new_int_array(hits.len() as jsize) {
            Ok(array) => {
                if let Err(_) = env.set_int_array_region(&array, 0, &hits) {
                    let _ = env.exception_clear();
                    return std::ptr::null_mut();
                }

                array.into_raw()
            }
            Err(_) => {
                let _ = env.exception_clear();
                std::ptr::null_mut()
            }
        }
    })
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

            let handle = compile_units_handle(&units, ignore_case != 0) as jlong;

            // A pattern is usually short, but a huge one must not stay pinned per thread for the
            // life of the process (the other entry points all release large scratch)
            release_large(&mut units, PINNED_UNITS);

            handle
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

            let outcome = matches_units(handle as u64, &units);

            release_large(&mut units, PINNED_UNITS);

            match outcome {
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
        MATCHED_UNITS.with(|matched_cell| {
            let mut matched = matched_cell.borrow_mut();
            matched.clear();

            let info = UNITS.with(|units| {
                let mut units = units.borrow_mut();

                if !read_utf16(&mut env, &text, &mut units) {
                    return None;
                }

                let info = scan_units_into(handle as u64, &units, &mut matched);

                release_large(&mut units, PINNED_UNITS);

                info
            });

            let (state_count, budget_exceeded_line) = match info {
                Some(info) => info,
                // The handle was released under us: the caller falls back to the Kotlin engine
                None => {
                    release_large(&mut matched, PINNED_RECORDS);
                    return std::ptr::null_mut();
                }
            };

            let count = matched.len();

            // Zero-copy write: the header and the indices go straight into the JVM array,
            // without a second Vec<jint> and its per-element push loop.
            let array = match env.new_int_array((count + 4) as jsize) {
                Ok(array) => array,
                Err(_) => {
                    release_large(&mut matched, PINNED_RECORDS);
                    return std::ptr::null_mut();
                }
            };

            let header: [jint; 4] = [
                match budget_exceeded_line {
                    Some(_) => STATUS_BUDGET_EXCEEDED,
                    None => STATUS_OK,
                },
                state_count as jint,
                count as jint,
                match budget_exceeded_line {
                    Some(line) => line as jint,
                    None => -1,
                },
            ];

            if env.set_int_array_region(&array, 0, &header).is_err() {
                release_large(&mut matched, PINNED_RECORDS);
                return std::ptr::null_mut();
            }

            if count > 0 {
                // SAFETY: u32 and jint (i32) have the same size and alignment, and every index
                // is a line index < count, which new_int_array above already accepted as jsize.
                let indices: &[jint] = unsafe {
                    std::slice::from_raw_parts(matched.as_ptr() as *const jint, count)
                };

                if env.set_int_array_region(&array, 4, indices).is_err() {
                    release_large(&mut matched, PINNED_RECORDS);
                    return std::ptr::null_mut();
                }
            }

            release_large(&mut matched, PINNED_RECORDS);

            array.into_raw()
        })
    })
}

/// `LogFoxNative.nativeFindRanges(handle: Long, text: String, maxMatches: Int): IntArray?`
///
/// Packed layout: `[count, start0, end0, start1, end1, ...]` - the leftmost-first match spans
/// of the highlight engine, computed in one call instead of one `Regex.findAll` per line.
/// Returns null when the handle is unknown, the work budget ran out or the array could not be
/// created: the Kotlin caller then keeps its own regex for the highlight.
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeFindRanges<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    text: JString<'local>,
    max_matches: jint,
) -> jintArray {
    guarded(std::ptr::null_mut(), || {
        let compiled = match lookup(handle as u64) {
            Some(compiled) => compiled,
            None => return std::ptr::null_mut(),
        };

        let ranges = UNITS.with(|units_cell| {
            let mut units = units_cell.borrow_mut();

            if !read_utf16(&mut env, &text, &mut units) {
                return None;
            }

            let ranges = compiled.find_ranges(&units, max_matches.max(1) as usize);

            release_large(&mut units, PINNED_UNITS);

            ranges
        });

        let ranges = match ranges {
            Some(ranges) => ranges,
            None => return std::ptr::null_mut(),
        };

        // Packed in a thread-local scratch vector instead of a fresh Vec<jint> per call, the
        // same way the contains scan packs its matches (see MATCHED).
        let count = ranges.len();

        RANGE_VALUES.with(|cell| {
            let mut values = cell.borrow_mut();

            values.clear();
            values.reserve(1 + count * 2);
            values.push(count as jint);

            for (start, end) in ranges.iter() {
                values.push(*start as jint);
                values.push(*end as jint);
            }

            let array = new_int_array(&mut env, &values);

            release_large(&mut values, PINNED_UNITS);

            array
        })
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

            // ~4M newline bytes could produce 4M records = 48M i64 in the Rust Vec plus the
            // same-size JVM long[], i.e. ~768 MB and an uncatchable allocator abort. Above
            // this line cap let the Kotlin parser handle the input instead.
            if records.len() > MAX_PARSE_LINES * 12 {
                release_large(&mut records, PINNED_RECORDS);
                return std::ptr::null_mut();
            }

            let array = match env.new_long_array(records.len() as jsize) {
                Ok(array) => array,
                Err(_) => {
                    release_large(&mut records, PINNED_RECORDS);
                    return std::ptr::null_mut();
                }
            };

            if env.set_long_array_region(&array, 0, &records).is_err() {
                release_large(&mut records, PINNED_RECORDS);
                return std::ptr::null_mut();
            }

            release_large(&mut records, PINNED_RECORDS);

            array.into_raw()
        })
    })
}

/// `LogFoxNative.nativeScanContains(text: String, needle: String, ignoreCase: Boolean): IntArray?`
///
/// Indices of the lines of `text` (split like a Kotlin list joined with '\n', see
/// [`logline::lines_keep_trailing`]) whose text contains `needle`, in one call. Packed as
/// `[count, ...indices]`; null when the strings cannot be read (the caller falls back).
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeScanContains<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    text: JString<'local>,
    needle: JString<'local>,
    ignore_case: jboolean,
) -> jintArray {
    guarded(std::ptr::null_mut(), || {
        // Thread-local needle scratch: the previous code allocated a fresh Vec on every call
        // (the scanner is called once per poll tick), then another for the indices and a third
        // for the packed result
        NEEDLE.with(|needle_cell| {
            let mut needle_units = needle_cell.borrow_mut();

            if !read_utf16(&mut env, &needle, &mut needle_units) || needle_units.is_empty() {
                release_large(&mut needle_units, NEEDLE_PINNED_UNITS);
                return std::ptr::null_mut();
            }

            let result = NEEDLE_FOLDED.with(|folded_cell| {
                // Fold the needle once for the whole batch (not once per line)
                let mut folded = folded_cell.borrow_mut();
                folded.prepare(&needle_units);

                MATCHED.with(|matched_cell| {
                    let mut matched = matched_cell.borrow_mut();
                    matched.clear();
                    // Slot 0 is the count placeholder, filled in below: no O(n) insert(0)
                    matched.push(0);

                    let readable = UNITS.with(|units| {
                        let mut units = units.borrow_mut();

                        if !read_utf16(&mut env, &text, &mut units) {
                            return false;
                        }

                        for (index, line) in logline::lines_keep_trailing(&units).enumerate() {
                            if contains::contains_units_folded(line, &folded, ignore_case != 0) {
                                matched.push(index as jint);
                            }
                        }

                        release_large(&mut units, PINNED_UNITS);

                        true
                    });

                    if !readable {
                        release_large(&mut matched, PINNED_RECORDS);
                        return std::ptr::null_mut();
                    }

                    matched[0] = (matched.len() - 1) as jint;

                    let array = new_int_array(&mut env, &matched);

                    release_large(&mut matched, PINNED_RECORDS);

                    array
                })
            });

            release_large(&mut needle_units, NEEDLE_PINNED_UNITS);

            result
        })
    })
}

/// `LogFoxNative.nativeScanContainsRanges(text, needle, ignoreCase, maxMatches): IntArray?`
///
/// Non-overlapping `[count, start0, len0, start1, len1, ...]` matches of `needle` in `text`,
/// the Kotlin highlight loop `indexOf(query, index, ignoreCase)` + `index += query.length` in
/// one native pass (see [`contains::find_ranges_folded`] for the exact folding rule). Null when
/// a string cannot be read or the needle is empty (the caller falls back to the Kotlin loop).
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeScanContainsRanges<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    text: JString<'local>,
    needle: JString<'local>,
    ignore_case: jboolean,
    max_matches: jint,
) -> jintArray {
    guarded(std::ptr::null_mut(), || {
        // A highlight search runs once per query change; the only allocation that matters is
        // the haystack UTF-16 copy, which goes through the shared thread-local buffer
        UNITS.with(|units| {
            let mut units = units.borrow_mut();

            if !read_utf16(&mut env, &text, &mut units) {
                release_large(&mut units, PINNED_UNITS);
                return std::ptr::null_mut();
            }

            let mut needle_units: Vec<u16> = Vec::new();

            if !read_utf16(&mut env, &needle, &mut needle_units) || needle_units.is_empty() {
                release_large(&mut units, PINNED_UNITS);
                return std::ptr::null_mut();
            }

            let result = {
                let folded = contains::FoldedNeedle::new(&needle_units);
                let mut ranges = Vec::new();

                contains::find_ranges_folded(
                    &units,
                    &folded,
                    ignore_case != 0,
                    max_matches.max(0) as usize,
                    &mut ranges,
                );

                let mut packed = Vec::with_capacity(ranges.len() / 2 + 1);
                packed.push((ranges.len() / 2) as jint);
                packed.extend(ranges.iter().map(|&value| value as jint));

                new_int_array(&mut env, &packed)
            };

            release_large(&mut units, PINNED_UNITS);

            result
        })
    })
}

/// `LogFoxNative.nativeStripPrefixBodyStart(line: String): Int`
///
/// Index in `line` where the crash-log body starts after a standard logcat prefix
/// (threadtime / epoch, with or without uid; brief / brief pid), or -1 when the line has no
/// such prefix. `CrashLogAnalyzer.bodyOf` used six regexes for this on every line of every pass.
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeStripPrefixBodyStart<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    line: JString<'local>,
) -> jint {
    guarded(-1, || {
        UNITS.with(|units| {
            let mut units = units.borrow_mut();

            if !read_utf16(&mut env, &line, &mut units) {
                return -1;
            }

            let start = match crashlog::strip_prefix_body_start(&units) {
                Some(index) => index as jint,
                None => -1,
            };

            release_large(&mut units, PINNED_UNITS);

            start
        })
    })
}

/// `LogFoxNative.nativeContainsSecret(text: String): Int`
///
/// 1 when the text matches the «only secrets» filter (JWT, labelled secret, 32..128 hex run,
/// 40+ base64 blob), 0 when it does not, -1 when the string could not be read (fall back).
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeContainsSecret<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    text: JString<'local>,
) -> jint {
    guarded(-1, || {
        UNITS.with(|units| {
            let mut units = units.borrow_mut();

            if !read_utf16(&mut env, &text, &mut units) {
                return -1;
            }

            let hit = secret::contains_secret(&units);

            release_large(&mut units, PINNED_UNITS);

            if hit { 1 } else { 0 }
        })
    })
}

/// `LogFoxNative.nativeScanCrashLines(text: String): IntArray?`
///
/// Single-pass crash dump annotation: `[lineStart, bodyStartRelative, flags]` per line (see
/// `crashlog::scan_crash_lines`). Replaces the per-line `nativeStripPrefixBodyStart` call and
/// the per-line regex prefix/frame attempts of `CrashLogAnalyzer`: one JNI call, one UTF-16 copy
/// and one linear scan for the whole dump (up to 1 MB) instead of four passes of them.
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeScanCrashLines<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    text: JString<'local>,
) -> jintArray {
    guarded(std::ptr::null_mut(), || {
        MATCHED.with(|matched_cell| {
            let mut matched = matched_cell.borrow_mut();
            matched.clear();

            let readable = UNITS.with(|units| {
                let mut units = units.borrow_mut();

                if !read_utf16(&mut env, &text, &mut units) {
                    return false;
                }

                crashlog::scan_crash_lines(&units, &mut matched);

                release_large(&mut units, PINNED_UNITS);

                true
            });

            if !readable {
                release_large(&mut matched, PINNED_RECORDS);
                return std::ptr::null_mut();
            }

            let array = new_int_array(&mut env, &matched);

            release_large(&mut matched, PINNED_RECORDS);

            array
        })
    })
}

/// `LogFoxNative.nativeScanSecrets(text: String): IntArray?`
///
/// Indices of the lines of `text` (split like a Kotlin list joined with '\n', see
/// [`logline::lines_keep_trailing`]) that carry a credential, packed as `[count, ...indices]`
/// like [`nativeScanContains`]; null when the string cannot be read (the caller falls back to
/// the per-line entry point).
#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeScanSecrets<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    text: JString<'local>,
) -> jintArray {
    guarded(std::ptr::null_mut(), || {
        MATCHED.with(|matched_cell| {
            let mut matched = matched_cell.borrow_mut();
            matched.clear();
            // Slot 0 is the count placeholder, filled in below: no O(n) insert(0)
            matched.push(0);

            let readable = UNITS.with(|units| {
                let mut units = units.borrow_mut();

                if !read_utf16(&mut env, &text, &mut units) {
                    return false;
                }

                for (index, line) in logline::lines_keep_trailing(&units).enumerate() {
                    if secret::contains_secret(line) {
                        matched.push(index as jint);
                    }
                }

                release_large(&mut units, PINNED_UNITS);

                true
            });

            if !readable {
                release_large(&mut matched, PINNED_RECORDS);
                return std::ptr::null_mut();
            }

            matched[0] = (matched.len() - 1) as jint;

            let array = new_int_array(&mut env, &matched);

            release_large(&mut matched, PINNED_RECORDS);

            array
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

        // Reject before parse_lines_into reserves line_count * RECORD_STRIDE i64s: a huge
        // newline-only text must not abort the allocator before the guard below can run.
        if !logline::parse_lines_into_limited(&units, out, MAX_PARSE_LINES) {
            release_large(&mut units, PINNED_UNITS);
            return false;
        }

        release_large(&mut units, PINNED_UNITS);

        true
    })
}

// ---------------------------------------------------------------------------------------------
// ProGuard/R8 mapping index: parse once from a file path, retrace UTF-16 stack traces in place.
// ---------------------------------------------------------------------------------------------

struct ProguardRegistry {
    next_handle: u64,
    entries: HashMap<u64, Arc<proguard::ProguardMapping>>,
}

fn proguard_registry() -> &'static RwLock<ProguardRegistry> {
    static REGISTRY: OnceLock<RwLock<ProguardRegistry>> = OnceLock::new();

    REGISTRY.get_or_init(|| {
        RwLock::new(ProguardRegistry {
            next_handle: 1,
            entries: HashMap::new(),
        })
    })
}

fn proguard_write_registry() -> std::sync::RwLockWriteGuard<'static, ProguardRegistry> {
    proguard_registry()
        .write()
        .unwrap_or_else(|error| error.into_inner())
}

fn proguard_read_registry() -> std::sync::RwLockReadGuard<'static, ProguardRegistry> {
    proguard_registry()
        .read()
        .unwrap_or_else(|error| error.into_inner())
}

/// Copies UTF-16 code units into a new Java String via `NewString`, preserving surrogate pairs
/// (unlike `JNIEnv::new_string`, which goes through CESU-8).
fn write_utf16<'local>(env: &mut JNIEnv<'local>, units: &[u16]) -> Option<JString<'local>> {
    let raw = env.get_native_interface();
    let table: *const jni::sys::JNINativeInterface_ = unsafe { *raw };
    let new_string = unsafe { (*table).NewString }?;

    if units.len() > i32::MAX as usize {
        return None;
    }

    let result = unsafe { new_string(raw, units.as_ptr(), units.len() as jni::sys::jsize) };

    if result.is_null() {
        return None;
    }

    Some(unsafe { JString::from_raw(result) })
}

#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeProguardParse<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    path: JString<'local>,
    max_methods: jint,
) -> jlong {
    guarded(-4, || {
        let path = match env.get_string(&path) {
            Ok(path) => path,
            Err(_) => return -4,
        };
        let path = String::from(path);

        match proguard::parse_file(&path, max_methods.max(0) as usize) {
            Ok(mapping) => {
                let mut registry = proguard_write_registry();
                let handle = registry.next_handle;
                registry.next_handle += 1;
                registry.entries.insert(handle, Arc::new(mapping));
                handle as jlong
            }
            Err(proguard::ParseError::NotAMapping) => -1,
            Err(proguard::ParseError::TooManyMethods(_)) => -2,
            Err(proguard::ParseError::Unsupported) => -3,
            Err(proguard::ParseError::Io) => -4,
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeProguardRetrace<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    text: JString<'local>,
) -> JString<'local> {
    guarded(
        unsafe { JString::from_raw(std::ptr::null_mut()) },
        || {
            let handle = match u64::try_from(handle) {
                Ok(handle) if handle > 0 => handle,
                _ => return unsafe { JString::from_raw(std::ptr::null_mut()) },
            };

            let mapping = match proguard_read_registry().entries.get(&handle) {
                Some(mapping) => Arc::clone(mapping),
                None => return unsafe { JString::from_raw(std::ptr::null_mut()) },
            };

            let mut units = Vec::new();

            if !read_utf16(&mut env, &text, &mut units) {
                return unsafe { JString::from_raw(std::ptr::null_mut()) };
            }

            let retraced = mapping.retrace(&units);
            release_large(&mut units, PINNED_UNITS);

            write_utf16(&mut env, &retraced)
                .unwrap_or_else(|| unsafe { JString::from_raw(std::ptr::null_mut()) })
        },
    )
}

#[no_mangle]
pub extern "system" fn Java_com_f0x1d_logfox_nativebridge_LogFoxNative_nativeProguardFree<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    guarded((), || {
        if let Ok(handle) = u64::try_from(handle) {
            proguard_write_registry().entries.remove(&handle);
        }
    })
}

#[cfg(test)]
mod contains_scan_tests {
    use crate::contains::contains_units;
    use crate::logline::lines_keep_trailing;
    use crate::regex::to_units;

    fn scan(lines: &[&str], needle: &str, ignore_case: bool) -> Vec<usize> {
        let joined = lines.join("\n");
        let units = to_units(&joined);
        let needle = to_units(needle);

        lines_keep_trailing(&units)
            .enumerate()
            .filter(|(_, line)| contains_units(line, &needle, ignore_case))
            .map(|(index, _)| index)
            .collect()
    }

    #[test]
    fn finds_lines_containing_the_needle() {
        let lines = ["plain", "an ERROR here", "nothing", "error again", ""];

        assert_eq!(scan(&lines, "error", true), vec![1, 3]);
        assert_eq!(scan(&lines, "ERROR", false), vec![1]);
        assert_eq!(scan(&lines, "ERROR", true), vec![1, 3]);
        assert_eq!(scan(&lines, "zzz", true), Vec::<usize>::new());
    }

    #[test]
    fn empty_lines_and_trailing_empty_line_align_with_kotlin() {
        // The joined text ends with '\n' when the last line is empty: the scanner has to see
        // that empty last line, otherwise indices would drop it silently.
        let lines = ["", "x", ""];

        assert_eq!(scan(&lines, "x", false), vec![1]);

        let single = [""];
        assert_eq!(scan(&single, "x", false), Vec::<usize>::new());
    }

    #[test]
    #[ignore]
    fn bench_scan_contains() {
        use crate::contains::{contains_units, contains_units_folded, FoldedNeedle};
        use std::time::Instant;

        let lines: Vec<String> = (0..60_000)
            .map(|i| {
                format!(
                    "12-27 07:00:{:02}.{:03}  1000  2000 D Tag{}: some log line payload error-ish message #{}",
                    i % 60,
                    i % 1000,
                    i % 40,
                    i
                )
            })
            .collect();
        let joined = lines.join("\n");
        let units = to_units(&joined);
        let needle = to_units("Tag17");
        let folded = FoldedNeedle::new(&needle);

        let rounds: u32 = 3;

        let mut start = Instant::now();
        let mut matched_slow = 0usize;
        for _ in 0..rounds {
            matched_slow = 0;
            for line in lines_keep_trailing(&units) {
                if contains_units(line, &needle, true) {
                    matched_slow += 1;
                }
            }
        }
        let slow = start.elapsed() / rounds;

        start = Instant::now();
        let mut matched_fast = 0usize;
        for _ in 0..rounds {
            matched_fast = 0;
            for line in lines_keep_trailing(&units) {
                if contains_units_folded(line, &folded, true) {
                    matched_fast += 1;
                }
            }
        }
        let fast = start.elapsed() / rounds;

        assert_eq!(matched_slow, matched_fast);
        assert!(matched_fast > 0);

        let slow_ns = slow.as_nanos() as f64 / lines.len() as f64;
        let fast_ns = fast.as_nanos() as f64 / lines.len() as f64;

        println!(
            "BENCH scan_contains slow_ns_per_line={:.1} fast_ns_per_line={:.1} speedup={:.2}x lines={} matched={}",
            slow_ns,
            fast_ns,
            slow_ns / fast_ns.max(1.0),
            lines.len(),
            matched_fast
        );
    }

    #[test]
    fn case_insensitive_matching_follows_java_region_matches() {
        let lines = ["stra\u{00df}e", "STRASSE", "\u{00df}"];

        // 'ß' does not expand to "ss" in Java's 1:1 mapping: "ss" hits STRASSE but not straße
        assert_eq!(scan(&lines, "ss", true), vec![1]);
        // "stra" is an ASCII prefix of both "straße" (ASCII s,t,r,a) and "STRASSE"
        assert_eq!(scan(&lines, "STRA", true), vec![0, 1]);
        // non-ASCII needle folded through the 1:1 uppercase table
        assert_eq!(scan(&["\u{00c9}cole"], "\u{00e9}COLE", true), vec![0]);
        // longer than the line, no match
        assert_eq!(scan(&["ab"], "abc", true), Vec::<usize>::new());
    }
}

#[cfg(test)]
mod secret_bench_tests {
    use crate::regex::to_units;
    use crate::secret::contains_secret;
    use std::time::Instant;

    #[test]
    fn batched_secret_scan_matches_a_per_line_scan() {
        use crate::logline::lines_keep_trailing;
        use crate::scan_secret_lines;

        let lines = [
            "plain line without anything special at all",
            "I have token=abcd1234efgh in this line",
            "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcdefghij",
            "password: hunter2hunter2",
            "",
            "checksum a1b2a1b2a1b2a1b2a1b2a1b2a1b2a1b2",
            "short",
        ];

        let joined = lines.join("\n");
        let units = to_units(&joined);

        let expected: Vec<u32> = lines_keep_trailing(&units)
            .enumerate()
            .filter(|(_, line)| contains_secret(line))
            .map(|(index, _)| index as u32)
            .collect();

        assert_eq!(scan_secret_lines(&units), expected);
        assert!(expected.len() >= 2);

        // A trailing empty line must not shift the indices of the lines before it
        let trailing = to_units("token=abcd1234efgh\n");
        assert_eq!(scan_secret_lines(&trailing), vec![0]);
    }

    #[test]
    #[ignore]
    fn bench_scan_secrets() {
        use crate::scan_secret_lines;

        let lines: Vec<String> = (0..60_000)
            .map(|i| {
                format!(
                    "12-28 07:00:{:02}.{:03}  1000  2000 {} Tag{}: payload value={} session={}",
                    i % 60,
                    i % 1000,
                    i % 100,
                    i % 50,
                    i,
                    if i % 97 == 0 { "token=abcd1234efgh" } else { "ok" }
                )
            })
            .collect();
        let joined = lines.join("\n");
        let units = to_units(&joined);

        let rounds: u32 = 5;

        let start = Instant::now();
        let mut matched = 0usize;
        for _ in 0..rounds {
            matched = scan_secret_lines(&units).len();
        }
        let elapsed = start.elapsed() / rounds;

        println!(
            "BENCH scan_secrets ns_per_line={:.1} lines={} matched={}",
            elapsed.as_nanos() as f64 / lines.len() as f64,
            lines.len(),
            matched
        );

        assert!(matched > 0);
    }

    #[test]
    #[ignore]
    fn bench_secret_contains() {
        let mut lines: Vec<String> = (0..60_000)
            .map(|i| {
                format!(
                    "12-27 07:00:{:02}.{:03}  1000  2000 D Tag{}: ordinary log line payload #{}",
                    i % 60,
                    i % 1000,
                    i % 40,
                    i
                )
            })
            .collect();

        // Every 100th line carries one of the secrets the filter is looking for.
        for i in (0..lines.len()).step_by(100) {
            lines[i] = format!(
                "12-27 07:01:00.000  1000  2000 W Auth: authorization: Bearer eyJabcdef.ghijkl.mnopqr {}",
                i
            );
        }

        let units: Vec<Vec<u16>> = lines.iter().map(|line| to_units(line)).collect();

        let rounds: u32 = 3;
        let mut matched = 0usize;
        let start = Instant::now();

        for _ in 0..rounds {
            matched = 0;

            for line in &units {
                if contains_secret(line) {
                    matched += 1;
                }
            }
        }

        let elapsed = start.elapsed();
        let ns_per_line = elapsed.as_nanos() as f64 / (units.len() as f64 * rounds as f64);

        println!(
            "BENCH secret_contains ns_per_line={:.1} lines={} matched={}",
            ns_per_line,
            units.len(),
            matched
        );

        assert!(matched > 0);
    }
}
