//! A thin JNI bridge for Brave's `adblock` engine.
//!
//! The engine itself implements uBlock Origin filter syntax (network rules, cosmetic
//! filters, scriptlet and redirect resources). The code here only exposes a safe
//! surface to the Kotlin side and merges the CSS on the Rust side to keep JNI
//! boundary crossings to a minimum.

pub mod hosts;
#[allow(dead_code)]
mod bundled_resources;

use std::collections::HashSet;
use std::sync::Arc;

use adblock::lists::{FilterFormat, FilterSet, ParseOptions};
use adblock::request::Request;
use adblock::Engine;

use jni::objects::{JClass, JObjectArray, JString};
use jni::sys::{jboolean, jint, jlong, jobjectArray, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

/// Bit mask of the `check_network_request` result (shared with the Kotlin side).
const R_MATCHED: jint = 1;
const R_EXCEPTION: jint = 1 << 1;
const R_IMPORTANT: jint = 1 << 2;
const R_REDIRECT: jint = 1 << 3;

/// Maximum number of selectors fitted into a single CSS block. Long selector
/// lists slow down style resolution on weak devices, so they are split.
const CSS_CHUNK: usize = 250;

struct Handle {
    engine: Arc<Engine>,
}

/// The engine is queried from several Java threads at the same time. This bound
/// stops the build if the `single-thread` feature (on by default) is enabled
/// by accident.
const _: fn() = || {
    fn assert_send_sync<T: Send + Sync>() {}
    assert_send_sync::<Engine>();
};

#[inline]
fn as_handle<'a>(ptr: jlong) -> Option<&'a Handle> {
    if ptr == 0 {
        None
    } else {
        unsafe { Some(&*(ptr as *const Handle)) }
    }
}

fn into_ptr(h: Handle) -> jlong {
    Box::into_raw(Box::new(h)) as jlong
}

fn jstr(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s).map(|v| v.into()).unwrap_or_default()
}

/// Splits selectors into `a,b,c{display:none!important}` blocks.
fn selectors_to_css(selectors: &HashSet<String>) -> String {
    if selectors.is_empty() {
        return String::new();
    }
    let mut out = String::with_capacity(selectors.len() * 24);
    for chunk in selectors
        .iter()
        .collect::<Vec<_>>()
        .chunks(CSS_CHUNK)
    {
        let mut first = true;
        for s in chunk {
            if !first {
                out.push(',');
            }
            out.push_str(s);
            first = false;
        }
        out.push_str("{display:none!important}");
    }
    out
}

fn string_array<'l>(env: &mut JNIEnv<'l>, items: &[String]) -> jobjectArray {
    let class = match env.find_class("java/lang/String") {
        Ok(c) => c,
        Err(_) => return std::ptr::null_mut(),
    };
    let empty = match env.new_string("") {
        Ok(s) => s,
        Err(_) => return std::ptr::null_mut(),
    };
    let arr: JObjectArray = match env.new_object_array(items.len() as i32, class, &empty) {
        Ok(a) => a,
        Err(_) => return std::ptr::null_mut(),
    };
    for (i, s) in items.iter().enumerate() {
        if let Ok(js) = env.new_string(s) {
            let _ = env.set_object_array_element(&arr, i as i32, js);
        }
    }
    arr.into_raw()
}

// ---------------------------------------------------------------- lifecycle
//
// Filter list text and the engine cache never enter the Java heap: Kotlin only
// passes file paths, and reading and writing happen here. Previously an 8 MB
// list text was multiplied several times on the Java heap through `readText`
// copies, a growing `StringBuilder` and `toString()` (on an SM-G530FZ the Java
// heap went 6 -> 68 MB during a build), and was then copied once more across the
// JNI boundary; the 12 MB `engine.bin` was also read into a Java `byte[]` on
// every cold start.

/// Reads Java `String[]` file paths.
fn paths_of(env: &mut JNIEnv, paths: &JObjectArray) -> Vec<String> {
    let len = env.get_array_length(paths).unwrap_or(0);
    let mut out = Vec::with_capacity(len as usize);
    for i in 0..len {
        if let Ok(obj) = env.get_object_array_element(paths, i) {
            let js = JString::from(obj);
            out.push(jstr(env, &js));
        }
    }
    out
}

