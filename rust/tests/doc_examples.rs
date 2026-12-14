//! Runs the documentation's Rust examples, so the pages cannot drift from the crate.

// The quick-start example is a whole program; its `main` becomes an ordinary function here.
include!("../examples/quick_start.rs");

#[test]
fn the_quick_start_example_runs() {
    main().expect("the quick-start example failed");
}

// The example of rust/README.md. The page shows the lines between the two markers, and
// docs/check_examples.py fails if the two copies differ.
fn readme(
    latencies: Vec<f64>,
) -> Result<(LadderEulerSketch, Option<f64>, String), eulersketch::Error> {
    // docs:begin readme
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
    // docs:end readme
    Ok((sketch, median, text))
}

#[test]
fn the_readme_example_runs() {
    let latencies: Vec<f64> = (0..1000).map(|i| 20.0 + f64::from(i) * 0.5).collect();
    let (sketch, median, text) = readme(latencies).expect("the README example failed");
    // The example merges the sketch with a decoded copy of itself.
    assert_eq!(sketch.count(), 2004);
    let median = median.expect("the sketch is not empty");
    assert!((median - 269.0).abs() <= 0.01 * 269.0 + 0.5, "{median}");
    assert_eq!(
        LadderEulerSketch::from_text(&text)
            .expect("valid text")
            .count(),
        1002
    );
}
