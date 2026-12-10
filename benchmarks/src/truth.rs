//! Ground truth: the exact statistics of a dataset at every size, and the binned background
//! data its figure is drawn from. Both are committed, and measurements compare against the
//! committed values.

use crate::catalog::{QUANTILES, VERSION};
use crate::data::{exact_sum, prefix_hashes, sorted};
use eulersketch::fdlibm::log;
use std::fmt::Write;

pub const HEADER: &str = "dataset,version,size,sha256,sum,sum_abs,mean,sd,min,max,zero_share,negative_share,tie_share,distinct,sd_ln_abs,log10_dynamic_range,p1,p10,p50,p90,p99,p99.9";

/// 20 / ln(10): a log-scale bin is floor(log(|x|) × this), so there are 20 bins per decade.
pub const BINS_PER_LN: f64 = 8.685_889_638_065_037;
pub const LINEAR_BINS: usize = 120;

pub fn num(v: f64) -> String {
    if v.is_finite() {
        format!("{v:?}")
    } else {
        String::new()
    }
}

fn opt(v: Option<f64>) -> String {
    v.map(num).unwrap_or_default()
}

/// The exact quantile under the spec's definition: rank r = q × (N − 1), and the answer is the
/// first value whose running count exceeds r, which is the sorted value at index floor(r).
pub fn exact_quantile(sorted: &[f64], q: f64) -> f64 {
    let r = q * ((sorted.len() - 1) as f64);
    sorted[r.floor() as usize]
}

fn compensated(values: impl Iterator<Item = f64>) -> f64 {
    let (mut sum, mut c) = (0.0f64, 0.0f64);
    for v in values {
        let t = sum + v;
        c += if sum.abs() >= v.abs() {
            (sum - t) + v
        } else {
            (v - t) + sum
        };
        sum = t;
    }
    sum + c
}

pub fn log_bin(x: f64) -> i64 {
    (log(x.abs()) * BINS_PER_LN).floor() as i64
}

pub struct Row {
    pub csv: String,
}

/// One truth row for the first `size` values. `s` is those values sorted.
pub fn row(name: &str, size: u64, hash: &str, s: &[f64]) -> Row {
    let n = s.len() as f64;
    let sum = exact_sum(s.iter().copied());
    let sum_abs = exact_sum(s.iter().map(|v| v.abs()));
    let mean = sum.map(|t| t / n);
    let sd = mean.map(|m| (compensated(s.iter().map(|v| (v - m) * (v - m))) / n).sqrt());
    let zeros = s.iter().filter(|v| **v == 0.0).count() as f64;
    let negatives = s.iter().filter(|v| **v < 0.0).count() as f64;
    let (mut tied, mut distinct, mut i) = (0u64, 0u64, 0usize);
    while i < s.len() {
        let mut j = i + 1;
        while j < s.len() && s[j] == s[i] {
            j += 1;
        }
        distinct += 1;
        if j - i > 1 {
            tied += (j - i) as u64;
        }
        i = j;
    }
    let nonzero = s.iter().filter(|v| **v != 0.0).count() as f64;
    let (sd_ln, range) = if nonzero > 0.0 {
        let mean_ln = compensated(s.iter().filter(|v| **v != 0.0).map(|v| log(v.abs()))) / nonzero;
        let var = compensated(
            s.iter()
                .filter(|v| **v != 0.0)
                .map(|v| (log(v.abs()) - mean_ln) * (log(v.abs()) - mean_ln)),
        ) / nonzero;
        let lo = s
            .iter()
            .filter(|v| **v != 0.0)
            .map(|v| v.abs())
            .fold(f64::INFINITY, f64::min);
        let hi = s.iter().map(|v| v.abs()).fold(0.0, f64::max);
        (
            Some(var.sqrt()),
            Some((log(hi) - log(lo)) / std::f64::consts::LN_10),
        )
    } else {
        (None, None)
    };
    let mut csv = format!(
        "{name},{VERSION},{size},{hash},{},{},{},{},{},{},{},{},{},{distinct},{},{}",
        opt(sum),
        opt(sum_abs),
        opt(mean),
        opt(sd),
        num(s[0]),
        num(s[s.len() - 1]),
        num(zeros / n),
        num(negatives / n),
        num(tied as f64 / n),
        opt(sd_ln),
        opt(range),
    );
    for (q, _) in QUANTILES {
        write!(csv, ",{}", num(exact_quantile(s, q))).unwrap();
    }
    Row { csv }
}

