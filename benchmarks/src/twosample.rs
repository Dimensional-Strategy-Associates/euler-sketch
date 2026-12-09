//! The two-sample test measurements: false-positive rates, power, the Mann-Whitney error
//! against the test's sampling noise, and raw and sketch p-values side by side.
//!
//! The "raw" tests here are the same large-sample tests the sketch runs (tie-corrected
//! Mann-Whitney and the pooled two-proportion test, two-sided, normal approximation, no
//! continuity correction), computed from the raw values.

use crate::catalog::{pairs, seed_text, Pair};
use crate::data::{generate, threads};
use crate::dist::{Sampler, D};
use crate::sha256::Sha256;
use crate::truth::num;
use eulersketch::fdlibm::erfc;
use eulersketch::LadderEulerSketch;
use std::fmt::Write;

pub const LEVELS: [u32; 3] = [5, 8, 11];

pub struct RawMw {
    pub probability: f64,
    pub p_value: Option<f64>,
}

fn p_from_z2(z2: f64) -> f64 {
    erfc((z2 / 2.0).sqrt())
}

/// Tie-corrected Mann-Whitney on raw values: the share of pairs where A is larger (ties count
/// half) and the two-sided large-sample p-value.
pub fn raw_mann_whitney(a: &[f64], b: &[f64]) -> RawMw {
    let mut all: Vec<(f64, bool)> = a
        .iter()
        .map(|v| (*v, true))
        .chain(b.iter().map(|v| (*v, false)))
        .collect();
    all.sort_unstable_by(|x, y| x.0.total_cmp(&y.0));
    let (mut u_low, mut ties, mut e, mut cum_b) = (0u128, 0u128, 0u128, 0u128);
    let mut i = 0;
    while i < all.len() {
        let mut j = i;
        let (mut ca, mut cb) = (0u128, 0u128);
        while j < all.len() && all[j].0 == all[i].0 {
            if all[j].1 {
                ca += 1
            } else {
                cb += 1
            }
            j += 1;
        }
        u_low += ca * cum_b;
        ties += ca * cb;
        let t = ca + cb;
        e += t * t * t - t;
        cum_b += cb;
        i = j;
    }
    let (na, nb) = (a.len() as f64, b.len() as f64);
    let n = na + nb;
    let probability = (2.0 * u_low as f64 + ties as f64) / (2.0 * na * nb);
    let denom = na * nb * (n * n * n - n - e as f64);
    let p_value = if denom > 0.0 {
        let d = 2.0 * u_low as f64 + ties as f64 - na * nb;
        Some(p_from_z2(3.0 * d * d * n * (n - 1.0) / denom))
    } else {
        None
    };
    RawMw {
        probability,
        p_value,
    }
}

/// The pooled two-proportion test on the raw shares above a threshold.
pub fn raw_threshold(a: &[f64], b: &[f64], threshold: f64) -> (f64, f64, Option<f64>) {
    let ka = a.iter().filter(|v| **v > threshold).count() as f64;
    let kb = b.iter().filter(|v| **v > threshold).count() as f64;
    let (na, nb) = (a.len() as f64, b.len() as f64);
    let (n, k) = (na + nb, ka + kb);
    let p = if k == 0.0 || k == n {
        None
    } else {
        let d = ka * nb - kb * na;
        Some(p_from_z2(n * d * d / (na * nb * k * (n - k))))
    };
    (ka / na, kb / nb, p)
}

fn sketch(values: &[f64], level: u32) -> LadderEulerSketch {
    let mut sk = LadderEulerSketch::of_accuracy_level(level).unwrap();
    for v in values {
        sk.add(*v).unwrap();
    }
    sk
}

/// One arm of one trial: n independent draws.
fn arm(pair: &str, d: &D, which: &str, trial: u64, n: usize) -> Vec<f64> {
    let mut s = Sampler::new(Sha256::seed(&seed_text(
        pair,
        &format!("{which}/trial-{trial}"),
        0,
    )));
    (0..n).map(|_| s.draw(d)).collect()
}

