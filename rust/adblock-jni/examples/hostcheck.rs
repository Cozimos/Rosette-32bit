//! Fast-path verification: for every request the `hosts` table says "block" to,
//! does the full engine also say "block"?
//!
//! The fast path only gives *positive* decisions; so the only danger is a wrong
//! block (blocking a request the full engine would allow). This example
//! asks the engine about every host in the table like a real request and
//! counts the disagreements.
//!
//! `cargo run --release --example hostcheck -- <filter-directory>`

use adblock::lists::{FilterSet, ParseOptions};
use adblock::request::Request;
use adblock::Engine;
use adblock_jni::hosts;

/// The fast path does not look at page context, so the hardest case is when the request
/// is first party and `$third-party` rules therefore drop out.
/// The host itself is used as the source.
fn main() {
    let dir = std::env::args().nth(1).expect("usage: hostcheck <filter-directory>");

    let mut text = String::new();
    let mut paths: Vec<_> = std::fs::read_dir(&dir)
        .expect("could not read directory")
        .filter_map(|e| e.ok())
        .map(|e| e.path())
        .filter(|p| p.extension().map(|x| x == "txt").unwrap_or(false))
        .collect();
    paths.sort();
    for p in &paths {
        text.push_str(&std::fs::read_to_string(p).unwrap());
        text.push('\n');
    }

    let t0 = std::time::Instant::now();
    let table = hosts::build(&text);
    println!(
        "table: {} hosts, {:.0} KB, built in {:?}",
        table.len(),
        (table.len() * 8) as f64 / 1024.0,
        t0.elapsed()
    );

    // Re-extract the names used when building the table (the digest cannot be
    // reversed, so they are read again from the text).
    let mut names: Vec<&str> = Vec::new();
    for line in text.lines() {
        let s = line.trim();
        if let Some(rest) = s.strip_prefix("||") {
            if let Some(h) = rest.strip_suffix('^') {
                if !h.is_empty() && h.contains('.') && !s.contains('$') && !s.contains('#') {
                    names.push(h);
                }
            }
        }
    }
    names.sort_unstable();
    names.dedup();

    let mut set = FilterSet::new(true);
    set.add_filter_list(text.clone(), ParseOptions::default());
    let engine = Engine::new_with_filter_set(set);

    let types = ["script", "image", "xmlhttprequest", "sub_frame"];
    let mut checked = 0usize;
    let mut fastpath = 0usize;
    let mut disagree = 0usize;
    let mut examples: Vec<String> = Vec::new();

    for name in &names {
        if !hosts::contains(&table, name) {
            continue;
        }
        fastpath += 1;
        for ty in types {
            // First party: the page is on the same host. `$third-party`
            // rules drop out here, i.e. the engine's most permissive state.
            let url = format!("https://{name}/a");
            let source = format!("https://{name}/");
            let Ok(req) = Request::new(&url, &source, ty, "get") else {
                continue;
            };
            checked += 1;
            let r = engine.check_network_request(&req);
            let engine_blocks = r.should_block();
            if !engine_blocks {
                disagree += 1;
                if examples.len() < 15 {
                    examples.push(format!("{name} [{ty}]"));
                }
            }
        }
    }

    println!(
        "hosts blocked by the fast path = {fastpath}, requests checked = {checked}"
    );
    println!("disagreements (engine would allow) = {disagree}");
    if !examples.is_empty() {
        println!("examples:");
        for e in &examples {
            println!("  {e}");
        }
    }
    let pct = if checked == 0 {
        0.0
    } else {
        100.0 * disagree as f64 / checked as f64
    };
    println!("disagreement rate = {pct:.4}%");
}
