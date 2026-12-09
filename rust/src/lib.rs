//! EulerSketch: a relative-error quantile sketch with exact merges and one compact byte format
//! shared by every implementation.
//!
//! A sketch answers quantile queries such as the median with a guaranteed relative error on the
//! returned value, merges exactly, and encodes to the same bytes in Java, Rust, Python, Spark,
//! Trino and PostgreSQL. The format, the math and the rules this crate follows are in
//! `docs/SPEC.md` of the repository.
//!
//! [`LadderEulerSketch`] is the type most users want. It is created from an *accuracy level*, a
//! whole number from 1 to 16 where level 5 (about 1%) is the default, and any two of its
//! sketches merge. [`EulerSketch`] is the general type, which takes any whole scaling factor.
//!
//! ```
//! use eulersketch::LadderEulerSketch;
//!
//! let mut sketch = LadderEulerSketch::of_accuracy_level(5)?; // about 1%
//! sketch.add(12.5)?;
//! sketch.add_i64(42)?;
//! sketch.add_decimal(1999, 2)?; // 19.99
//! let median = sketch.quantile(0.5)?;
//! assert!(median.is_some());
//!
//! let text = sketch.to_text(); // one line of Base64
//! assert_eq!(LadderEulerSketch::from_text(&text)?, sketch);
//! # Ok::<(), eulersketch::Error>(())
//! ```
//!
//! # Accuracy level, accuracy and scaling factor
//!
//! Three terms name one thing, a sketch's maximum relative error:
//!
//! - The **accuracy level** is a whole number from 1 to 16, and is what users choose. Level L
//!   means m = 2^(L − 1).
//! - The **accuracy** is the relative error α as a number, such as 0.01.
//! - The **scaling factor** m, from 1 to 32,768, is what the bytes store.
//!
//! A level is not a scaling factor: level 16 is the finest level, about 0.0005%, while the
//! scaling factor 16 is level 5, about 1%.
//!
//! # No dependencies
//!
//! The crate uses only the standard library, and it carries its own port of fdlibm's `log` and
//! `exp` in [`fdlibm`], because the platform's math library can differ in the last bit.

#![warn(missing_docs)]

mod codec;
pub mod convert;
mod error;
mod exact;
pub mod fdlibm;
mod ladder;
mod sketch;
mod store;
mod text;

pub use error::{Error, MalformedReason};
pub use ladder::LadderEulerSketch;
pub use sketch::{
    CountBounds, EulerSketch, MannWhitney, QuantileWithBounds, RankBounds, ThresholdTest,
    ValueWithBounds,
};
