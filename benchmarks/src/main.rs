//! `esbench`: the EulerSketch benchmark's generator and measurements. See ../README.md.

mod catalog;
mod data;
mod dist;
mod measure;
mod rng;
mod sha256;
mod truth;
mod twosample;

use std::fs;
use std::process::exit;

fn arg(args: &[String], flag: &str) -> Option<String> {
    args.iter()
        .position(|a| a == flag)
        .and_then(|i| args.get(i + 1))
        .cloned()
}

fn need(args: &[String], flag: &str) -> String {
    arg(args, flag).unwrap_or_else(|| {
        eprintln!("missing {flag}");
        exit(2)
    })
}

fn find(name: &str) -> catalog::Dataset {
    catalog::datasets()
        .into_iter()
        .find(|d| d.name == name)
        .unwrap_or_else(|| {
            eprintln!("no dataset named {name}");
            exit(2)
        })
}

fn sizes_up_to(d: &catalog::Dataset, max: u64) -> Vec<u64> {
    d.sizes.iter().copied().filter(|s| *s <= max).collect()
}

fn usage() -> ! {
    eprintln!(
        "usage:\n  esbench catalog\n  esbench list [--max-size N]\n  esbench generate NAME --out FILE [--max-size N]\n  esbench truth NAME --data FILE --truth-dir DIR --background-dir DIR [--max-size N]\n  esbench measure NAME --data FILE --truth-dir DIR --out-dir DIR [--max-size N] [--levels 1,5,8]\n  esbench tests --out-dir DIR [--smoke]\n  esbench speed --out-dir DIR [--smoke]\n  esbench levels"
    );
    exit(2)
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let max: u64 = arg(&args, "--max-size")
        .map(|s| s.parse().expect("--max-size"))
        .unwrap_or(100_000_000);
    match args.first().map(String::as_str) {
        Some("catalog") => print!("{}", catalog::json()),
        Some("list") => {
            for d in catalog::datasets() {
                if !sizes_up_to(&d, max).is_empty() {
                    println!("{}", d.name);
                }
            }
        }
        Some("levels") => {
            println!("level,scaling_factor,alpha");
            for level in 1..=16u32 {
                let sk = eulersketch::LadderEulerSketch::of_accuracy_level(level).unwrap();
                println!(
                    "{level},{},{:?}",
                    1u32 << (level - 1),
                    sk.relative_accuracy()
                );
            }
        }
        Some("generate") => {
            let d = find(&args[1]);
            let n = sizes_up_to(&d, max).last().copied().unwrap_or(0);
            let values = data::generate(d.name, "main", &d.dist, n);
            data::write_file(&need(&args, "--out"), &values).expect("write data");
        }
        Some("truth") => {
            let d = find(&args[1]);
            let sizes = sizes_up_to(&d, max);
            let values =
                data::read_file(&need(&args, "--data"), *sizes.last().unwrap()).expect("read data");
            let (rows, bg) = truth::compute(d.name, &values, &sizes);
            fs::write(
                format!("{}/{}.csv", need(&args, "--truth-dir"), d.name),
                rows,
            )
            .expect("write truth");
            fs::write(
                format!("{}/{}.csv", need(&args, "--background-dir"), d.name),
                bg,
            )
            .expect("write background");
        }
        Some("measure") => {
            let d = find(&args[1]);
            let sizes = sizes_up_to(&d, max);
            let values =
                data::read_file(&need(&args, "--data"), *sizes.last().unwrap()).expect("read data");
            let text = fs::read_to_string(format!("{}/{}.csv", need(&args, "--truth-dir"), d.name))
                .unwrap_or_else(|_| {
                    eprintln!(
                        "{}: no committed truth file; run `esbench truth` first",
                        d.name
                    );
                    exit(1)
                });
            let levels: Vec<u32> = match arg(&args, "--levels") {
                Some(s) => s.split(',').map(|x| x.parse().expect("--levels")).collect(),
                None => (1..=16).collect(),
            };
            match measure::run(
                d.name,
                &values,
                &sizes,
                &measure::read_truth(&text),
                &levels,
            ) {
                Ok(out) => {
                    let dir = need(&args, "--out-dir");
                    fs::write(
                        format!("{dir}/{}.size.csv", d.name),
                        format!("{}\n{}", measure::SIZE_HEADER, out.sizes),
                    )
                    .unwrap();
                    fs::write(
                        format!("{dir}/{}.quantiles.csv", d.name),
                        format!("{}\n{}", measure::QUANTILE_HEADER, out.quantiles),
                    )
                    .unwrap();
                    fs::write(
                        format!("{dir}/{}.sums.csv", d.name),
                        format!("{}\n{}", measure::SUM_HEADER, out.sums),
                    )
                    .unwrap();
                    fs::write(format!("{dir}/{}.sketches.tsv", d.name), out.sketches).unwrap();
                }
                Err(message) => {
                    eprintln!("FAILED: {message}");
                    exit(1)
                }
            }
        }
        Some("pair-backgrounds") => {
            // The figure data of each pair's two arms, from 200,000 values of their main streams.
            let dir = need(&args, "--background-dir");
            for p in catalog::pairs() {
                for (arm, dist) in [("a", &p.a), ("b", &p.b)] {
                    let values = data::generate(p.name, &format!("{arm}/main"), dist, 200_000);
                    let name = format!("{}__{arm}", p.name);
                    fs::write(
                        format!("{dir}/{name}.csv"),
                        truth::background(&name, &data::sorted(&values)),
                    )
                    .unwrap();
                }
            }
        }
        Some("buckets") => {
            // The bucket counts a sketch of the first --size values holds at one level, with each
            // bucket's edges. Indexes follow the specification's exact steps.
            use eulersketch::fdlibm::{exp, log};
            let d = find(&args[1]);
            let level: u32 = need(&args, "--level").parse().expect("--level");
            let n: u64 = need(&args, "--size").parse().expect("--size");
            let values = data::generate(d.name, "main", &d.dist, n);
            let s = 3.125 * f64::from(1u32 << (level - 1));
            let threshold = exp(1.0 / s) * f64::MIN_POSITIVE;
            let mut counts = std::collections::BTreeMap::new();
            let mut sketch = eulersketch::LadderEulerSketch::of_accuracy_level(level).unwrap();
            for v in &values {
                sketch.add(*v).unwrap();
                let key = if v.abs() <= threshold {
                    (1, 0)
                } else {
                    let i = (log(v.abs()) * s).floor() as i64;
                    if *v < 0.0 {
                        (0, -i)
                    } else {
                        (2, i)
                    }
                };
                *counts.entry(key).or_insert(0u64) += 1;
            }
            assert_eq!(sketch.count(), n);
            println!("dataset,size,level,store,index,lower_edge,upper_edge,count");
            for ((store, index), count) in counts {
                let i = index.abs() as f64;
                let (name, lo, hi) = match store {
                    0 => ("negative", -exp((i + 1.0) / s), -exp(i / s)),
                    1 => ("zero", -threshold, threshold),
                    _ => (
                        "positive",
                        exp(index as f64 / s),
                        exp((index as f64 + 1.0) / s),
                    ),
                };
                println!(
                    "{},{n},{level},{name},{},{lo:?},{hi:?},{count}",
                    d.name,
                    index.abs()
                );
            }
        }
        Some("tests") => {
            let dir = need(&args, "--out-dir");
            let smoke = args.iter().any(|a| a == "--smoke");
            fs::write(
                format!("{dir}/tests_rejection_rates.csv"),
                twosample::rejection_rates(smoke),
            )
            .unwrap();
            fs::write(format!("{dir}/tests_error.csv"), twosample::errors(smoke)).unwrap();
            fs::write(format!("{dir}/stddev.csv"), twosample::stddev(smoke)).unwrap();
        }
        Some("speed") => {
            let smoke = args.iter().any(|a| a == "--smoke");
            fs::write(
                format!("{}/speed_rust.csv", need(&args, "--out-dir")),
                twosample::speed(smoke),
            )
            .unwrap();
        }
        _ => usage(),
    }
}