/// One arm of the clustered pair, one value per user: the mean of that user's events.
fn arm_per_user(pair: &str, which: &str, trial: u64, users: usize) -> Vec<f64> {
    let mut s = Sampler::new(Sha256::seed(&seed_text(
        pair,
        &format!("{which}/users-trial-{trial}"),
        0,
    )));
    let mut out = Vec::with_capacity(users);
    for _ in 0..users {
        let level = eulersketch::fdlibm::exp(s.rng.normal());
        let events = 1 + s.rng.poisson(9.0) as u64;
        let mut total = 0.0;
        for _ in 0..events {
            total += level * eulersketch::fdlibm::exp(0.5 * s.rng.normal());
        }
        out.push(total / events as f64);
    }
    out
}

/// The p-values of one trial: [raw, level 5, level 8, level 11] for each test.
struct Trial {
    mw: [Option<f64>; 4],
    th: [Option<f64>; 4],
}

fn run_trial(a: &[f64], b: &[f64], threshold: f64) -> Trial {
    let mut mw = [raw_mann_whitney(a, b).p_value, None, None, None];
    let mut th = [raw_threshold(a, b, threshold).2, None, None, None];
    for (i, level) in LEVELS.iter().enumerate() {
        let (sa, sb) = (sketch(a, *level), sketch(b, *level));
        mw[i + 1] = sa.mann_whitney(&sb).unwrap().and_then(|r| r.p_value);
        th[i + 1] = sa
            .threshold_test(&sb, threshold)
            .unwrap()
            .and_then(|r| r.p_value);
    }
    Trial { mw, th }
}

fn parallel<T: Send>(count: u64, job: impl Fn(u64) -> T + Sync) -> Vec<T> {
    let next = std::sync::atomic::AtomicU64::new(0);
    let out = std::sync::Mutex::new(Vec::new());
    std::thread::scope(|scope| {
        for _ in 0..threads() {
            scope.spawn(|| loop {
                let t = next.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                if t >= count {
                    break;
                }
                let r = job(t);
                out.lock().unwrap().push((t, r));
            });
        }
    });
    let mut v = out.into_inner().unwrap();
    v.sort_by_key(|x| x.0);
    v.into_iter().map(|x| x.1).collect()
}

fn rates(out: &mut String, pair: &str, unit: &str, n: usize, trials: &[Trial]) {
    let names = ["raw", "level 5", "level 8", "level 11"];
    for (test, pick) in [("mann_whitney", 0), ("threshold", 1)] {
        for (i, name) in names.iter().enumerate() {
            let ps: Vec<Option<f64>> = trials
                .iter()
                .map(|t| if pick == 0 { t.mw[i] } else { t.th[i] })
                .collect();
            let defined = ps.iter().filter(|p| p.is_some()).count();
            for nominal in [0.05, 0.01] {
                let rejected = ps.iter().filter(|p| p.is_some_and(|p| p < nominal)).count();
                writeln!(
                    out,
                    "{pair},{unit},{n},{},{test},{name},{nominal},{defined},{rejected},{}",
                    trials.len(),
                    if defined > 0 {
                        num(rejected as f64 / defined as f64)
                    } else {
                        String::new()
                    }
                )
                .unwrap();
            }
        }
    }
}

pub const RATE_HEADER: &str = "pair,unit,values_per_arm,trials,test,input,nominal_rate,trials_with_p_value,rejections,rejection_rate";
pub const ERROR_HEADER: &str = "pair,values_per_arm,trial,level,raw_probability,sketch_probability,sketch_probability_lower,sketch_probability_upper,sampling_noise,actual_error_over_noise,bound_half_width_over_noise,raw_p_value,sketch_p_value,raw_share_a,raw_share_b,raw_threshold_p_value,sketch_share_a,sketch_share_b,sketch_threshold_p_value";

fn is_null(p: &Pair) -> bool {
    p.name.starts_with("pair_identical") || p.name == "pair_clustered"
}

