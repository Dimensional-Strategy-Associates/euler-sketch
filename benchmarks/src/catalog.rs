//! The dataset catalog. Every dataset the benchmark uses is defined here and nowhere else.
//! `esbench catalog` prints this file's contents as `datasets.json`.

use crate::dist::{choice, mix, zipf, D};

pub const VERSION: u32 = 1;
/// Values per chunk. Chunk k of a stream holds values k × CHUNK to (k + 1) × CHUNK − 1 and has
/// its own seed, so a chunk can be regenerated alone and the sizes are prefixes of one stream.
pub const CHUNK: u64 = 1_000_000;
pub const ALL_SIZES: [u64; 8] = [
    10,
    100,
    1_000,
    10_000,
    100_000,
    1_000_000,
    10_000_000,
    100_000_000,
];
pub const QUANTILES: [(f64, &str); 6] = [
    (0.01, "p1"),
    (0.1, "p10"),
    (0.5, "p50"),
    (0.9, "p90"),
    (0.99, "p99"),
    (0.999, "p99.9"),
];

pub struct Dataset {
    pub name: &'static str,
    pub family: &'static str,
    pub scenario: &'static str,
    pub why: &'static str,
    pub dist: D,
    pub sizes: Vec<u64>,
}

pub struct Pair {
    pub name: &'static str,
    pub scenario: &'static str,
    pub why: &'static str,
    pub a: D,
    pub b: D,
    /// The threshold the threshold test uses on this pair.
    pub threshold: f64,
}

/// The text a stream's seed is the SHA-256 of (its first eight bytes, little-endian).
pub fn seed_text(name: &str, stream: &str, chunk: u64) -> String {
    format!("eulersketch-benchmarks/{name}/v{VERSION}/{stream}/chunk-{chunk}")
}

fn ln(x: f64) -> f64 {
    eulersketch::fdlibm::log(x)
}

fn b(d: D) -> Box<D> {
    Box::new(d)
}

fn all(
    name: &'static str,
    family: &'static str,
    scenario: &'static str,
    why: &'static str,
    dist: D,
) -> Dataset {
    Dataset {
        name,
        family,
        scenario,
        why,
        dist,
        sizes: ALL_SIZES.to_vec(),
    }
}

