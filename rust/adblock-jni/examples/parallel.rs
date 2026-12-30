//! Development helper: `shouldInterceptRequest` is called from several
//! threads. With `unsync-regex-caching` off, the engine's
//! internal `regex_manager` turns into a `Mutex` and every `check` call
//! takes it. Does this serialize concurrent queries?
//!
//! `cargo run --release --example parallel -- <filter-directory>`

use adblock::lists::{FilterSet, ParseOptions};
use adblock::request::Request;
use adblock::Engine;
use std::sync::Arc;
use std::time::Instant;

const PER_THREAD: u32 = 20_000;
const SOURCE: &str = "https://www.hurriyet.com.tr/gundem/haber-detay-12345678";

fn samples() -> Vec<Request> {
    [
        ("https://www.hurriyet.com.tr/static/css/main.8f2a1c.css", "stylesheet"),
        ("https://www.hurriyet.com.tr/img/2026/08/12/foto.jpg", "image"),
        ("https://cdn.hurriyet.com.tr/bundle/vendor.4b91.js", "script"),
        ("https://www.google-analytics.com/analytics.js", "script"),
        ("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", "script"),
        ("https://securepubads.g.doubleclick.net/tag/js/gpt.js", "script"),
        ("https://fonts.gstatic.com/s/roboto/v30/KFOmCnqEu92.woff2", "font"),
        ("https://www.facebook.com/tr/?id=123&ev=PageView", "image"),
    ]
    .iter()
    .map(|(u, t)| Request::new(u, SOURCE, t, "get").unwrap())
    .collect()
}

fn main() {
    let dir = std::env::args().nth(1).expect("usage: parallel <filter-directory>");
    let mut set = FilterSet::new(true);
    let mut paths: Vec<_> = std::fs::read_dir(&dir)
        .expect("could not read directory")
        .filter_map(|e| e.ok())
        .map(|e| e.path())
        .filter(|p| p.extension().map(|x| x == "txt").unwrap_or(false))
        .collect();
    paths.sort();
    for p in &paths {
        set.add_filter_list(std::fs::read_to_string(p).unwrap(), ParseOptions::default());
    }
    let engine = Arc::new(Engine::new_with_filter_set(set));

    for threads in [1usize, 2, 4] {
        let t = Instant::now();
        let mut handles = Vec::new();
        for _ in 0..threads {
            let engine = Arc::clone(&engine);
            handles.push(std::thread::spawn(move || {
                let reqs = samples();
                let mut hits = 0u32;
                for i in 0..PER_THREAD {
                    if engine
                        .check_network_request(&reqs[i as usize % reqs.len()])
                        .filter.is_some()
                    {
                        hits += 1;
                    }
                }
                hits
            }));
        }
        let mut hits = 0u32;
        for h in handles {
            hits += h.join().unwrap();
        }
        let el = t.elapsed();
        let total = PER_THREAD as u64 * threads as u64;
        println!(
            "{} threads: {:?} total, {:6.0} ns per request, throughput {:8.0} requests/s  (matches {})",
            threads,
            el,
            el.as_nanos() as f64 / total as f64,
            total as f64 / el.as_secs_f64(),
            hits,
        );
    }
}