/// The background data of a dataset's figure, from its sorted values: counts on a fixed grid of
/// log-spaced bins (20 per decade), linear bins from the minimum to the maximum, the zero count,
/// the spikes (single values holding at least 0.2% of the data) and the exact quantiles.
pub fn background(name: &str, s: &[f64]) -> String {
    let n = s.len();
    let mut out = String::from("kind,key,count,bin\n");
    writeln!(out, "meta,dataset,{name},").unwrap();
    writeln!(out, "meta,size,{n},").unwrap();
    let (min, max) = (s[0], s[n - 1]);
    writeln!(out, "meta,min,{},", num(min)).unwrap();
    writeln!(out, "meta,max,{},", num(max)).unwrap();
    let zeros = s.iter().filter(|v| **v == 0.0).count();
    writeln!(out, "zero,0,{zeros},").unwrap();
    let mut pos = std::collections::BTreeMap::new();
    let mut neg = std::collections::BTreeMap::new();
    let mut lin = vec![0u64; LINEAR_BINS];
    let width = max - min;
    for v in s {
        if *v > 0.0 {
            *pos.entry(log_bin(*v)).or_insert(0u64) += 1;
        } else if *v < 0.0 {
            *neg.entry(log_bin(*v)).or_insert(0u64) += 1;
        }
        if width > 0.0 && width.is_finite() {
            let b = (((v - min) / width) * LINEAR_BINS as f64).floor() as usize;
            lin[b.min(LINEAR_BINS - 1)] += 1;
        }
    }
    for (bin, count) in &neg {
        writeln!(out, "neg,{bin},{count},").unwrap();
    }
    for (bin, count) in &pos {
        writeln!(out, "pos,{bin},{count},").unwrap();
    }
    if width > 0.0 && width.is_finite() {
        for (i, count) in lin.iter().enumerate() {
            if *count > 0 {
                writeln!(out, "lin,{i},{count},").unwrap();
            }
        }
    }
    let mut spikes: Vec<(f64, u64)> = Vec::new();
    let mut i = 0;
    while i < n {
        let mut j = i + 1;
        while j < n && s[j] == s[i] {
            j += 1;
        }
        if (j - i) as f64 >= 0.002 * n as f64 && j - i > 1 {
            spikes.push((s[i], (j - i) as u64));
        }
        i = j;
    }
    spikes.sort_by(|a, b| b.1.cmp(&a.1).then(a.0.total_cmp(&b.0)));
    spikes.truncate(40);
    spikes.sort_by(|a, b| a.0.total_cmp(&b.0));
    for (v, count) in spikes {
        let v = if v == 0.0 { 0.0 } else { v };
        let bin = if v == 0.0 {
            String::new()
        } else {
            log_bin(v).to_string()
        };
        writeln!(out, "spike,{},{count},{bin}", num(v)).unwrap();
    }
    for (q, label) in QUANTILES {
        writeln!(out, "quantile,{label},{},", num(exact_quantile(s, q))).unwrap();
    }
    out
}

/// The truth rows of a dataset for every size, and its background from the largest.
pub fn compute(name: &str, values: &[f64], sizes: &[u64]) -> (String, String) {
    let hashes = prefix_hashes(values, sizes);
    let mut rows = String::from(HEADER);
    rows.push('\n');
    let mut bg = String::new();
    for (size, hash) in sizes.iter().zip(&hashes) {
        let s = sorted(&values[..*size as usize]);
        rows.push_str(&row(name, *size, hash, &s).csv);
        rows.push('\n');
        if size == sizes.last().unwrap() {
            bg = background(name, &s);
        }
    }
    (rows, bg)
}