pub fn datasets() -> Vec<Dataset> {
    const T: &str = "textbook";
    const R: &str = "realistic mixture";
    const E: &str = "edge case";
    const W: &str = "wrong tool";
    let prices = choice(&[
        (0.22, 4.99),
        (0.25, 9.99),
        (0.18, 14.99),
        (0.15, 19.99),
        (0.10, 29.99),
        (0.06, 49.99),
        (0.04, 99.99),
    ]);
    let round_amounts = choice(&[(0.35, 10.0), (0.30, 20.0), (0.20, 50.0), (0.15, 100.0)]);
    let mut out = vec![
        // ---- Textbook distributions ----
        all("uniform_0_1000", T, "A value equally likely anywhere from 0 to 1,000.",
            "In the original format benchmark. No tail, and it reaches very small values, so it spreads over many buckets.",
            D::Uniform(0.0, 1000.0)),
        all("normal_100_15", T, "A bell curve, mean 100 and standard deviation 15 (CV 0.15).",
            "In the original format benchmark. Narrow on a log scale.",
            D::Normal(100.0, 15.0)),
        all("normal_100_30", T, "A bell curve, mean 100 and standard deviation 30 (CV 0.3).",
            "The widest of three normal spreads. A small share of values is negative.",
            D::Normal(100.0, 30.0)),
        all("normal_100_10", T, "A bell curve, mean 100 and standard deviation 10 (CV 0.1).",
            "The middle of three normal spreads.",
            D::Normal(100.0, 10.0)),
        all("normal_100_1", T, "A bell curve, mean 100 and standard deviation 1 (CV 0.01).",
            "At level 5 nearly all values share four buckets, so rank bounds are wide and a bucket-only standard deviation fails.",
            D::Normal(100.0, 1.0)),
        all("lognormal_4_1", T, "Lognormal with log-scale mean 4 and standard deviation 1.",
            "In the original format benchmark. The standard model of a long-tailed positive metric.",
            D::LogNormal(4.0, 1.0)),
        all("lognormal_0_025", T, "Lognormal with log-scale standard deviation 0.25.",
            "A narrow lognormal: little spread on a log scale.",
            D::LogNormal(0.0, 0.25)),
        all("lognormal_0_1", T, "Lognormal with log-scale standard deviation 1.",
            "The study's reference case for the Mann-Whitney error bound.",
            D::LogNormal(0.0, 1.0)),
        all("lognormal_0_2", T, "Lognormal with log-scale standard deviation 2.",
            "A wide lognormal: values span many decades.",
            D::LogNormal(0.0, 2.0)),
        all("exponential_100", T, "Exponential with mean 100.",
            "In the original format benchmark. Reaches very small values.",
            D::Exponential(100.0)),
        all("gamma_05", T, "Gamma with shape 0.5 and mean 100.",
            "Shape below 1: the density rises without limit toward zero.",
            D::Gamma(0.5, 200.0)),
        all("gamma_2", T, "Gamma with shape 2 and mean 100.", "A moderate right skew.",
            D::Gamma(2.0, 50.0)),
        all("gamma_9", T, "Gamma with shape 9 and mean 100.", "Close to a bell curve, still positive.",
            D::Gamma(9.0, 100.0 / 9.0)),
        all("weibull_05", T, "Weibull with shape 0.5 and scale 100.", "A heavy right tail and many tiny values.",
            D::Weibull(0.5, 100.0)),
        all("weibull_15", T, "Weibull with shape 1.5 and scale 100.", "A common model of lifetimes.",
            D::Weibull(1.5, 100.0)),
        all("weibull_5", T, "Weibull with shape 5 and scale 100.", "Narrow, with a short left tail.",
            D::Weibull(5.0, 100.0)),
        all("pareto_11", T, "Pareto with minimum 1 and shape 1.1.", "A very heavy tail: the mean barely exists.",
            D::Pareto(1.0, 1.1)),
        all("pareto_15", T, "Pareto with minimum 1 and shape 1.5.",
            "In the original format benchmark. A heavy tail with infinite variance.",
            D::Pareto(1.0, 1.5)),
        all("pareto_3", T, "Pareto with minimum 1 and shape 3.", "A light Pareto tail.",
            D::Pareto(1.0, 3.0)),
        all("loguniform_12_decades", T, "Uniform on a log scale from 0.001 to 1,000,000,000.",
            "Twelve decades evenly filled: the widest realistic range, which drives sketch size.",
            D::LogUniform(1e-3, 1e9)),
        all("student_t_2", T, "Student's t with 2 degrees of freedom.", "Heavy tails on both signs.",
            D::StudentT(2.0)),
        all("student_t_3", T, "Student's t with 3 degrees of freedom.", "Heavy tails on both signs, finite variance.",
            D::StudentT(3.0)),
        all("small_integers_1_10", T, "Whole numbers 1 to 10, equally likely.",
            "Small integers: ten distinct values, so the sparse layout applies at every size.",
            D::Floor(b(D::Uniform(1.0, 11.0)))),
        all("integers_1_1000", T, "Whole numbers 1 to 1,000, equally likely.",
            "The integer case of the spec's preliminary rank-bound table.",
            D::Floor(b(D::Uniform(1.0, 1001.0)))),
        all("zipf_integers", T, "Whole numbers 1 to 100,000 with weight 1/k^1.1 (Zipf).",
            "Long-tailed integer data, which the format's sparse layout was tested on.",
            zipf(100_000, 1.1)),
        all("price_points", T, "Seven fixed prices from 4.99 to 99.99.",
            "A handful of exact values: every count sits in one of seven buckets.",
            prices.clone()),
        // ---- Realistic mixtures: synthetic models of real scenarios, not measurements ----
        all("api_latency_ms", R,
            "API latency in milliseconds: cache hits near 2 ms, cache misses near 40 ms, a slow database tail, retries shifted by the backoff delay, and spikes at each layer's timeout.",
            "Latency with a cluster of timeouts is the standard case where a rank-error sketch returns a tail value far from the truth.",
            mix(vec![
                (0.005, D::Const(0.0)),
                (0.60, D::LogNormal(ln(2.0), 0.5)),
                (0.30, D::LogNormal(ln(40.0), 0.6)),
                (0.04, D::Clamp(b(D::Pareto(200.0, 1.5)), 200.0, 29_000.0)),
                (0.03, D::Shift(b(D::LogNormal(ln(40.0), 0.6)), 100.0)),
                (0.01, D::Shift(b(D::LogNormal(ln(40.0), 0.6)), 200.0)),
                (0.008, D::Const(1000.0)),
                (0.004, D::Const(5000.0)),
                (0.003, D::Const(30_000.0)),
            ])),
        all("page_load_ms", R,
            "Page load time in milliseconds: a lognormal body, a slower second population and a spike at a 30-second timeout.",
            "A long-tailed web metric with a cap.",
            mix(vec![
                (0.90, D::LogNormal(ln(1200.0), 0.6)),
                (0.08, D::LogNormal(ln(6000.0), 0.8)),
                (0.02, D::Const(30_000.0)),
            ])),
        all("session_length_s", R,
            "Session length in seconds: a quarter of sessions bounce at 0, some last under 2 seconds, the body is lognormal and sessions are cut at a 1,800-second timeout.",
            "A spike of zeros, near-zero values and a spike at the cap in one column.",
            mix(vec![
                (0.25, D::Const(0.0)),
                (0.05, D::Uniform(0.0, 2.0)),
                (0.70, D::Clamp(b(D::LogNormal(ln(180.0), 1.3)), 0.0, 1800.0)),
            ])),
        all("order_values", R,
            "Order values: single items at x.99 prices, baskets of 2 to 5 items, a cluster just above a 50.00 free-shipping threshold and a thin tail of large business orders.",
            "Discrete money values with ties, plus a heavy tail.",
            mix(vec![
                (0.50, prices.clone()),
                (0.35, D::SumOf(b(prices.clone()), 2, 5)),
                (0.10, D::Quantize(b(D::Uniform(50.0, 55.0)), 100.0)),
                (0.05, D::Quantize(b(D::Pareto(500.0, 1.2)), 100.0)),
            ])),
        all("payments", R,
            "Payment amounts: lognormal purchases in whole cents, round amounts (10, 20, 50, 100), refunds and chargebacks as negative values, and a heavy tail.",
            "Mixed signs with spikes: the case where the sum's error is relative to the sum of absolute values.",
            mix(vec![
                (0.55, D::Quantize(b(D::LogNormal(ln(35.0), 1.1)), 100.0)),
                (0.25, round_amounts.clone()),
                (0.12, D::Neg(b(D::Quantize(b(D::LogNormal(ln(30.0), 1.0)), 100.0)))),
                (0.03, D::Neg(b(round_amounts.clone()))),
                (0.05, D::Quantize(b(D::Pareto(1000.0, 1.3)), 100.0)),
            ])),
        all("poisson_5", R, "Events per user: Poisson with mean 5.", "Small whole numbers, so lots of ties.",
            D::Poisson(5.0)),
        all("negative_binomial_counts", R, "Events per user: negative binomial with shape 0.5 and mean 8.",
            "Overdispersed counts: many zeros and a long tail of heavy users.",
            D::NegBin(0.5, 8.0)),
        all("zero_inflated_counts", R, "Events per user where 80% of users have 0 and the rest have 1 plus a Poisson with mean 3.",
            "Most of the data is one value, zero.",
            mix(vec![(0.80, D::Const(0.0)), (0.20, D::Shift(b(D::Poisson(3.0)), 1.0))])),
        all("sensor_temperature", R,
            "A temperature sensor: normal around a 21.5 setpoint with standard deviation 0.3, quantized to 1/16 of a degree, with rare sentinel readings of -999 and 0.",
            "Low CV, quantized, with sentinels: the pattern that makes averages misleading.",
            mix(vec![
                (0.997, D::Quantize(b(D::Normal(21.5, 0.3)), 16.0)),
                (0.002, D::Const(-999.0)),
                (0.001, D::Const(0.0)),
            ])),
        all("metric_with_defaults", R,
            "A smooth lognormal metric contaminated by zeros, a default of -1 and a timeout value of 60,000.",
            "Defaults and sentinels mixed into real data.",
            mix(vec![
                (0.90, D::LogNormal(ln(250.0), 0.5)),
                (0.05, D::Const(0.0)),
                (0.03, D::Const(-1.0)),
                (0.02, D::Const(60_000.0)),
            ])),
        all("file_sizes_bytes", R,
            "File sizes in bytes: lognormal over many decades, spikes at 4 KiB and 64 KiB blocks, a share of empty files and a tail of very large files.",
            "Whole numbers across many decades with spikes and zeros.",
            mix(vec![
                (0.04, D::Const(0.0)),
                (0.76, D::Floor(b(D::LogNormal(ln(20_000.0), 3.0)))),
                (0.12, D::Const(4096.0)),
                (0.05, D::Const(65_536.0)),
                (0.03, D::Floor(b(D::Clamp(b(D::Pareto(1e6, 0.9)), 1e6, 1e13)))),
            ])),
        all("scores_beta_2_5", R, "Model scores: beta with shapes 2 and 5.", "Probabilities on (0, 1) with a single mode.",
            D::Beta(2.0, 5.0)),
        all("scores_beta_05_05", R, "Model scores: beta with shapes 0.5 and 0.5.",
            "Probabilities clustered near 0 and near 1. Values near 0 spread over many buckets; values near 1 share a few.",
            D::Beta(0.5, 0.5)),
        all("scores_near_one", R, "Model scores: beta with shapes 20 and 0.5.",
            "Probabilities crowded just under 1, where relative error cannot separate 0.99 from 0.999 at coarse levels.",
            D::Beta(20.0, 0.5)),
        all("bimodal_latency_ms", R, "Latency of two populations: 60% lognormal around 120 ms and 40% lognormal around 900 ms.",
            "Two populations, such as desktop and mobile, with a sparse gap between them.",
            mix(vec![(0.6, D::LogNormal(ln(120.0), 0.35)), (0.4, D::LogNormal(ln(900.0), 0.4))])),
        all("batch_two_sizes", R, "Batch job sizes: 70% normal around 1,000 and 30% normal around 250,000.",
            "Two narrow populations far apart: the median's rank bounds are tight, each mode's are wide.",
            mix(vec![(0.7, D::Normal(1000.0, 50.0)), (0.3, D::Normal(250_000.0, 8000.0))])),
        all("network_flow_bytes", R,
            "Bytes per network flow: a lognormal body and a very heavy Pareto tail, in whole bytes, capped at 100 GB.",
            "Heavy-tailed across about ten decades.",
            D::Floor(b(mix(vec![
                (0.7, D::LogNormal(ln(800.0), 1.5)),
                (0.3, D::Clamp(b(D::Pareto(1500.0, 0.6)), 1500.0, 1e11)),
            ])))),
        all("clustered_events", R,
            "Per-event values where each user has their own level and contributes 1 plus Poisson(9) events.",
            "Correlated events: the data behind the unit-of-analysis rule for two-sample tests.",
            D::ClusteredEvents { user_sigma: 1.0, event_sigma: 0.5, mean_extra_events: 9.0 }),
        // ---- Edge and stress cases ----
        all("all_identical", E, "Every value is 42.0.", "One bucket holds everything: the smallest sketch and the widest rank bounds.",
            D::Const(42.0)),
        all("bucket_edge_pair", E, "Two values either side of a bucket edge: 1.0 and the double just below it.",
            "1.0 is the lower edge of bucket 0 at every level, so the two values are never in one bucket, and 1.0 is reported exactly α high.",
            choice(&[(0.5, 0.999_999_999_999_999_9), (0.5, 1.0)])),
        all("one_bucket_spread", E, "Uniform from 100.0 to 100.5.",
            "At level 5 every value lands in bucket 230: the sketch is the same bytes as a constant column.",
            D::Uniform(100.0, 100.5)),
        Dataset {
            name: "full_double_range", family: E,
            scenario: "Uniform on a log scale from 1e-300 to 1e300.",
            why: "The whole range of a double: the largest sketch the format can be asked for. Limited to 1,000,000 values because fine levels need one bucket per value.",
            dist: D::LogUniform(1e-300, 1e300),
            sizes: ALL_SIZES[..6].to_vec(),
        },
        all("near_zero_threshold", E,
            "A quarter exact zeros, a quarter subnormal values, and half just above the smallest normal double.",
            "Values at or below the zero threshold are counted as zero, so the relative-error guarantee does not apply to them.",
            mix(vec![
                (0.25, D::Const(0.0)),
                (0.25, D::LogUniform(5e-324, 2.2e-308)),
                (0.50, D::LogUniform(2.3e-308, 1e-300)),
            ])),
        all("largest_doubles", E, "Four of the largest finite doubles, up to 1.7976931348623157e308.",
            "The top buckets, where v̂ is clamped to the largest finite double and a sum overflows.",
            choice(&[(0.25, f64::MAX), (0.25, f64::MAX / 2.0), (0.25, 1e308), (0.25, 1e300)])),
        all("all_zeros", E, "Every value is 0.", "Only the zero count is used: a 4-byte sketch at any size.",
            D::Const(0.0)),
        Dataset {
            name: "single_value", family: E, scenario: "One value, 12.5.",
            why: "The smallest non-empty sketch.", dist: D::Const(12.5), sizes: vec![1],
        },
        all("negative_only", E, "The negative of a lognormal (log-scale mean 4, standard deviation 1).",
            "Only the negative store is used.",
            D::Neg(b(D::LogNormal(4.0, 1.0)))),
        all("mixed_signs_cancel", E, "Half lognormal and half the negative of the same lognormal.",
            "The true sum is near zero while the sum of absolute values is large: the stress case for sum and mean.",
            mix(vec![(0.5, D::LogNormal(4.0, 1.0)), (0.5, D::Neg(b(D::LogNormal(4.0, 1.0))))])),
        // ---- Wrong-tool demonstrations ----
        all("epoch_millis", W, "Epoch-millisecond timestamps spread evenly over two years from 2023-11-14.",
            "Relative error is the wrong yardstick: 1% of a timestamp is about 200 days.",
            D::Floor(b(D::Uniform(1.7e12, 1.7e12 + 63_072_000_000.0)))),
        all("temperature_celsius", W, "Outdoor temperature in degrees Celsius: normal around 2 with standard deviation 8, to one decimal.",
            "Values cross zero, where an absolute error matters and a relative one means little.",
            D::Quantize(b(D::Normal(2.0, 8.0)), 10.0)),
        all("category_codes", W, "A categorical code from 1 to 12 with Zipf-like weights.",
            "Low-cardinality codes: counting each value exactly is smaller and exact.",
            zipf(12, 1.0)),
    ];
    out.shrink_to_fit();
    out
}

