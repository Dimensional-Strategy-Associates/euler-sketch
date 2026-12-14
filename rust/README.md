# EulerSketch for Rust

The Rust port of the EulerSketch core: a relative-error quantile sketch with exact merges and the same byte format as every other implementation. It is the base of the Python bindings and the PostgreSQL extension.

New to EulerSketch? The [usage guide](../docs/USAGE.md) says when to use it and how, with [recipes for common cases](../docs/patterns/README.md). This README covers this implementation only.

The crate is named `eulersketch`. It is not on crates.io yet: depend on it from this repository, as [Getting the files](../docs/usage/quick-start.md#getting-the-files) shows. It has no dependencies, at run time or for its tests, and needs Rust 1.85 or later.

<!-- example: rust/tests/doc_examples.rs#readme -->
```rust
use eulersketch::LadderEulerSketch;

let mut sketch = LadderEulerSketch::of_accuracy_level(5)?; // about 1%
for latency in latencies {
    sketch.add(latency)?;
}
sketch.add_i64(42)?; // whole numbers, without an engine's cast
sketch.add_decimal(1999, 2)?; // 19.99, as an unscaled value and a scale
let median = sketch.quantile(0.5)?; // None for an empty sketch

let bytes = sketch.encode(); // the shared byte format
let text = sketch.to_text(); // the same sketch as one line of Base64
let other = LadderEulerSketch::decode(&bytes)?;
sketch.merge(&other)?;
```

## Accuracy levels

A sketch is built at an accuracy level from 1 to 16. Each level is twice as accurate as the one before, and any two levels merge. Level 5, about 1%, is the default.

| Accuracy level | Relative error | Accuracy level | Relative error |
| --- | --- | --- | --- |
| 1 | about 16% | 9 | about 0.0625% |
| 2 | about 8% | 10 | about 0.031% |
| 3 | about 4% | 11 | about 0.016% |
| 4 | about 2% | 12 | about 0.0078% |
| 5 (default) | about 1% | 13 | about 0.0039% |
| 6 | about 0.5% | 14 | about 0.002% |
| 7 | about 0.25% | 15 | about 0.001% |
| 8 | about 0.125% | 16 | about 0.0005% |

An accuracy level is not the scaling factor m that a sketch's bytes store. Level L means m = 2^(L − 1), so level 16 is the finest level, about 0.0005%, while the scaling factor 16 is level 5. `LadderEulerSketch` takes only levels. `EulerSketch::new` is the one place that takes a scaling factor.

## What is in the crate

| Item | Role |
| --- | --- |
| `LadderEulerSketch` | The type most users want. Created from an accuracy level, 1 to 16, so any two of its sketches merge. |
| `EulerSketch` | The general sketch: any whole scaling factor m from 1 to 32,768. Add, merge, subtract, quantile, bounds, sum and mean, two-sample tests, encode, decode. |
| `RankBounds`, `CountBounds`, `QuantileWithBounds`, `ValueWithBounds` | Results of `rank_bounds`, `count_between_bounds`, `quantile_with_bounds`, `sum_with_bounds` and `mean_with_bounds`: certain bounds, rounded outward. `sum` and `mean` return the estimate alone. |
| `MannWhitney`, `ThresholdTest` | Results of `mann_whitney` and `threshold_test`, the two-sample tests. Their `p_value` is `None` where the test has none. |
| `convert` | Whole numbers and decimals to the nearest double, ties to even, behind `add_i64`, `add_decimal` and `add_decimal_str`. |
| `fdlibm` | Line-for-line ports of fdlibm 5.3's `log` and `exp`, the functions behind Java's `StrictMath`, and of its `erfc`, behind the p-values. |
| `Error`, `MalformedReason` | Every failure, and which rule of the specification a rejected sketch broke. |

Differences from the Java reference that a Rust user will notice:

- Operations that can fail return `Result`. That includes `add`, which fails only when a bucket would pass the format's limit of 2^56 − 1 values.
- `quantile` returns `Result<Option<f64>, Error>`: an error for a q outside 0 to 1, and `None` for an empty sketch.
- `add_decimal` takes an `i128`, which holds every decimal of up to 38 digits. `add_decimal_str` takes text of any length, for types such as PostgreSQL's `numeric`.
- `LadderEulerSketch` wraps an `EulerSketch`, since Rust has no subclasses. `as_sketch`, `into_sketch` and `TryFrom` convert between them.

## Bit-for-bit agreement

Every implementation must produce identical bytes and identical quantiles. Three rules in this crate keep that true:

- All sketch arithmetic uses the crate's own `fdlibm::log` and `fdlibm::exp`. `f64::ln`, `f64::exp` and `f64::powf` call the platform's math library, which can differ in the last bit.
- Nothing uses `f64::mul_add`. Rust never fuses a multiply and an add on its own, and continuous integration runs the tests on ARM64, where the fused instruction exists.
- The target must do plain IEEE 754 double arithmetic. Every 64-bit target and WebAssembly do. A 32-bit x86 target built without SSE2 does not, and is not supported.

## Testing

```console
cargo test
```

This runs the unit tests, every case of the shared suite in `../conformance/v1/` in both directions, and tests that feed several hundred thousand damaged sketches to the decoder. `cargo test -- --nocapture` prints the number of conformance cases run, which must match the other implementations.

To check the crate against the Java reference on random inputs, let Rust write cases with the results it computed and let the reference's runner check them:

```console
cargo run --release --example random_cases -- /tmp/random-cases 1 2000
mvn -pl java test -Dtest=ConformanceTest -Dconformance.extraDir=/tmp/random-cases
```

The second command runs from the repository root. The arguments after the directory are a seed and a number of rounds; 2,000 rounds write about 100,000 cases. Continuous integration does this on every pull request with a new seed.

See [`docs/SPEC.md`](../docs/SPEC.md) for the format and the math, and [`docs/CONFORMANCE.md`](../docs/CONFORMANCE.md) for the suite. Licensed under Apache 2.0 (see `LICENSE` at the repository root).
