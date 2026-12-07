//! Shared by the integration tests: a small JSON reader and the value encodings of the
//! conformance suite (docs/CONFORMANCE.md). Written here so the tests need no dependencies.

#![allow(dead_code)]

use std::path::PathBuf;

pub mod evaluate;

/// The shared suite, `conformance/v1/` at the repository root.
pub fn suite_dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("..")
        .join("conformance")
        .join("v1")
}

// ------------------------------------------------------------------ JSON

#[derive(Clone, Debug, PartialEq)]
pub enum Json {
    Null,
    Bool(bool),
    /// The suite uses JSON numbers only for `format` and `sketch_version`, both whole.
    Number(i64),
    String(String),
    Array(Vec<Json>),
    /// Keys in file order.
    Object(Vec<(String, Json)>),
}

impl Json {
    pub fn parse(text: &str) -> Result<Json, String> {
        let mut parser = Parser {
            bytes: text.as_bytes(),
            pos: 0,
        };
        let value = parser.value()?;
        parser.skip_whitespace();
        if parser.pos != parser.bytes.len() {
            return Err(format!("unexpected text at byte {}", parser.pos));
        }
        Ok(value)
    }

    /// Writes the value on one line.
    pub fn write(&self, out: &mut String) {
        match self {
            Json::Null => out.push_str("null"),
            Json::Bool(b) => out.push_str(if *b { "true" } else { "false" }),
            Json::Number(n) => out.push_str(&n.to_string()),
            Json::String(s) => {
                out.push('"');
                for ch in s.chars() {
                    match ch {
                        '"' => out.push_str("\\\""),
                        '\\' => out.push_str("\\\\"),
                        '\u{0}'..='\u{1f}' => out.push_str(&format!("\\u{:04x}", ch as u32)),
                        _ => out.push(ch),
                    }
                }
                out.push('"');
            }
            Json::Array(items) => {
                out.push('[');
                for (j, item) in items.iter().enumerate() {
                    if j > 0 {
                        out.push(',');
                    }
                    item.write(out);
                }
                out.push(']');
            }
            Json::Object(entries) => {
                out.push('{');
                for (j, (key, value)) in entries.iter().enumerate() {
                    if j > 0 {
                        out.push(',');
                    }
                    Json::String(key.clone()).write(out);
                    out.push(':');
                    value.write(out);
                }
                out.push('}');
            }
        }
    }

    pub fn get(&self, key: &str) -> Option<&Json> {
        match self {
            Json::Object(entries) => entries.iter().find(|(k, _)| k == key).map(|(_, v)| v),
            _ => None,
        }
    }

    pub fn keys(&self) -> Vec<&str> {
        match self {
            Json::Object(entries) => entries.iter().map(|(k, _)| k.as_str()).collect(),
            _ => Vec::new(),
        }
    }

    pub fn as_str(&self) -> Option<&str> {
        match self {
            Json::String(s) => Some(s),
            _ => None,
        }
    }

    pub fn as_array(&self) -> Option<&[Json]> {
        match self {
            Json::Array(items) => Some(items),
            _ => None,
        }
    }
}

