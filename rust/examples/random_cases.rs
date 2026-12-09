//! Writes randomly generated conformance cases, with the results this crate computes for them,
//! so that the Java reference can check Rust against itself on inputs nobody wrote by hand.
//!
//! ```text
//! cargo run --release --example random_cases -- <output directory> [seed] [rounds]
//! mvn -pl java test -Dtest=ConformanceTest -Dconformance.extraDir=<output directory>
//! ```
//!
//! The files use the format of docs/CONFORMANCE.md, so the reference's own runner reads them.
//! Each round adds cases of every kind below; the default is 2,000 rounds.

#[path = "../tests/common/mod.rs"]
mod common;

use common::evaluate::evaluate;
use common::{format_bytes, format_double, mutate, Json, Random};
use eulersketch::{fdlibm, EulerSketch};

fn text(value: impl Into<String>) -> Json {
    Json::String(value.into())
}

fn double(d: f64) -> Json {
    text(format_double(d))
}

/// A scaling factor: usually on the ladder, sometimes any other.
fn random_factor(random: &mut Random) -> u32 {
    match random.below(8) {
        0 => 1 + random.below(32_768) as u32,
        1 => [3, 5, 6, 10, 12, 24, 48, 100, 1000, 32_767][random.below(10) as usize],
        _ => 1 << random.below(16),
    }
}

/// A value to add: spread over every part of the double range that the mapping treats
/// specially, with most of the weight on ordinary values.
fn random_value(random: &mut Random, m: u32) -> f64 {
    let s = m as f64 * 3.125;
    let unit = (random.next() >> 11) as f64 / (1u64 << 53) as f64; // 0 to 1
    let sign = if random.below(4) == 0 { -1.0 } else { 1.0 };
    match random.below(16) {
        0 => 0.0 * sign,
        1 => f64::from_bits(random.next()), // any double at all, NaN and infinities included
        2 => sign * random.below(1000) as f64,
        3 => sign * random.below(100_000) as f64 / 100.0,
        4 | 5 => {
            // Within a few steps of a bucket boundary, where a last-bit difference would show.
            let lo = (fdlibm::log(f64::MIN_POSITIVE) * s).floor();
            let hi = (fdlibm::log(f64::MAX) * s).floor();
            let index = if random.below(2) == 0 {
                (lo + unit * (hi - lo)).floor()
            } else {
                (unit * 400.0 - 200.0).floor()
            };
            let edge = fdlibm::exp(index / s);
            let nudge = random.below(7) as i64 - 3;
            sign * f64::from_bits((edge.to_bits() as i64 + nudge) as u64)
        }
        6 => sign * f64::from_bits(random.below(1 << 53)), // subnormals and the zero threshold
        7 => sign * f64::from_bits(0x0010_0000_0000_0000 + random.below(1 << 50)),
        8 => sign * f64::from_bits(0x7FEF_FFFF_FFFF_FFFF - random.below(1 << 50)),
        9 => sign * fdlibm::exp(unit * 1400.0 - 700.0), // the whole range, evenly in the log
        _ => sign * fdlibm::exp(unit * 7.0),            // three orders of magnitude
    }
}

/// A sketch of random values, and the `values` array that builds it.
fn random_sketch(random: &mut Random, m: u32) -> (EulerSketch, Json) {
    let mut sketch = EulerSketch::new(m).unwrap();
    let mut values = Vec::new();
    let count = match random.below(6) {
        0 => random.below(3),
        1 => random.below(400),
        _ => random.below(40),
    };
    for _ in 0..count {
        let value = random_value(random, m);
        if random.below(5) == 0 {
            // Large repeat counts reach the wide block widths; the totals stay far below 2^63.
            let times = 1 + (random.next() >> (12 + random.below(52)));
            if sketch.add_n(value, times).is_err() {
                continue; // the bucket is full: leave this repeat out
            }
            values.push(Json::Object(vec![
                ("value".into(), double(value)),
                ("times".into(), text(times.to_string())),
            ]));
        } else {
            sketch.add(value).unwrap();
            values.push(double(value));
        }
    }
    (sketch, Json::Array(values))
}

fn hex(sketch: &EulerSketch) -> Json {
    text(format_bytes(&sketch.encode()))
}

/// A decimal integer of up to `max_digits` digits, sometimes negative.
fn random_digits(random: &mut Random, max_digits: u64) -> String {
    let length = 1 + random.below(max_digits);
    let mut out = String::new();
    if random.below(3) == 0 {
        out.push('-');
    }
    out.push((b'1' + random.below(9) as u8) as char);
    for _ in 1..length {
        out.push((b'0' + random.below(10) as u8) as char);
    }
    out
}