/// False-positive rates (pairs with identical arms) and power (pairs that differ).
pub fn rejection_rates(smoke: bool) -> String {
    let mut out = String::from(RATE_HEADER);
    out.push('\n');
    for p in pairs() {
        let plan: Vec<(usize, u64)> = if is_null(&p) {
            vec![(2_000, if smoke { 40 } else { 3_000 })]
        } else if smoke {
            vec![(2_000, 20)]
        } else {
            vec![(20_000, 1_000), (200_000, 300)]
        };
        for (n, trials) in plan {
            let results = parallel(trials, |t| {
                run_trial(
                    &arm(p.name, &p.a, "a", t, n),
                    &arm(p.name, &p.b, "b", t, n),
                    p.threshold,
                )
            });
            let unit = if p.name == "pair_clustered" {
                "one value per event"
            } else {
                "independent values"
            };
            rates(&mut out, p.name, unit, n, &results);
            if p.name == "pair_clustered" {
                let results = parallel(trials, |t| {
                    run_trial(
                        &arm_per_user(p.name, "a", t, n),
                        &arm_per_user(p.name, "b", t, n),
                        p.threshold,
                    )
                });
                rates(&mut out, p.name, "one value per user", n, &results);
            }
        }
    }
    out
}

/// The Mann-Whitney probability from sketches against raw values, with the guaranteed bound and
/// the test's sampling noise, and the threshold test's shares and p-values.
pub fn errors(smoke: bool) -> String {
    let mut out = String::from(ERROR_HEADER);
    out.push('\n');
    let plan: Vec<(usize, u64)> = if smoke {
        vec![(20_000, 2)]
    } else {
        vec![(20_000, 20), (200_000, 20), (2_000_000, 5)]
    };
    for p in pairs() {
        if p.name == "pair_clustered" {
            continue;
        }
        for (n, trials) in &plan {
            let rows = parallel(*trials, |t| {
                let stream = |which: &str| format!("{which}/error-{n}-trial-{t}");
                let a = generate(p.name, &stream("a"), &p.a, *n as u64);
                let b = generate(p.name, &stream("b"), &p.b, *n as u64);
                let raw = raw_mann_whitney(&a, &b);
                let (ra, rb, rp) = raw_threshold(&a, &b, p.threshold);
                let nn = *n as f64;
                let noise = ((2.0 * nn + 1.0) / (12.0 * nn * nn)).sqrt();
                let mut s = String::new();
                for level in LEVELS {
                    let (sa, sb) = (sketch(&a, level), sketch(&b, level));
                    let mw = sa.mann_whitney(&sb).unwrap().unwrap();
                    let th = sa.threshold_test(&sb, p.threshold).unwrap().unwrap();
                    writeln!(
                        s,
                        "{},{n},{t},{level},{},{},{},{},{},{},{},{},{},{},{},{},{},{},{}",
                        p.name,
                        num(raw.probability),
                        num(mw.probability),
                        num(mw.probability_lower),
                        num(mw.probability_upper),
                        num(noise),
                        num((mw.probability - raw.probability).abs() / noise),
                        num((mw.probability_upper - mw.probability_lower) / 2.0 / noise),
                        raw.p_value.map(num).unwrap_or_default(),
                        mw.p_value.map(num).unwrap_or_default(),
                        num(ra),
                        num(rb),
                        rp.map(num).unwrap_or_default(),
                        num(th.share_a),
                        num(th.share_b),
                        th.p_value.map(num).unwrap_or_default(),
                    )
                    .unwrap();
                }
                s
            });
            for r in rows {
                out.push_str(&r);
            }
        }
    }
    out
}