/// Reads a file as text. Invalid UTF-8 (a corrupt list) is read with replacement
/// characters like Kotlin's `readText`; if valid there is no copy.
fn read_text(path: &str) -> Option<String> {
    let bytes = std::fs::read(path).ok()?;
    Some(match String::from_utf8(bytes) {
        Ok(s) => s,
        Err(e) => String::from_utf8_lossy(e.as_bytes()).into_owned(),
    })
}

/// Writes to a temporary file first and then moves it into place: if the write is
/// interrupted the old file stays intact. Moving into place (a new file node) also
/// leaves the bytes under an engine using the old mapped cache unchanged.
fn write_atomic(path: &str, parts: &[&[u8]]) -> bool {
    use std::io::Write;
    let tmp = format!("{path}.tmp");
    let written = std::fs::File::create(&tmp)
        .and_then(|mut f| {
            for p in parts {
                f.write_all(p)?;
            }
            f.sync_data()
        })
        .is_ok();
    written && std::fs::rename(&tmp, path).is_ok()
}

/// Padding at the start of `engine.bin`. adblock's header is 29 bytes; with 3 bytes
/// of padding the FlatBuffer data starts at byte 32 of the file, i.e. at an 8-byte
/// aligned address in a page-aligned mapping, and can be used without copying.
const CACHE_PAD: [u8; 3] = [0; 3];

/// Mapped cache file; the mapping stays open for as long as the engine lives.
struct MappedCache {
    map: memmap2::Mmap,
}

impl AsRef<[u8]> for MappedCache {
    fn as_ref(&self) -> &[u8] {
        &self.map[CACHE_PAD.len()..]
    }
}

extern "C" {
    fn madvise(addr: *mut std::ffi::c_void, len: usize, advice: i32) -> i32;
}
const MADV_RANDOM: i32 = 1;
const MADV_DONTNEED: i32 = 4;

/// True when at least half of the first 400 non-comment lines are hosts-file entries
/// (`0.0.0.0 example.com`). Such a list is parsed as `FilterFormat::Hosts`.
fn looks_like_hosts(text: &str) -> bool {
    let mut total = 0u32;
    let mut hosts = 0u32;
    for line in text.lines() {
        let l = line.trim();
        if l.is_empty() || l.starts_with('#') || l.starts_with('!') || l.starts_with('[') {
            continue;
        }
        total += 1;
        let mut parts = l.split_whitespace();
        let ip = parts.next().unwrap_or("");
        if matches!(ip, "0.0.0.0" | "127.0.0.1" | "::" | "::1") && parts.next().is_some() {
            hosts += 1;
        }
        if total >= 400 {
            break;
        }
    }
    total > 0 && hosts * 2 >= total
}

/// Builds a new engine from the lists. Each list is added separately; files are not
/// concatenated into one text, so only one list's text is in memory at a time.
///
#[no_mangle]
pub extern "system" fn Java_com_orbit_browser_adblock_NativeAdblock_nativeNewFromFiles(
    mut env: JNIEnv,
    _class: JClass,
    paths: JObjectArray,
    extra: JString,
    optimize: jboolean,
) -> jlong {
    let paths = paths_of(&mut env, &paths);
    let extra = jstr(&mut env, &extra);
    let mut set = FilterSet::new(false);
    for p in &paths {
        if let Some(text) = read_text(p) {
            // A list made of `0.0.0.0 host` lines (a hosts file) needs the hosts parser;
            // read as ABP syntax none of its lines would become a rule.
            let format = if looks_like_hosts(&text) {
                FilterFormat::Hosts
            } else {
                FilterFormat::Standard
            };
            // Since 0.13 the text is taken by ownership; no separate copy is made.
            set.add_filter_list(
                text,
                ParseOptions {
                    format,
                    ..ParseOptions::default()
                },
            );
        }
    }
    if !extra.is_empty() {
        set.add_filter_list(extra, ParseOptions::default());
    }
    let engine = if optimize == JNI_TRUE {
        Engine::new_with_filter_set(set)
    } else {
        Engine::new_with_filter_set_no_optimize(set)
    };
    into_ptr(Handle {
        engine: Arc::new(engine),
    })
}