struct Parser<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl Parser<'_> {
    fn skip_whitespace(&mut self) {
        while matches!(self.bytes.get(self.pos), Some(b' ' | b'\n' | b'\r' | b'\t')) {
            self.pos += 1;
        }
    }

    fn expect(&mut self, literal: &str) -> Result<(), String> {
        if self.bytes[self.pos..].starts_with(literal.as_bytes()) {
            self.pos += literal.len();
            Ok(())
        } else {
            Err(format!("expected {literal:?} at byte {}", self.pos))
        }
    }

    fn value(&mut self) -> Result<Json, String> {
        self.skip_whitespace();
        match self.bytes.get(self.pos) {
            Some(b'{') => {
                self.pos += 1;
                let mut entries: Vec<(String, Json)> = Vec::new();
                self.skip_whitespace();
                if self.bytes.get(self.pos) == Some(&b'}') {
                    self.pos += 1;
                    return Ok(Json::Object(entries));
                }
                loop {
                    self.skip_whitespace();
                    let key = self.string()?;
                    if entries.iter().any(|(k, _)| *k == key) {
                        return Err(format!("duplicate key {key:?}"));
                    }
                    self.skip_whitespace();
                    self.expect(":")?;
                    entries.push((key, self.value()?));
                    self.skip_whitespace();
                    match self.bytes.get(self.pos) {
                        Some(b',') => self.pos += 1,
                        Some(b'}') => {
                            self.pos += 1;
                            return Ok(Json::Object(entries));
                        }
                        _ => return Err(format!("expected , or }} at byte {}", self.pos)),
                    }
                }
            }
            Some(b'[') => {
                self.pos += 1;
                let mut items = Vec::new();
                self.skip_whitespace();
                if self.bytes.get(self.pos) == Some(&b']') {
                    self.pos += 1;
                    return Ok(Json::Array(items));
                }
                loop {
                    items.push(self.value()?);
                    self.skip_whitespace();
                    match self.bytes.get(self.pos) {
                        Some(b',') => self.pos += 1,
                        Some(b']') => {
                            self.pos += 1;
                            return Ok(Json::Array(items));
                        }
                        _ => return Err(format!("expected , or ] at byte {}", self.pos)),
                    }
                }
            }
            Some(b'"') => Ok(Json::String(self.string()?)),
            Some(b't') => self.expect("true").map(|_| Json::Bool(true)),
            Some(b'f') => self.expect("false").map(|_| Json::Bool(false)),
            Some(b'n') => self.expect("null").map(|_| Json::Null),
            Some(b'-' | b'0'..=b'9') => {
                let start = self.pos;
                self.pos += 1;
                while matches!(self.bytes.get(self.pos), Some(b'0'..=b'9')) {
                    self.pos += 1;
                }
                let text = std::str::from_utf8(&self.bytes[start..self.pos]).unwrap();
                text.parse()
                    .map(Json::Number)
                    .map_err(|_| format!("bad number {text:?}"))
            }
            _ => Err(format!("unexpected input at byte {}", self.pos)),
        }
    }

    fn hex4(&mut self) -> Result<u32, String> {
        let digits = self
            .bytes
            .get(self.pos..self.pos + 4)
            .ok_or("short \\u escape")?;
        let text = std::str::from_utf8(digits).map_err(|_| "bad \\u escape")?;
        self.pos += 4;
        u32::from_str_radix(text, 16).map_err(|_| format!("bad \\u escape {text:?}"))
    }

    fn string(&mut self) -> Result<String, String> {
        self.expect("\"")?;
        let mut out: Vec<u8> = Vec::new();
        loop {
            let b = *self.bytes.get(self.pos).ok_or("unterminated string")?;
            self.pos += 1;
            match b {
                b'"' => return String::from_utf8(out).map_err(|_| "string is not UTF-8".into()),
                b'\\' => {
                    let escape = *self.bytes.get(self.pos).ok_or("unterminated escape")?;
                    self.pos += 1;
                    let ch = match escape {
                        b'"' => '"',
                        b'\\' => '\\',
                        b'/' => '/',
                        b'b' => '\u{8}',
                        b'f' => '\u{c}',
                        b'n' => '\n',
                        b'r' => '\r',
                        b't' => '\t',
                        b'u' => {
                            let mut code = self.hex4()?;
                            if (0xD800..0xDC00).contains(&code) {
                                self.expect("\\u")?;
                                let low = self.hex4()?;
                                if !(0xDC00..0xE000).contains(&low) {
                                    return Err("bad surrogate pair".into());
                                }
                                code = 0x10000 + ((code - 0xD800) << 10) + (low - 0xDC00);
                            }
                            char::from_u32(code).ok_or("bad \\u escape")?
                        }
                        _ => return Err(format!("bad escape at byte {}", self.pos)),
                    };
                    out.extend_from_slice(ch.encode_utf8(&mut [0; 4]).as_bytes());
                }
                0..=0x1F => return Err("control character in string".into()),
                _ => out.push(b),
            }
        }
    }
}

// ------------------------------------------------------------------ value encodings

/// A double in the spelling of Java's `Double.toHexString`, the suite's form for doubles.
pub fn format_double(d: f64) -> String {
    if d.is_nan() {
        return "NaN".into();
    }
    if d.is_infinite() {
        return if d > 0.0 {
            "Infinity".into()
        } else {
            "-Infinity".into()
        };
    }
    let bits = d.to_bits();
    let sign = if bits >> 63 == 1 { "-" } else { "" };
    let exponent = ((bits >> 52) & 0x7FF) as i64;
    let fraction = bits & 0x000F_FFFF_FFFF_FFFF;
    let mut hex = format!("{fraction:013x}");
    while hex.len() > 1 && hex.ends_with('0') {
        hex.pop();
    }
    if exponent == 0 {
        let power = if fraction == 0 { "0" } else { "-1022" };
        format!("{sign}0x0.{hex}p{power}")
    } else {
        format!("{sign}0x1.{hex}p{}", exponent - 1023)
    }
}

/// Parses a double in the suite's spelling and insists on the canonical form.
pub fn parse_double(text: &str) -> Result<f64, String> {
    match text {
        "NaN" => return Ok(f64::NAN),
        "Infinity" => return Ok(f64::INFINITY),
        "-Infinity" => return Ok(f64::NEG_INFINITY),
        _ => {}
    }
    let bad = || format!("not a canonical hex float: {text}");
    let (negative, rest) = match text.strip_prefix('-') {
        Some(rest) => (true, rest),
        None => (false, text),
    };
    let rest = rest.strip_prefix("0x").ok_or_else(bad)?;
    let (mantissa, power) = rest.split_once('p').ok_or_else(bad)?;
    let (lead, hex) = mantissa.split_once('.').ok_or_else(bad)?;
    if hex.is_empty() || hex.len() > 13 {
        return Err(bad());
    }
    let fraction =
        u64::from_str_radix(hex, 16).map_err(|_| bad())? << (4 * (13 - hex.len() as u32));
    let power: i64 = power.parse().map_err(|_| bad())?;
    let exponent: u64 = match lead {
        "1" if (-1022..=1023).contains(&power) => (power + 1023) as u64,
        "0" => 0,
        _ => return Err(bad()),
    };
    let d = f64::from_bits((negative as u64) << 63 | exponent << 52 | fraction);
    if format_double(d) != text {
        return Err(bad());
    }
    Ok(d)
}