/// How far a standard deviation computed only from bucket counts can be from the truth. The
/// sketch has no standard-deviation function; this is the evidence for that decision. Each value
/// is replaced by its bucket's v̂, by the spec's exact steps.
pub fn stddev(smoke: bool) -> String {
    use eulersketch::fdlibm::{exp, log};
    let n: u64 = if smoke { 10_000 } else { 1_000_000 };
    let mut out =
        String::from("dataset,size,level,alpha,cv,true_sd,bucket_sd,rel_err,bound_rel_err\n");
    let names = [
        "normal_100_30",
        "normal_100_10",
        "normal_100_1",
        "lognormal_0_025",
        "lognormal_0_1",
        "lognormal_0_2",
        "exponential_100",
        "uniform_0_1000",
        "poisson_5",
        "price_points",
        "one_bucket_spread",
        "all_identical",
    ];
    let sd = |v: &[f64]| {
        let m = v.iter().sum::<f64>() / v.len() as f64;
        let var = v.iter().map(|x| (x - m) * (x - m)).sum::<f64>() / v.len() as f64;
        (m, var.sqrt())
    };
    for d in crate::catalog::datasets()
        .into_iter()
        .filter(|d| names.contains(&d.name))
    {
        let values = generate(d.name, "main", &d.dist, n);
        let (mean, true_sd) = sd(&values);
        let cv = true_sd / mean.abs();
        for level in LEVELS {
            let s = 3.125 * f64::from(1u32 << (level - 1));
            let gamma = exp(1.0 / s);
            let c = (2.0 * gamma) / (gamma + 1.0);
            let alpha = (gamma - 1.0) / (gamma + 1.0);
            let t = gamma * f64::MIN_POSITIVE;
            let bucketed: Vec<f64> = values
                .iter()
                .map(|v| {
                    if v.abs() <= t {
                        0.0
                    } else {
                        let i = (log(v.abs()) * s).floor();
                        (exp(i / s) * c).copysign(*v)
                    }
                })
                .collect();
            let (_, bucket_sd) = sd(&bucketed);
            let rel = if true_sd > 0.0 {
                num((bucket_sd - true_sd).abs() / true_sd)
            } else {
                String::new()
            };
            let bound = if true_sd > 0.0 {
                num(alpha * (1.0 + 1.0 / (cv * cv)).sqrt())
            } else {
                String::new()
            };
            writeln!(
                out,
                "{},{n},{level},{},{},{},{},{rel},{bound}",
                d.name,
                num(alpha),
                num(cv),
                num(true_sd),
                num(bucket_sd)
            )
            .unwrap();
        }
    }
    out
}

/// Throughput of the Rust port on this machine.
pub fn speed(smoke: bool) -> String {
    use std::time::Instant;
    let n: u64 = if smoke { 100_000 } else { 10_000_000 };
    let mut out = String::from("language,operation,level,unit,value,detail\n");
    let values = generate("lognormal_4_1", "main", &D::LogNormal(4.0, 1.0), n);
    let other = generate("lognormal_4_1", "speed-b", &D::LogNormal(4.0, 1.0), n);
    for level in LEVELS {
        let best = |f: &mut dyn FnMut()| {
            let mut best = f64::INFINITY;
            for _ in 0..5 {
                let t = Instant::now();
                f();
                best = best.min(t.elapsed().as_secs_f64());
            }
            best
        };
        let add = best(&mut || {
            std::hint::black_box(sketch(&values, level));
        });
        writeln!(
            out,
            "rust,add,{level},ns per value,{:.2},{n} lognormal values",
            add * 1e9 / n as f64
        )
        .unwrap();
        let (a, b) = (sketch(&values, level), sketch(&other, level));
        let bytes = a.encode();
        let reps = if smoke { 20 } else { 2000 };
        let mut time = |name: &str, f: &mut dyn FnMut()| {
            let t = best(&mut || {
                for _ in 0..reps {
                    f();
                }
            });
            writeln!(out, "rust,{name},{level},microseconds per call,{:.3},sketches of {n} lognormal values ({} bytes)", t * 1e6 / reps as f64, bytes.len()).unwrap();
        };
        time("encode", &mut || {
            std::hint::black_box(a.encode());
        });
        time("decode", &mut || {
            std::hint::black_box(LadderEulerSketch::decode(&bytes).unwrap());
        });
        time("merge", &mut || {
            let mut m = a.clone();
            m.merge(&b).unwrap();
            std::hint::black_box(m);
        });
        time("quantile", &mut || {
            std::hint::black_box(a.quantile(0.99).unwrap());
        });
        time("mann_whitney", &mut || {
            std::hint::black_box(a.mann_whitney(&b).unwrap());
        });
        time("threshold_test", &mut || {
            std::hint::black_box(a.threshold_test(&b, 100.0).unwrap());
        });
    }
    out
}
