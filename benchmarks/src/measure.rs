//! The single-sketch measurements: encoded size, value error, rank error and rank-bound width,
//! and the sum and mean, at every accuracy level and every size of one dataset.
//!
//! Every sketch is built with the released crate's `LadderEulerSketch`, one `add` per value.

use crate::catalog::QUANTILES;
use crate::data::{prefix_hashes, sorted, threads};
use crate::truth::num;
use eulersketch::LadderEulerSketch;
use std::collections::HashMap;
use std::fmt::Write;

pub const SIZE_HEADER: &str = "dataset,size,level,bytes";
pub const QUANTILE_HEADER: &str = "dataset,size,level,q,exact,estimate,rel_err,alpha,within_guarantee,at_or_below_zero_threshold,value_lower,value_upper,rank_lower,rank_upper,rank_bound_width,true_rank_below,true_rank_at_or_below,rank_err,rank_err_nearest";
pub const SUM_HEADER: &str = "dataset,size,level,exact_sum,exact_sum_abs,sum,sum_lower,sum_upper,sum_rel_err,sum_err_over_sum_abs,sum_inside_bounds,exact_mean,mean,mean_lower,mean_upper,mean_rel_err,mean_inside_bounds,note";

/// The committed truth of one dataset size, read back from its CSV row.
pub struct Truth {
    pub sha256: String,
    pub sum: Option<f64>,
    pub sum_abs: Option<f64>,
    pub quantiles: Vec<f64>,
}

pub fn read_truth(text: &str) -> HashMap<u64, Truth> {
    let mut out = HashMap::new();
    let mut lines = text.lines();
    let header: Vec<&str> = lines.next().unwrap_or("").split(',').collect();
    let col = |name: &str| {
        header
            .iter()
            .position(|h| *h == name)
            .expect("truth column")
    };
    let f = |s: &str| {
        if s.is_empty() {
            None
        } else {
            Some(s.parse::<f64>().expect("truth number"))
        }
    };
    for line in lines {
        let cells: Vec<&str> = line.split(',').collect();
        out.insert(
            cells[col("size")].parse().unwrap(),
            Truth {
                sha256: cells[col("sha256")].to_string(),
                sum: f(cells[col("sum")]),
                sum_abs: f(cells[col("sum_abs")]),
                quantiles: QUANTILES
                    .iter()
                    .map(|(_, l)| f(cells[col(l)]).unwrap())
                    .collect(),
            },
        );
    }
    out
}

pub struct Output {
    pub sizes: String,
    pub quantiles: String,
    pub sums: String,
    /// size, level and the sketch's text form, tab-separated: the sketches other tools read.
    pub sketches: String,
}

fn share(count: usize, n: usize) -> f64 {
    count as f64 / n as f64
}

