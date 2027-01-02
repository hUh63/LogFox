//! Single-pass ASCII case-folded multi-keyword scanner for APK dex bytecode.
//!
//! `ApkScanTool` used to run ~48 independent Boyer-Moore-Horspool scans over every dex entry
//! (up to 24 MiB), i.e. ~1.1 GiB of memory traffic per APK. All keywords are lowercase ASCII,
//! so a single Aho-Corasick automaton over the ASCII-folded byte stream finds every keyword in
//! one linear pass with a dense `[u32; 256]` transition table whose uppercase slots alias their
//! lowercase targets (no per-byte case-fold branch, no failure-link walks during scanning).
//!
//! Semantics match the Kotlin implementation exactly: each byte in `0x41..=0x5A` is folded by
//! `+ 32`, all other bytes (including `>= 0x80`) are compared unchanged, and a keyword matches
//! if its needle occurs as a contiguous subsequence anywhere in the folded stream.

const ALPHABET: usize = 256;

#[derive(Clone)]
struct Node {
    // 47 keywords produce a few hundred states, so u16 indices halve the per-state footprint
    // (544 B vs 1064 B) and roughly double the cache-line hit rate in the scanning loop.
    next: [u16; ALPHABET],
    fail: u16,
    outputs: Vec<u32>,
}

impl Node {
    fn new() -> Self {
        Self {
            next: [0; ALPHABET],
            fail: 0,
            outputs: Vec::new(),
        }
    }
}

/// Compiled automaton for a fixed keyword list.
pub struct KeywordMatcher {
    nodes: Vec<Node>,
    keyword_count: usize,
}

impl KeywordMatcher {
    /// Builds the matcher. Returns `None` when a keyword is empty or contains a non-ASCII byte
    /// (callers keep all keywords lowercase ASCII, so this is a defensive guard).
    pub fn new(keywords: &[String]) -> Option<Self> {
        let mut nodes = vec![Node::new()];

        for (index, keyword) in keywords.iter().enumerate() {
            let bytes = keyword.as_bytes();

            if bytes.is_empty() || bytes.iter().any(|byte| !byte.is_ascii()) {
                return None;
            }

            let mut state = 0usize;

            for &byte in bytes {
                let lower = byte.to_ascii_lowercase() as usize;
                let next = nodes[state].next[lower] as usize;

                if next == 0 {
                    // u16 state indices keep the dense transition table compact; a keyword set
                    // that needs more states simply falls back to the Kotlin BMH path.
                    if nodes.len() >= u16::MAX as usize {
                        return None;
                    }
                    let fresh = nodes.len() as u16;
                    nodes[state].next[lower] = fresh;
                    nodes.push(Node::new());
                    state = fresh as usize;
                } else {
                    state = next;
                }
            }

            nodes[state].outputs.push(index as u32);
        }

        // Complete the goto table with failure transitions in BFS order. Propagating outputs
        // from the fail state makes the scan loop a single table lookup per byte, with no
        // failure-chain traversal and no output collection on failure.
        let mut queue = Vec::<u16>::with_capacity(nodes.len());

        for byte in 0..ALPHABET {
            let child = nodes[0].next[byte] as usize;

            if child != 0 {
                nodes[child].fail = 0;
                queue.push(child as u16);
            }
        }

        let mut head = 0usize;

        while head < queue.len() {
            let current = queue[head] as usize;
            head += 1;

            let fail = nodes[current].fail as usize;

            for byte in 0..ALPHABET {
                let child = nodes[current].next[byte] as usize;

                if child != 0 {
                    nodes[child].fail = nodes[fail].next[byte];

                    let inherited = nodes[nodes[child].fail as usize].outputs.clone();

                    if !inherited.is_empty() {
                        nodes[child].outputs.extend(inherited);
                    }

                    queue.push(child as u16);
                } else {
                    nodes[current].next[byte] = nodes[fail].next[byte];
                }
            }
        }

        // Duplicate every lowercase transition into its uppercase slot. The scan loop then needs
        // no per-byte case fold branch at all: one bounds-free array lookup per input byte.
        for node in &mut nodes {
            for byte in b'A'..=b'Z' {
                let lower = (byte + 32) as usize;
                node.next[byte as usize] = node.next[lower];
            }
        }

        Some(Self {
            nodes,
            keyword_count: keywords.len(),
        })
    }

