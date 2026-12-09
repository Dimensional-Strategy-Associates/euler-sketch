//! Runs the documentation's Rust example, so the page cannot drift from the crate.

// The example is a whole program; its `main` becomes an ordinary function here.
include!("../examples/quick_start.rs");

#[test]
fn the_quick_start_example_runs() {
    main().expect("the quick-start example failed");
}