pub fn pairs() -> Vec<Pair> {
    let base_prices = |moved: f64| {
        choice(&[
            (0.20, 4.99),
            (0.50 - moved, 9.99),
            (moved, 10.03),
            (0.30, 19.99),
        ])
    };
    let share = |above: f64| {
        mix(vec![
            (1.0 - above, D::Uniform(1.0, 90.0)),
            (above, D::Uniform(150.0, 300.0)),
        ])
    };
    vec![
        Pair { name: "pair_identical", scenario: "Both arms lognormal with log-scale standard deviation 1.",
            why: "No difference: a test should reject at its nominal rate.",
            a: D::LogNormal(0.0, 1.0), b: D::LogNormal(0.0, 1.0), threshold: 1.0 },
        Pair { name: "pair_identical_normal", scenario: "Both arms normal, mean 100 and standard deviation 15.",
            why: "No difference, on narrow data where many values share a bucket.",
            a: D::Normal(100.0, 15.0), b: D::Normal(100.0, 15.0), threshold: 100.0 },
        Pair { name: "pair_identical_poisson", scenario: "Both arms Poisson with mean 5.",
            why: "No difference, on small whole numbers with heavy ties.",
            a: D::Poisson(5.0), b: D::Poisson(5.0), threshold: 5.0 },
        Pair { name: "pair_lift_1pct", scenario: "Arm B is arm A's lognormal multiplied by 1.01.",
            why: "A 1% multiplicative lift, the size of a typical real effect and of a level-5 bucket.",
            a: D::LogNormal(0.0, 1.0), b: D::Scale(Box::new(D::LogNormal(0.0, 1.0)), 1.01), threshold: 1.0 },
        Pair { name: "pair_wider", scenario: "Arm B has log-scale standard deviation 1.05 against 1.",
            why: "A change in spread with no change in the median: Mann-Whitney should see little, the threshold test should.",
            a: D::LogNormal(0.0, 1.0), b: D::LogNormal(0.0, 1.05), threshold: 3.0 },
        Pair { name: "pair_price_change", scenario: "Four price points; in arm B the price 9.99 becomes 10.03 for 1% of users.",
            why: "9.99 and 10.03 share a bucket at level 5 and are separated at level 8.",
            a: base_prices(0.0), b: base_prices(0.01), threshold: 9.99 },
        Pair { name: "pair_share_above", scenario: "The share of values above 100 is 10.0% in arm A and 10.1% in arm B.",
            why: "The threshold test's own case: a small change in a share.",
            a: share(0.100), b: share(0.101), threshold: 100.0 },
        Pair { name: "pair_poisson_shift", scenario: "Poisson with mean 5.00 in arm A and 5.05 in arm B.",
            why: "A small shift in whole-number data with heavy ties.",
            a: D::Poisson(5.0), b: D::Poisson(5.05), threshold: 5.0 },
        Pair { name: "pair_clustered", scenario: "Both arms are the same clustered-event process: each user has a level and contributes 1 plus Poisson(9) events.",
            why: "No difference, but per-event values are correlated within a user, so a test on events rejects too often.",
            a: D::ClusteredEvents { user_sigma: 1.0, event_sigma: 0.5, mean_extra_events: 9.0 },
            b: D::ClusteredEvents { user_sigma: 1.0, event_sigma: 0.5, mean_extra_events: 9.0 },
            threshold: 1.0 },
    ]
}