/// Loads a precompiled (serialized) engine from a file. Much faster than re-parsing
/// the lists on a cold start.
#[no_mangle]
pub extern "system" fn Java_com_orbit_browser_adblock_NativeAdblock_nativeFromCacheFile(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jlong {
    let path = jstr(&mut env, &path);
    let map = match std::fs::File::open(&path).and_then(|f| unsafe { memmap2::Mmap::map(&f) }) {
        Ok(m) => m,
        Err(_) => return 0,
    };
    if map.len() <= CACHE_PAD.len() || map[..CACHE_PAD.len()] != CACHE_PAD {
        return 0;
    }
    let (addr, len) = (map.as_ptr() as *mut std::ffi::c_void, map.len());
    unsafe {
        // Matching accesses randomly: reading neighbouring pages ahead of time
        // only fills memory needlessly.
        madvise(addr, len, MADV_RANDOM);
    }
    let mut engine = Engine::default();
    match engine.deserialize_external(Box::new(MappedCache { map })) {
        Ok(in_place) => {
            if in_place {
                // The checksum read the whole file and brought every page into memory.
                // The pages are clean and file-backed: drop them, and only the part
                // touched by matching is loaded again.
                unsafe {
                    madvise(addr, len, MADV_DONTNEED);
                }
            }
            into_ptr(Handle {
                engine: Arc::new(engine),
            })
        }
        Err(_) => 0,
    }
}

/// Serializes the engine and writes it straight to a file.
#[no_mangle]
pub extern "system" fn Java_com_orbit_browser_adblock_NativeAdblock_nativeSerializeToFile(
    mut env: JNIEnv,
    _class: JClass,
    ptr: jlong,
    path: JString,
) -> jboolean {
    let h = match as_handle(ptr) {
        Some(h) => h,
        None => return JNI_FALSE,
    };
    let path = jstr(&mut env, &path);
    if write_atomic(&path, &[&CACHE_PAD, &h.engine.serialize()]) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// Builds the fast-path table of pure `||host^` rules from the lists and writes it
/// to a file. Exceptions are evaluated across lists (see [`hosts::build`]), so the
/// text is concatenated into one piece here; this copy lives only in native memory
/// and is short-lived.
#[no_mangle]
pub extern "system" fn Java_com_orbit_browser_adblock_NativeAdblock_nativeHostsToFile(
    mut env: JNIEnv,
    _class: JClass,
    paths: JObjectArray,
    extra: JString,
    out_path: JString,
) -> jboolean {
    let paths = paths_of(&mut env, &paths);
    let extra = jstr(&mut env, &extra);
    let out_path = jstr(&mut env, &out_path);
    let size: u64 = paths
        .iter()
        .filter_map(|p| std::fs::metadata(p).ok())
        .map(|m| m.len() + 1)
        .sum();
    let mut text = String::with_capacity(size as usize + extra.len() + 1);
    for p in &paths {
        if let Some(t) = read_text(p) {
            text.push_str(&t);
            text.push('\n');
        }
    }
    text.push_str(&extra);
    let table = hosts::build(&text);
    drop(text);
    if write_atomic(&out_path, &[&hosts::to_bytes(&table)]) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_orbit_browser_adblock_NativeAdblock_nativeFree(
    _env: JNIEnv,
    _class: JClass,
    ptr: jlong,
) {
    if ptr != 0 {
        unsafe {
            drop(Box::from_raw(ptr as *mut Handle));
        }
    }
}

extern "C" {
    fn mallopt(param: i32, value: i32) -> i32;
}

/// bionic `malloc.h`: all free pages including caches (API 34+) and only free
/// pages (API 28+).
const M_PURGE_ALL: i32 = -104;
const M_PURGE: i32 = -101;

/// Returns free pages held by the allocator back to the system.
///
/// An engine build creates and drops several hundred MB of temporary structures; scudo
/// does not return them by itself, so the process RSS stayed stuck at the peak of the
/// build (measured: 266 MB of a 334 MB heap was free). On older versions the unknown
/// parameter returns 0 and nothing happens.
#[no_mangle]
pub extern "system" fn Java_com_orbit_browser_adblock_NativeAdblock_nativeReleaseFreeMemory(
    _env: JNIEnv,
    _class: JClass,
) {
    unsafe {
        if mallopt(M_PURGE_ALL, 0) == 0 {
            mallopt(M_PURGE, 0);
        }
    }
}

// ------------------------------------------------------------------ network filter

/// Called from `WebViewClient.shouldInterceptRequest`; this is the hot path.
#[no_mangle]
pub extern "system" fn Java_com_orbit_browser_adblock_NativeAdblock_nativeMatch(
    mut env: JNIEnv,
    _class: JClass,
    ptr: jlong,
    url: JString,
    source_url: JString,
    request_type: JString,
    method: JString,
) -> jint {
    let h = match as_handle(ptr) {
        Some(h) => h,
        None => return 0,
    };
    let url = jstr(&mut env, &url);
    let source = jstr(&mut env, &source_url);
    let rtype = jstr(&mut env, &request_type);
    // The engine expects the method in lower case; with an unknown method `$method`
    // rules (both blocking and exception) never match.
    let method = jstr(&mut env, &method).to_ascii_lowercase();

    let req = match Request::new(&url, &source, &rtype, &method) {
        Ok(r) => r,
        Err(_) => return 0,
    };
    let res = h.engine.check_network_request(&req);

    let mut flags = 0;
    // 0.13: the `matched` field was removed; the matching blocking rule is in `filter`.
    if res.filter.is_some() {
        flags |= R_MATCHED;
    }
    if res.exception.is_some() {
        flags |= R_EXCEPTION;
    }
    if res.important {
        flags |= R_IMPORTANT;
    }
    if res.redirect.is_some() {
        flags |= R_REDIRECT;
    }
    flags
}

/// Details of a request that [`Java_com_orbit_browser_adblock_NativeAdblock_nativeMatch`]
/// flagged: `[0]` redirect resource as a `data:` URL (`""` if none), `[1]` the URL after
/// `$removeparam` (`""` if unchanged), `[2]` CSP directives from `$csp` rules (`""` if none).
/// Only called for the rare flagged request, never on the hot path.
#[no_mangle]
pub extern "system" fn Java_com_orbit_browser_adblock_NativeAdblock_nativeNetworkDetail(
    mut env: JNIEnv,
    _class: JClass,
    ptr: jlong,
    url: JString,
    source_url: JString,
    request_type: JString,
    method: JString,
) -> jobjectArray {
    let h = match as_handle(ptr) {
        Some(h) => h,
        None => return std::ptr::null_mut(),
    };
    let url = jstr(&mut env, &url);
    let source = jstr(&mut env, &source_url);
    let rtype = jstr(&mut env, &request_type);
    let method = jstr(&mut env, &method).to_ascii_lowercase();
    let req = match Request::new(&url, &source, &rtype, &method) {
        Ok(r) => r,
        Err(_) => return std::ptr::null_mut(),
    };
    let res = h.engine.check_network_request(&req);
    let csp = h.engine.get_csp_directives(&req).unwrap_or_default();
    string_array(
        &mut env,
        &[
            res.redirect.unwrap_or_default(),
            res.rewritten_url.unwrap_or_default(),
            csp,
        ],
    )
}

// -------------------------------------------------------------- cosmetic filter

/// For a page: [0] ready CSS, [1] scriptlet JS to inject,
/// [2] procedural filters (JSON), [3] generichide ("1"/"0").
#[no_mangle]
pub extern "system" fn Java_com_orbit_browser_adblock_NativeAdblock_nativeCosmetic(
    mut env: JNIEnv,
    _class: JClass,
    ptr: jlong,
    url: JString,
) -> jobjectArray {
    let h = match as_handle(ptr) {
        Some(h) => h,
        None => return std::ptr::null_mut(),
    };
    let url = jstr(&mut env, &url);
    let res = h.engine.url_cosmetic_resources(&url);

    let css = selectors_to_css(&res.hide_selectors);
    let script = res.injected_script.clone();
    let procedural = serde_json::to_string(&res.procedural_actions).unwrap_or_else(|_| "[]".into());
    let generichide = if res.generichide { "1" } else { "0" };

    string_array(
        &mut env,
        &[css, script, procedural, generichide.to_string()],
    )
}

/// Returns generic cosmetic selectors for the actual `class`/`id` values found on the
/// page. Like uBlock Origin does: instead of injecting tens of thousands of selectors
/// up front, only those that have a match in the DOM are applied --
/// that is the critical difference on low-memory devices.
#[no_mangle]
pub extern "system" fn Java_com_orbit_browser_adblock_NativeAdblock_nativeClassIdCss(
    mut env: JNIEnv,
    _class: JClass,
    ptr: jlong,
    classes: jobjectArray,
    ids: jobjectArray,
    exceptions: jobjectArray,
) -> jobjectArray {
    let h = match as_handle(ptr) {
        Some(h) => h,
        None => return std::ptr::null_mut(),
    };

    let classes = read_string_array(&mut env, classes);
    let ids = read_string_array(&mut env, ids);
    let exceptions: HashSet<String> = read_string_array(&mut env, exceptions).into_iter().collect();

    let selectors = h
        .engine
        .hidden_class_id_selectors(&classes, &ids, &exceptions);

    let set: HashSet<String> = selectors.into_iter().collect();
    string_array(&mut env, &[selectors_to_css(&set)])
}

fn read_string_array(env: &mut JNIEnv, arr: jobjectArray) -> Vec<String> {
    if arr.is_null() {
        return Vec::new();
    }
    let arr = unsafe { JObjectArray::from_raw(arr) };
    let len = env.get_array_length(&arr).unwrap_or(0);
    let mut out = Vec::with_capacity(len as usize);
    for i in 0..len {
        let obj = match env.get_object_array_element(&arr, i) {
            Ok(o) => o,
            Err(_) => continue,
        };
        let s = JString::from(obj);
        let owned: Option<String> = env.get_string(&s).ok().map(|v| v.into());
        // Each element lives as a local reference until the native call ends.
        // The cosmetic script can send up to 20,000 names in a single call;
        // on Android 7 and earlier the table has 512 entries and the process crashes on overflow.
        let _ = env.delete_local_ref(s);
        if let Some(v) = owned {
            out.push(v);
        }
    }
    out
}

// ------------------------------------------------------------------- resources

/// Loads resources into the engine. Because the engine is shared behind an `Arc`, this
/// is only valid at setup time (while no other query is running yet).
fn install_resources(ptr: jlong, resources: Vec<adblock::resources::Resource>) -> jboolean {
    let handle = match unsafe { (ptr as *mut Handle).as_mut() } {
        Some(h) => h,
        None => return JNI_FALSE,
    };
    match Arc::get_mut(&mut handle.engine) {
        Some(engine) => {
            engine.use_resources(resources);
            JNI_TRUE
        }
        None => JNI_FALSE,
    }
}

/// Loads a ready-made JSON resource bundle.
#[no_mangle]
pub extern "system" fn Java_com_orbit_browser_adblock_NativeAdblock_nativeLoadResources(
    mut env: JNIEnv,
    _class: JClass,
    ptr: jlong,
    json: JString,
) -> jboolean {
    if ptr == 0 {
        return JNI_FALSE;
    }
    let text = jstr(&mut env, &json);
    match serde_json::from_str::<Vec<adblock::resources::Resource>>(&text) {
        Ok(resources) => install_resources(ptr, resources),
        Err(_) => JNI_FALSE,
    }
}

/// Loads the uBlock Origin redirect stubs and scriptlets compiled into the library
/// (`src/bundled_resources.rs`, generated by `tools/generate_resources.py`). Like
/// `nativeLoadResources` this is only valid at setup time, before the engine is shared.
/// Trusted scriptlets (`requiresTrust`) stay disabled because lists are parsed with the
/// default permission mask.
#[no_mangle]
pub extern "system" fn Java_com_orbit_browser_adblock_NativeAdblock_nativeLoadBundledResources(
    _env: JNIEnv,
    _class: JClass,
    ptr: jlong,
) -> jboolean {
    if ptr == 0 {
        return JNI_FALSE;
    }
    install_resources(ptr, bundled_resources::bundled_resources())
}