struct Suite {
    files: Vec<(&'static str, Vec<Json>)>,
}

impl Suite {
    /// Adds a case to a file, filling in the expectation this crate computes.
    fn add(&mut self, file: &'static str, op: &str, inputs: Vec<(&str, Json)>) {
        let position = match self.files.iter().position(|(name, _)| *name == file) {
            Some(position) => position,
            None => {
                self.files.push((file, Vec::new()));
                self.files.len() - 1
            }
        };
        let cases = &mut self.files[position].1;
        let mut entries = vec![
            (
                "id".to_string(),
                text(format!("{file}/random-{}", cases.len())),
            ),
            ("op".to_string(), text(op)),
            ("note".to_string(), text("randomly generated")),
        ];
        entries.extend(
            inputs
                .into_iter()
                .map(|(key, value)| (key.to_string(), value)),
        );
        let expect = evaluate(&Json::Object(entries.clone()))
            .unwrap_or_else(|e| panic!("{file} {op} {entries:?}: {e}"));
        entries.push(("expect".to_string(), expect));
        cases.push(Json::Object(entries));
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let usage = "usage: random_cases <output directory> [seed] [rounds]";
    let directory = std::path::PathBuf::from(args.get(1).expect(usage));
    let seed: u64 = args.get(2).map_or(1, |s| s.parse().expect(usage));
    let rounds: u64 = args.get(3).map_or(2_000, |s| s.parse().expect(usage));
    let mut random = Random::new(seed);
    let mut suite = Suite { files: Vec::new() };

    for _ in 0..rounds {
        // build: values in, bytes out.
        let m = random_factor(&mut random);
        let (sketch, values) = random_sketch(&mut random, m);
        suite.add(
            "build",
            "build",
            vec![("m", text(m.to_string())), ("values", values)],
        );

        // query: the same sketch, at the ends, the middle and anywhere.
        let mut quantiles = vec![double(0.0), double(0.5), double(1.0)];
        for _ in 0..5 {
            quantiles.push(double((random.next() >> 11) as f64 / (1u64 << 53) as f64));
        }
        if random.below(20) == 0 {
            quantiles = vec![double(f64::from_bits(random.next()))]; // usually not a valid q
        }
        suite.add(
            "query",
            "query",
            vec![
                ("sketch", hex(&sketch)),
                ("quantiles", Json::Array(quantiles)),
            ],
        );
        suite.add("text", "to_text", vec![("sketch", hex(&sketch))]);
        suite.add("level", "level_of", vec![("sketch", hex(&sketch))]);

        // merge: usually factors that divide, so most merges fold.
        let other_m = match random.below(8) {
            0 => random_factor(&mut random),
            1 => m,
            _ => {
                let k = 1 << random.below(5);
                if random.below(2) == 0 && m % k == 0 {
                    m / k
                } else {
                    (m * k).min(32_768)
                }
            }
        };
        let (other, _) = random_sketch(&mut random, other_m);
        suite.add(
            "merge",
            "merge",
            vec![("a", hex(&sketch)), ("b", hex(&other))],
        );

        // Bounds, sums and the two-sample tests on the same sketches.
        let mut probes = vec![
            double(f64::NEG_INFINITY),
            double(0.0),
            double(f64::INFINITY),
        ];
        let mut ranges = Vec::new();
        for _ in 0..4 {
            let x = random_value(&mut random, m);
            let y = random_value(&mut random, m);
            probes.push(double(x));
            let (low, high) = if x <= y || random.below(20) == 0 {
                (x, y)
            } else {
                (y, x)
            };
            ranges.push(Json::Object(vec![
                ("low".into(), double(low)),
                ("high".into(), double(high)),
            ]));
        }
        suite.add(
            "bounds",
            "rank_bounds",
            vec![("sketch", hex(&sketch)), ("values", Json::Array(probes))],
        );
        suite.add(
            "bounds",
            "count_between_bounds",
            vec![("sketch", hex(&sketch)), ("ranges", Json::Array(ranges))],
        );
        let mut quantiles = vec![double(0.0), double(0.5), double(1.0)];
        for _ in 0..3 {
            quantiles.push(double((random.next() >> 11) as f64 / (1u64 << 53) as f64));
        }
        suite.add(
            "bounds",
            "quantile_with_bounds",
            vec![
                ("sketch", hex(&sketch)),
                ("quantiles", Json::Array(quantiles)),
            ],
        );
        for op in ["sum", "mean", "sum_with_bounds", "mean_with_bounds"] {
            suite.add("sum", op, vec![("sketch", hex(&sketch))]);
        }
        suite.add(
            "tests",
            "mann_whitney",
            vec![("a", hex(&sketch)), ("b", hex(&other))],
        );
        suite.add(
            "tests",
            "threshold_test",
            vec![
                ("a", hex(&sketch)),
                ("b", hex(&other)),
                ("threshold", double(random_value(&mut random, m))),
            ],
        );
        // subtract: usually what a merge put in, sometimes an unrelated sketch.
        let mut merged = sketch.clone();
        if random.below(8) != 0 && merged.merge(&other).is_ok() {
            let part = if random.below(2) == 0 {
                &other
            } else {
                &sketch
            };
            suite.add(
                "subtract",
                "subtract",
                vec![("a", hex(&merged)), ("b", hex(part))],
            );
        } else {
            suite.add(
                "subtract",
                "subtract",
                vec![("a", hex(&sketch)), ("b", hex(&other))],
            );
        }

        // decode: damaged bytes, which both readers must accept or refuse alike. These go in
        // accept.json because that file's inputs need not be canonical.
        let damaged = mutate(&mut random, &sketch.encode(), &other.encode());
        if !damaged.is_empty() {
            suite.add(
                "accept",
                "decode",
                vec![("sketch", text(format_bytes(&damaged)))],
            );
        }
        let padded = sketch.to_text().replace('A', " A").replace('Q', "Q\n");
        suite.add("text", "from_text", vec![("text", text(padded))]);

        // The accuracy conversions, near the levels' own accuracies and anywhere.
        let accuracy = match random.below(3) {
            0 => f64::from_bits(random.next()),
            1 => fdlibm::exp(-((random.next() >> 11) as f64 / (1u64 << 53) as f64) * 13.0),
            _ => {
                let own = EulerSketch::new(random_factor(&mut random))
                    .unwrap()
                    .relative_accuracy();
                f64::from_bits((own.to_bits() as i64 + random.below(5) as i64 - 2) as u64)
            }
        };
        suite.add("accuracy", "choose_m", vec![("accuracy", double(accuracy))]);
        suite.add(
            "level",
            "choose_level",
            vec![("accuracy", double(accuracy))],
        );

        // Numeric conversion: whole numbers, and decimals short and long with any scale.
        let integer = (random.next() as i64) >> random.below(64);
        suite.add(
            "convert",
            "convert_integer",
            vec![("integer", text(integer.to_string()))],
        );
        for max_digits in [18, 38, 400] {
            let unscaled = random_digits(&mut random, max_digits);
            let digits = unscaled.trim_start_matches('-').len() as i64;
            // Mostly scales that leave the value inside the double range.
            let scale = match random.below(10) {
                0 => random.next() as i32 as i64,
                1 => digits + 300 + random.below(40) as i64,
                2 => digits - 300 - random.below(20) as i64,
                3 => random.below(23) as i64,
                _ => digits + random.below(640) as i64 - 320,
            };
            suite.add(
                "convert",
                "convert_decimal",
                vec![
                    ("unscaled", text(unscaled)),
                    ("scale", text(scale.to_string())),
                ],
            );
        }

        // Raw log and exp: every finite argument a sketch could ever pass.
        for _ in 0..20 {
            let x = match random.below(4) {
                0 => f64::from_bits(1 + random.below(0x7FEF_FFFF_FFFF_FFFF)),
                1 => f64::from_bits(0x3FF0_0000_0000_0000 + random.below(1 << 40)),
                2 => f64::from_bits(0x3FF0_0000_0000_0000 - random.below(1 << 40)),
                _ => random_value(&mut random, m).abs(),
            };
            if x.is_finite() && x > 0.0 {
                suite.add("math", "log", vec![("x", double(x))]);
            }
            let unit = (random.next() >> 11) as f64 / (1u64 << 53) as f64;
            let x = match random.below(4) {
                0 => unit * 1454.0 - 745.0,
                1 => (unit - 0.5) * 2.0,
                2 => f64::from_bits(random.next() & 0xBFFF_FFFF_FFFF_FFFF), // tiny arguments
                _ => (random.below(140_000) as f64 - 70_000.0) / (m as f64 * 3.125),
            };
            if x.is_finite() && fdlibm::exp(x).is_finite() {
                suite.add("math", "exp", vec![("x", double(x))]);
            }
            // erfc: every argument a p-value could pass, which is never negative.
            let x = match random.below(4) {
                0 => unit * 28.5,
                1 => unit * 1.3,
                2 => f64::from_bits(random.below(0x7FEF_FFFF_FFFF_FFFF)),
                _ => (unit * 40.0).sqrt(),
            };
            suite.add("math", "erfc", vec![("x", double(x))]);
        }
    }

    std::fs::create_dir_all(&directory).expect("cannot create the output directory");
    let mut total = 0;
    for (file, cases) in &suite.files {
        total += cases.len();
        let mut out = String::from(
            "{\"suite\":\"eulersketch-conformance\",\"format\":3,\"sketch_version\":1,\"cases\":[\n",
        );
        for (j, case) in cases.iter().enumerate() {
            if j > 0 {
                out.push_str(",\n");
            }
            case.write(&mut out);
        }
        out.push_str("\n]}\n");
        std::fs::write(directory.join(format!("{file}.json")), out).expect("cannot write a file");
    }
    println!(
        "random cases: wrote {total} cases to {} (seed {seed})",
        directory.display()
    );
}
