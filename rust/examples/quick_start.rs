// The Rust example of docs/usage/quick-start.md. The page shows the lines between the two
// markers, and docs/check_examples.py fails if the two copies differ. tests/doc_examples.rs runs it.
// docs:begin quick-start
use eulersketch::LadderEulerSketch;

fn main() -> Result<(), eulersketch::Error> {
    let mut sketch = LadderEulerSketch::of_accuracy_level(5)?; // level 5 is about 1%
    for i in 1..=1000 {
        sketch.add(f64::from(i) * 0.5)?; // a double
    }
    sketch.add_i64(42)?; // a whole number, converted exactly
    sketch.add_decimal(1999, 2)?; // 19.99 as an unscaled value and a scale, converted exactly

    let median = sketch.quantile(0.5)?.expect("the sketch is not empty");
    let rank = sketch.rank_bounds(100.0)?.expect("the sketch is not empty");
    println!("{} values, median {}", sketch.count(), median);
    println!("share at or below 100: {} to {}", rank.lower, rank.upper);

    let bytes = sketch.encode(); // the shared byte format
    let text = sketch.to_text(); // the same bytes as one line of Base64
    let other = LadderEulerSketch::decode(&bytes)?;
    sketch.merge(&other)?; // in place
    println!(
        "{} values after the merge, {} bytes, {} characters of text",
        sketch.count(),
        bytes.len(),
        text.len()
    );
    Ok(())
}
// docs:end quick-start