/// Parses sketch bytes written as lowercase hex pairs separated by single spaces.
pub fn parse_bytes(hex: &str) -> Result<Vec<u8>, String> {
    hex.split(' ')
        .map(|pair| {
            let lowercase = pair.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'));
            if pair.len() != 2 || !lowercase {
                return Err(format!("not lowercase spaced hex: {hex}"));
            }
            u8::from_str_radix(pair, 16).map_err(|e| e.to_string())
        })
        .collect()
}

pub fn format_bytes(bytes: &[u8]) -> String {
    bytes
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect::<Vec<_>>()
        .join(" ")
}

/// Whether the text is a decimal integer with no leading zeros and, when `signed`, an optional
/// minus sign that is never on zero.
pub fn is_canonical_integer(text: &str, signed: bool) -> bool {
    let digits = if signed {
        text.strip_prefix('-').unwrap_or(text)
    } else {
        text
    };
    let negative = digits.len() != text.len();
    !digits.is_empty()
        && digits.bytes().all(|b| b.is_ascii_digit())
        && (digits == "0" || !digits.starts_with('0'))
        && !(negative && digits == "0")
}

// ------------------------------------------------------------------ random numbers

/// xorshift64*: a tiny deterministic generator, so randomized tests repeat exactly.
pub struct Random(u64);

impl Random {
    pub fn new(seed: u64) -> Random {
        Random(seed.wrapping_mul(0x9E37_79B9_7F4A_7C15) | 1)
    }

    pub fn next(&mut self) -> u64 {
        self.0 ^= self.0 >> 12;
        self.0 ^= self.0 << 25;
        self.0 ^= self.0 >> 27;
        self.0.wrapping_mul(0x2545_F491_4F6C_DD1D)
    }

    /// A whole number from 0 up to, but not including, `bound`.
    pub fn below(&mut self, bound: u64) -> u64 {
        self.next() % bound
    }
}

// ------------------------------------------------------------------ malformed input

/// Every sketch written as hex bytes anywhere in the shared suite, valid or not.
pub fn suite_sketches() -> Vec<Vec<u8>> {
    fn collect(value: &Json, out: &mut Vec<Vec<u8>>) {
        match value {
            Json::String(s) => out.extend(parse_bytes(s).ok()),
            Json::Array(items) => items.iter().for_each(|item| collect(item, out)),
            Json::Object(entries) => entries.iter().for_each(|(_, v)| collect(v, out)),
            _ => {}
        }
    }
    let mut out = Vec::new();
    let mut files: Vec<_> = std::fs::read_dir(suite_dir())
        .unwrap()
        .map(|entry| entry.unwrap().path())
        .collect();
    files.sort();
    for file in files
        .iter()
        .filter(|path| path.extension().is_some_and(|ext| ext == "json"))
    {
        collect(
            &Json::parse(&std::fs::read_to_string(file).unwrap()).unwrap(),
            &mut out,
        );
    }
    out
}

/// Damages sketch bytes in one to three random ways: flipped bits, replaced, inserted or removed
/// bytes, a cut-off end, or bytes spliced in from another sketch.
pub fn mutate(random: &mut Random, bytes: &[u8], other: &[u8]) -> Vec<u8> {
    const INTERESTING: [u8; 12] = [
        0x00, 0x01, 0x02, 0x10, 0x38, 0x39, 0x3f, 0x40, 0x7f, 0x80, 0xfe, 0xff,
    ];
    let mut out = bytes.to_vec();
    for _ in 0..1 + random.below(3) {
        let at = |random: &mut Random, len: usize| random.below(len.max(1) as u64) as usize;
        match random.below(7) {
            0 if !out.is_empty() => {
                let i = at(random, out.len());
                out[i] ^= 1 << random.below(8);
            }
            1 if !out.is_empty() => {
                let i = at(random, out.len());
                out[i] = random.next() as u8;
            }
            2 if !out.is_empty() => {
                let i = at(random, out.len());
                out[i] = INTERESTING[random.below(INTERESTING.len() as u64) as usize];
            }
            3 => {
                let i = at(random, out.len() + 1);
                out.insert(i, random.next() as u8);
            }
            4 if !out.is_empty() => {
                let i = at(random, out.len());
                out.remove(i);
            }
            5 => {
                let i = at(random, out.len() + 1);
                out.truncate(i);
            }
            _ => {
                let i = at(random, out.len() + 1);
                let j = at(random, other.len() + 1);
                out.truncate(i);
                out.extend_from_slice(&other[j..]);
            }
        }
    }
    out
}
