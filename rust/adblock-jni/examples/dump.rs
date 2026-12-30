//! Development helper: verifies the engine's cosmetic/network output and the scriptlet
//! injection of the Brave resource bundle (`resources.json`).
//! Run with `cargo run --example dump -- <resources.json>`.

use adblock::lists::{FilterSet, ParseOptions};
use adblock::request::Request;
use adblock::resources::Resource;
use adblock::Engine;

fn main() {
    let rules = "||ads.example.com^$third-party\n\
                 ||tracker.net^\n\
                 /banner/*.gif\n\
                 example.com##.banner-ad\n\
                 example.com##div:has-text(Reklam)\n\
                 example.com##.wrap:upward(2)\n\
                 example.com##.sticky:style(position:static !important)\n\
                 example.com##+js(set-constant, adsShown, true)\n\
                 ##.generic-ad\n\
                 ###generic-id\n\
                 example.com#@#.banner-ad\n";

    let mut set = FilterSet::new(true);
    set.add_filter_list(rules.to_string(), ParseOptions::default());
    let mut engine = Engine::new_with_filter_set(set);

    if let Some(path) = std::env::args().nth(1) {
        let text = std::fs::read_to_string(&path).expect("could not read resources.json");
        let resources: Vec<Resource> = serde_json::from_str(&text).expect("JSON schema mismatch");
        println!("resource count = {}", resources.len());
        engine.use_resources(resources);
    }

    let res = engine.url_cosmetic_resources("https://example.com/page");
    println!("hide_selectors = {:?}", res.hide_selectors);
    println!(
        "procedural     = {}",
        serde_json::to_string(&res.procedural_actions).unwrap()
    );
    println!(
        "injected_script= {} bayt | {}",
        res.injected_script.len(),
        res.injected_script.chars().take(90).collect::<String>()
    );

    let generic = engine.hidden_class_id_selectors(
        &["generic-ad".to_string()],
        &["generic-id".to_string()],
        &Default::default(),
    );
    println!("class/id       = {:?}\n", generic);

    for (url, src, ty) in [
        ("https://ads.example.com/a.js", "https://publisher.org/", "script"),
        ("https://ads.example.com/a.js", "https://ads.example.com/", "script"),
        ("https://tracker.net/px.gif", "https://publisher.org/", "image"),
        ("https://cdn.example.com/banner/top.gif", "https://example.com/", "image"),
        ("https://example.com/app.js", "https://example.com/", "script"),
    ] {
        let req = Request::new(url, src, ty, "get").unwrap();
        let r = engine.check_network_request(&req);
        println!("{:<45} matched={}", url, r.filter.is_some());
    }
}
