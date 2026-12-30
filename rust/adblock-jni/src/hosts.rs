//! Compact digest of pure host rules.
//!
//! About three quarters of the network rules in Orbit's lists have the form
//! `||ads.example.com^` -- no options, no `$domain=`, no path
//! pattern. These can be answered with a single lookup, without the full engine
//! at all.
//!
//! Via does exactly this (`assets/simple.txt` + `HashSet`), but there the list is
//! limited to 3,000 rules. Here the same structure is built from Orbit's own
//! lists: ~90,000 hosts as 64-bit digests in a sorted array, i.e. ~720 KB.
//! Reading it from disk and making it ready takes less than a tenth of the full
//! engine, so on a cold start blocking works even while the full engine is
//! still being set up.
//!
//! The Kotlin side keeps this array as is, as a `LongArray`, and does a binary
//! search -- no JNI boundary crossing per request.

/// FNV-1a 64. Must be exactly the same as `HostBlocklist.hash` on the Kotlin side;
/// it works on the lower-cased ASCII host name.
pub fn hash(host: &str) -> u64 {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    for b in host.as_bytes() {
        let b = if b.is_ascii_uppercase() { b + 32 } else { *b };
        h ^= b as u64;
        h = h.wrapping_mul(0x1000_0000_01b3);
    }
    h
}

/// If a line is a pure host rule of the form `||host^`, returns the host
/// name.
///
/// Deliberately narrow: if there is a `$` option, wildcard, path, scheme or a
/// character that does not belong in a host name such as an underscore, it returns `None` and
/// the rule is left to the full engine.
fn pure_host(line: &str) -> Option<&str> {
    let s = line.trim();
    let s = s.strip_prefix("||")?;
    let s = s.strip_suffix('^')?;
    if s.len() < 3 || s.contains('$') || s.contains('*') || s.contains('/') || s.contains('^') {
        return None;
    }
    // There must be at least one dot and labels must not be empty.
    let mut has_dot = false;
    let mut prev_dot = true; // a leading dot is invalid
    for c in s.chars() {
        match c {
            '.' => {
                if prev_dot {
                    return None;
                }
                has_dot = true;
                prev_dot = true;
            }
            'a'..='z' | 'A'..='Z' | '0'..='9' | '-' => prev_dot = false,
            _ => return None,
        }
    }
    if !has_dot || prev_dot {
        return None;
    }
    Some(s)
}

/// If the line carries a `$badfilter` option, returns the pattern part of the rule
/// it cancels (`||x.com^$badfilter` -> `||x.com^`).
fn badfilter_base(line: &str) -> Option<&str> {
    let s = line.trim();
    let at = s.rfind('$')?;
    let opts = &s[at + 1..];
    if !opts.split(',').any(|o| o.trim() == "badfilter") {
        return None;
    }
    Some(&s[..at])
}

/// Roughly extracts the host name part mentioned by an exception line (`@@...`).
/// The goal is not precision but to exclude *suspicious* hosts from the fast
/// path entirely.
fn exception_mentions(line: &str, out: &mut Vec<String>) {
    let s = line.trim();
    let Some(s) = s.strip_prefix("@@") else {
        return;
    };
    // Names inside `$domain=a.com|b.com` also count as mentioned.
    for part in s.split('$') {
        for token in part.split(['|', ',', '=', '/', '^', '*', '&', '?']) {
            let t = token.trim_start_matches("domain=").trim();
            if t.len() >= 3
                && t.contains('.')
                && t.chars()
                    .all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '-' || c == '~')
            {
                out.push(t.trim_start_matches('~').to_ascii_lowercase());
            }
        }
    }
}

/// Builds the fast-path table from the filter text.
///
/// The returned array consists of sorted, deduplicated 64-bit digests.
/// Every host named in an exception rule -- and every subdomain under that name --
/// is left out; this way the fast path never overrides an `@@`
/// rule.
pub fn build(rules: &str) -> Vec<u64> {
    let mut blocked: Vec<&str> = Vec::new();
    let mut excepted: Vec<String> = Vec::new();

    for line in rules.lines() {
        let t = line.as_bytes();
        if t.is_empty() {
            continue;
        }
        match t[0] {
            b'!' | b'[' | b'#' => continue,
            b'@' => exception_mentions(line, &mut excepted),
            _ => {
                // Cosmetic rules are not network rules.
                if line.contains('#') {
                    continue;
                }
                // `$badfilter` cancels the same rule in another list.
                // The host of the cancelled rule cannot enter the fast path;
                // otherwise we would block a request the engine allows.
                if let Some(base) = badfilter_base(line) {
                    if let Some(h) = pure_host(base) {
                        excepted.push(h.to_ascii_lowercase());
                    }
                    continue;
                }
                if let Some(h) = pure_host(line) {
                    blocked.push(h);
                }
            }
        }
    }

    excepted.sort();
    excepted.dedup();

    let is_excepted = |host: &str| -> bool {
        // Exclude if the name itself or one of its parent domains is mentioned.
        let lower = host.to_ascii_lowercase();
        let mut rest: &str = &lower;
        loop {
            if excepted.binary_search(&rest.to_string()).is_ok() {
                return true;
            }
            match rest.find('.') {
                Some(i) if rest[i + 1..].contains('.') => rest = &rest[i + 1..],
                _ => return false,
            }
        }
    };

    let mut out: Vec<u64> = blocked
        .into_iter()
        .filter(|h| !is_excepted(h))
        .map(hash)
        .collect();
    out.sort_unstable();
    out.dedup();
    out
}

/// Fast-path decision: is the host or one of its parent domains
/// in the table?
///
/// For verification and testing only; in production the same lookup is done on the
/// Kotlin side.
pub fn contains(table: &[u64], host: &str) -> bool {
    let lower = host.to_ascii_lowercase();
    let mut rest: &str = &lower;
    loop {
        if table.binary_search(&hash(rest)).is_ok() {
            return true;
        }
        match rest.find('.') {
            Some(i) if rest[i + 1..].contains('.') => rest = &rest[i + 1..],
            _ => return false,
        }
    }
}

/// Converts the table into a byte array that Kotlin can read directly as
/// `LittleEndian`.
pub fn to_bytes(table: &[u64]) -> Vec<u8> {
    let mut out = Vec::with_capacity(table.len() * 8);
    for v in table {
        out.extend_from_slice(&v.to_le_bytes());
    }
    out
}