    /// Returns the sorted indices of all keywords found in `bytes`.
    pub fn scan(&self, bytes: &[u8]) -> Vec<u32> {
        self.scan_with_limit(bytes, self.keyword_count)
    }

    /// Same as [`Self::scan`], stopping early once `max_hits` distinct keywords have matched.
    pub fn scan_with_limit(&self, bytes: &[u8], max_hits: usize) -> Vec<u32> {
        if max_hits == 0 || self.keyword_count == 0 || bytes.is_empty() {
            return Vec::new();
        }

        let mut found = vec![false; self.keyword_count];
        let mut found_count = 0usize;
        let mut state = 0usize;

        for &raw in bytes {
            state = self.nodes[state].next[raw as usize] as usize;

            for &index in &self.nodes[state].outputs {
                let slot = index as usize;

                if !found[slot] {
                    found[slot] = true;
                    found_count += 1;

                    if found_count >= max_hits {
                        return found
                            .iter()
                            .enumerate()
                            .filter_map(|(index, hit)| hit.then_some(index as u32))
                            .collect();
                    }
                }
            }
        }

        found
            .iter()
            .enumerate()
            .filter_map(|(index, hit)| hit.then_some(index as u32))
            .collect()
    }
}

/// Reference Kotlin semantics (`containsAsciiFold`) used by the correctness tests.
#[cfg(test)]
fn contains_ascii_fold(haystack: &[u8], needle: &[u8]) -> bool {
    if needle.is_empty() {
        return true;
    }

    if haystack.len() < needle.len() {
        return false;
    }

    haystack.windows(needle.len()).any(|window| {
        window.iter().zip(needle.iter()).all(|(&h, &n)| {
            let folded = if h.is_ascii_uppercase() { h + 32 } else { h };
            folded == n
        })
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Instant;

    fn keywords() -> Vec<String> {
        vec![
            "frida".to_string(),
            "xposed".to_string(),
            "magisk".to_string(),
            "superuser".to_string(),
            "/system/xbin/su".to_string(),
            "ro.debuggable".to_string(),
            "ro.secure".to_string(),
            "isrooted".to_string(),
            "rootbeer".to_string(),
            "aes/".to_string(),
            "rsa/".to_string(),
            "desede".to_string(),
            "cipher.getinstance".to_string(),
            "messagedigest".to_string(),
            "hmacsha".to_string(),
            "sha-256".to_string(),
            "ecdsa".to_string(),
            "keystore".to_string(),
            "trustmanager".to_string(),
            "hostnameverifier".to_string(),
            "okhttp".to_string(),
            "http_proxy".to_string(),
            "x-forwarded-for".to_string(),
            "sslcontext".to_string(),
            "certificatepinner".to_string(),
            "dexclassloader".to_string(),
            "inmemorydexclassloader".to_string(),
            "dalvik.system.pathclassloader".to_string(),
            "loadedapk".to_string(),
            "java.lang.reflect.method".to_string(),
            "firebase".to_string(),
            "umeng".to_string(),
            "appsflyer".to_string(),
            "bugly".to_string(),
            "talkingdata".to_string(),
            "sensorsdata".to_string(),
            "getui".to_string(),
            "jpush".to_string(),
            "vpnservice".to_string(),
            "packetdroid".to_string(),
            "zdtun".to_string(),
            "socks5".to_string(),
            "httpproxy".to_string(),
            "overlapping".to_string(),
            "overlap".to_string(),
            "lap".to_string(),
            "a".to_string(),
        ]
    }

    #[test]
    fn matches_kotlin_semantics_on_mixed_case_and_high_bytes() {
        let words = keywords();
        let matcher = KeywordMatcher::new(&words).expect("keywords compile");

        // Deterministic xorshift stream of ASCII + high bytes, plus injected uppercase and
        // literal keywords so both dense matches and near-misses are exercised.
        let mut bytes = Vec::with_capacity(64 * 1024);
        let mut seed = 0x9e37_79b9_7f4a_7c15u64;

        for _ in 0..64 * 1024 {
            seed ^= seed << 13;
            seed ^= seed >> 7;
            seed ^= seed << 17;
            bytes.push((seed % 256) as u8);
        }

        for word in &words {
            let upper = word.to_ascii_uppercase();
            bytes.extend_from_slice(upper.as_bytes());
            bytes.push(0xff);
        }

        let expected: Vec<u32> = words
            .iter()
            .enumerate()
            .filter_map(|(index, word)| {
                contains_ascii_fold(&bytes, word.as_bytes()).then_some(index as u32)
            })
            .collect();

        assert_eq!(matcher.scan(&bytes), expected);
        assert_eq!(matcher.scan_with_limit(&bytes, 5).len(), 5);
        assert_eq!(matcher.scan_with_limit(&bytes, 0), Vec::<u32>::new());
    }

    #[test]
    fn detects_prefix_suffix_and_boundary_matches() {
        let words = vec![
            "overlapping".to_string(),
            "overlap".to_string(),
            "lap".to_string(),
            "cipher.getinstance".to_string(),
        ];
        let matcher = KeywordMatcher::new(&words).unwrap();

        assert_eq!(matcher.scan(b"OVERLAPPING"), vec![0, 1, 2]);
        assert_eq!(matcher.scan(b"\xff\x80CiPhEr.GeTiNsTaNcE\xfe"), vec![3]);
        assert_eq!(matcher.scan(b"overlap"), vec![1, 2]);
        assert_eq!(matcher.scan_with_limit(b"OVERLAPPING", 2).len(), 2);
    }

    #[test]
    fn rejects_non_ascii_and_empty_keywords() {
        assert!(KeywordMatcher::new(&["".to_string()]).is_none());
        assert!(KeywordMatcher::new(&["密码".to_string()]).is_none());
    }

    /// Measures the gain of the single-pass automaton against the previous per-keyword BMH
    /// loop on a 24 MiB dex-sized buffer. Run with `cargo test --release -- --ignored --nocapture`.
    #[test]
    #[ignore]
    fn bench_apk_keyword_scan() {
        let words = keywords();
        let matcher = KeywordMatcher::new(&words).unwrap();
        let mut bytes = vec![0x31u8; 24 * 1024 * 1024];

        for (index, word) in words.iter().enumerate() {
            let offset = index * 400_000 + 100_000;
            bytes[offset..offset + word.len()].copy_from_slice(word.to_ascii_uppercase().as_bytes());
        }

        // Old Kotlin approach: one BMH scan per keyword over the whole buffer.
        let bmh_start = Instant::now();
        let mut bmh_hits = Vec::new();

        for (index, word) in words.iter().enumerate() {
            let needle = word.as_bytes();
            let m = needle.len();
            let mut bad_char = [m; 256];

            for i in 0..m - 1 {
                bad_char[needle[i] as usize] = m - 1 - i;
            }

            let mut pos = m - 1;

            while pos < bytes.len() {
                let mut j = m as isize - 1;
                let mut probe = pos as isize;

                while j >= 0 {
                    let folded = bytes[probe as usize].to_ascii_lowercase();
                    if folded != needle[j as usize] {
                        break;
                    }
                    j -= 1;
                    probe -= 1;
                }

                if j < 0 {
                    bmh_hits.push(index as u32);
                    break;
                }

                pos += bad_char[bytes[pos].to_ascii_lowercase() as usize];
            }
        }

        let bmh_elapsed = bmh_start.elapsed();

        let ac_start = Instant::now();
        let ac_hits = matcher.scan(&bytes);
        let ac_elapsed = ac_start.elapsed();

        assert_eq!(bmh_hits, ac_hits);
        println!(
            "BENCH apk_keywords bytes={} keywords={} bmh={:?} ac={:?} speedup={:.1}x",
            bytes.len(),
            words.len(),
            bmh_elapsed,
            ac_elapsed,
            bmh_elapsed.as_secs_f64() / ac_elapsed.as_secs_f64().max(1e-9)
        );
    }
}