fn snapshot(
    name: &str,
    size: u64,
    level: u32,
    sk: &LadderEulerSketch,
    s: &[f64],
    truth: &Truth,
    out: &mut Output,
) {
    let alpha = sk.relative_accuracy();
    let bytes = sk.encode();
    writeln!(out.sizes, "{name},{size},{level},{}", bytes.len()).unwrap();
    writeln!(out.sketches, "{size}\t{level}\t{}", sk.to_text()).unwrap();
    // The zero threshold: gamma times the smallest normal double.
    let gamma = eulersketch::fdlibm::exp(1.0 / (3.125 * f64::from(1u32 << (level - 1))));
    let threshold = gamma * f64::MIN_POSITIVE;
    for ((q, _), exact) in QUANTILES.iter().zip(&truth.quantiles) {
        let r = sk
            .quantile_with_bounds(*q)
            .expect("valid q")
            .expect("non-empty sketch");
        let rel = if r.value == *exact {
            0.0
        } else {
            (r.value - exact).abs() / exact.abs()
        };
        let tiny = exact.abs() <= threshold;
        let below = s.partition_point(|v| *v < r.value);
        let at_or_below = s.partition_point(|v| *v <= r.value);
        let (lt, le) = (share(below, s.len()), share(at_or_below, s.len()));
        let nearest = if *q < lt {
            lt - q
        } else if *q > le {
            le - q
        } else {
            0.0
        };
        writeln!(
            out.quantiles,
            "{name},{size},{level},{q:?},{},{},{},{},{},{},{},{},{},{},{},{},{},{},{}",
            num(*exact),
            num(r.value),
            num(rel),
            num(alpha),
            rel <= alpha * (1.0 + 1e-9) || tiny,
            tiny,
            num(r.value_lower),
            num(r.value_upper),
            num(r.rank_lower),
            num(r.rank_upper),
            num(r.rank_upper - r.rank_lower),
            num(lt),
            num(le),
            num(le - q),
            num(nearest),
        )
        .unwrap();
    }
    let n = s.len() as f64;
    let m = sk.mean_with_bounds().expect("non-empty sketch");
    let exact_mean = truth.sum.map(|t| t / n);
    let rel = |est: f64, exact: Option<f64>| match exact {
        Some(e) if e == est => "0.0".to_string(),
        Some(e) if e != 0.0 => num((est - e).abs() / e.abs()),
        _ => String::new(),
    };
    let inside = |lo: f64, hi: f64, exact: Option<f64>| match exact {
        Some(e) => (lo <= e && e <= hi).to_string(),
        None => String::new(),
    };
    let (sum_cells, note) = match (sk.sum_with_bounds(), truth.sum) {
        (Ok(Some(v)), exact) => (
            format!(
                "{},{},{},{},{},{}",
                num(v.value),
                num(v.lower),
                num(v.upper),
                rel(v.value, exact),
                match (exact, truth.sum_abs) {
                    (Some(e), Some(a)) if a > 0.0 => num((v.value - e).abs() / a),
                    (Some(_), Some(_)) => "0.0".to_string(),
                    _ => String::new(),
                },
                inside(v.lower, v.upper, exact)
            ),
            if exact.is_none() {
                "the exact sum overflows a double"
            } else {
                ""
            },
        ),
        (Err(_), _) => (
            ",,,,,".to_string(),
            "the sketch's sum is an error: it overflows a double",
        ),
        (Ok(None), _) => unreachable!(),
    };
    writeln!(
        out.sums,
        "{name},{size},{level},{},{},{sum_cells},{},{},{},{},{},{},{note}",
        truth.sum.map(num).unwrap_or_default(),
        truth.sum_abs.map(num).unwrap_or_default(),
        exact_mean.map(num).unwrap_or_default(),
        num(m.value),
        num(m.lower),
        num(m.upper),
        rel(m.value, exact_mean),
        inside(m.lower, m.upper, exact_mean),
    )
    .unwrap();
}

/// Runs every level over one dataset. Fails if the data does not match the committed hashes.
pub fn run(
    name: &str,
    values: &[f64],
    sizes: &[u64],
    truth: &HashMap<u64, Truth>,
    levels: &[u32],
) -> Result<Output, String> {
    let hashes = prefix_hashes(values, sizes);
    for (size, hash) in sizes.iter().zip(&hashes) {
        let t = truth
            .get(size)
            .ok_or(format!("{name}: no committed truth for size {size}"))?;
        if t.sha256 != *hash {
            return Err(format!(
                "{name} at size {size}: the generated values hash to {hash}, but the committed truth says {}. The generator no longer reproduces this dataset.",
                t.sha256
            ));
        }
    }
    let sorted_prefixes: Vec<Vec<f64>> = sizes
        .iter()
        .map(|n| sorted(&values[..*n as usize]))
        .collect();
    let workers = threads().min(levels.len());
    let queue = std::sync::Mutex::new(levels.iter().copied());
    let results = std::sync::Mutex::new(Vec::new());
    std::thread::scope(|scope| {
        for _ in 0..workers {
            scope.spawn(|| loop {
                let next = queue.lock().unwrap().next();
                let Some(level) = next else { break };
                let mut out = Output {
                    sizes: String::new(),
                    quantiles: String::new(),
                    sums: String::new(),
                    sketches: String::new(),
                };
                let mut sk = LadderEulerSketch::of_accuracy_level(level).unwrap();
                let mut done = 0usize;
                for (i, size) in sizes.iter().enumerate() {
                    for v in &values[done..*size as usize] {
                        sk.add(*v).unwrap();
                    }
                    done = *size as usize;
                    snapshot(
                        name,
                        *size,
                        level,
                        &sk,
                        &sorted_prefixes[i],
                        &truth[size],
                        &mut out,
                    );
                }
                results.lock().unwrap().push((level, out));
            });
        }
    });
    let mut parts = results.into_inner().unwrap();
    parts.sort_by_key(|p| p.0);
    let mut all = Output {
        sizes: String::new(),
        quantiles: String::new(),
        sums: String::new(),
        sketches: String::new(),
    };
    for (_, p) in parts {
        all.sizes.push_str(&p.sizes);
        all.quantiles.push_str(&p.quantiles);
        all.sums.push_str(&p.sums);
        all.sketches.push_str(&p.sketches);
    }
    Ok(all)
}