fn sizes_json(sizes: &[u64]) -> String {
    format!(
        "[{}]",
        sizes
            .iter()
            .map(|s| s.to_string())
            .collect::<Vec<_>>()
            .join(", ")
    )
}

pub fn json() -> String {
    let mut s = String::from("{\n");
    s.push_str(&format!("  \"catalog_version\": {VERSION},\n"));
    s.push_str("  \"generator\": {\"bits\": \"xoshiro256++\", \"seeding\": \"SplitMix64 from the first 8 bytes (little-endian) of SHA-256(seed_text)\", \"seed_text\": \"eulersketch-benchmarks/<name>/v<version>/<stream>/chunk-<k>\", \"chunk_values\": 1000000, \"math\": \"IEEE 754 arithmetic plus fdlibm 5.3 log and exp\"},\n");
    s.push_str("  \"quantiles\": [0.01, 0.1, 0.5, 0.9, 0.99, 0.999],\n  \"datasets\": [\n");
    let ds = datasets();
    for (i, d) in ds.iter().enumerate() {
        s.push_str(&format!(
            "    {{\"name\": \"{}\", \"version\": {VERSION}, \"family\": \"{}\", \"stream\": \"main\", \"seed_text_chunk_0\": \"{}\", \"sizes\": {}, \"scenario\": \"{}\", \"why\": \"{}\", \"distribution\": {}}}{}\n",
            d.name, d.family, seed_text(d.name, "main", 0), sizes_json(&d.sizes), d.scenario, d.why, d.dist.json(),
            if i + 1 < ds.len() { "," } else { "" }
        ));
    }
    s.push_str("  ],\n  \"pairs\": [\n");
    let ps = pairs();
    for (i, p) in ps.iter().enumerate() {
        s.push_str(&format!(
            "    {{\"name\": \"{}\", \"version\": {VERSION}, \"family\": \"paired\", \"streams\": \"a/main, b/main, a/trial-<t>, b/trial-<t>\", \"sizes_per_arm\": [2000, 20000, 200000, 2000000], \"threshold\": {:?}, \"scenario\": \"{}\", \"why\": \"{}\", \"arm_a\": {}, \"arm_b\": {}}}{}\n",
            p.name, p.threshold, p.scenario, p.why, p.a.json(), p.b.json(),
            if i + 1 < ps.len() { "," } else { "" }
        ));
    }
    s.push_str("  ]\n}\n");
    s
}
