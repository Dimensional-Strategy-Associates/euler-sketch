use crate::error::Error;
use crate::sketch::{accuracy_of, EulerSketch};

/// An [`EulerSketch`] on the ladder of accuracy levels, the type most users want. It is created
/// from an *accuracy level*, a whole number from 1 to 16, never from a scaling factor. Each
/// level is twice as accurate as the one before:
///
/// | Accuracy level | Relative error | Accuracy level | Relative error |
/// | --- | --- | --- | --- |
/// | 1 | about 16% | 9 | about 0.0625% |
/// | 2 | about 8% | 10 | about 0.031% |
/// | 3 | about 4% | 11 | about 0.016% |
/// | 4 | about 2% | 12 | about 0.0078% |
/// | 5 (default) | about 1% | 13 | about 0.0039% |
/// | 6 | about 0.5% | 14 | about 0.002% |
/// | 7 | about 0.25% | 15 | about 0.001% |
/// | 8 | about 0.125% | 16 | about 0.0005% |
///
/// The level is not the scaling factor m that the bytes store: level L means m = 2^(L − 1), so
/// the default level 5 is m = 16, and level 16 is the finest level, not m = 16. Every level's
/// factor divides the next one's, so any two ladder sketches merge, and the result takes the
/// coarser (lower) level.
///
/// ```
/// use eulersketch::LadderEulerSketch;
///
/// let mut sketch = LadderEulerSketch::of_accuracy_level(5)?; // about 1%
/// for latency in [12.5, 14.0, 13.2, 250.0] {
///     sketch.add(latency)?;
/// }
/// let median = sketch.quantile(0.5)?.expect("the sketch is not empty");
/// assert!((median - 13.2).abs() <= 0.01 * 13.2);
///
/// let bytes = sketch.encode(); // the shared byte format
/// let other = LadderEulerSketch::decode(&bytes)?;
/// sketch.merge(&other)?;
/// assert_eq!(sketch.count(), 8);
/// # Ok::<(), eulersketch::Error>(())
/// ```
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct LadderEulerSketch {
    inner: EulerSketch,
}

impl LadderEulerSketch {
    /// The lowest (coarsest) accuracy level, 1 (about 16%).
    pub const MIN_ACCURACY_LEVEL: u32 = 1;
    /// The highest (finest) accuracy level, 16 (about 0.0005%).
    pub const MAX_ACCURACY_LEVEL: u32 = 16;
    /// Level 5: m = 16, about 1% relative accuracy.
    pub const DEFAULT_ACCURACY_LEVEL: u32 = 5;

    /// Creates an empty sketch at the default accuracy level, 5 (about 1%).
    pub fn new() -> LadderEulerSketch {
        Self::of_accuracy_level(Self::DEFAULT_ACCURACY_LEVEL).expect("the default level is valid")
    }

    /// Creates an empty sketch at an accuracy level: a whole number from 1 (about 16%) to 16
    /// (about 0.0005%), where 5 is about 1%. The level is not a scaling factor.
    ///
    /// Fails if the level is outside 1 to 16.
    pub fn of_accuracy_level(accuracy_level: u32) -> Result<LadderEulerSketch, Error> {
        let inner = EulerSketch::new(Self::scaling_factor_of_level(accuracy_level)?)?;
        Ok(LadderEulerSketch { inner })
    }

    /// The scaling factor m of an accuracy level: 2^(level − 1).
    ///
    /// Fails if the level is outside 1 to 16.
    pub fn scaling_factor_of_level(accuracy_level: u32) -> Result<u32, Error> {
        if !(Self::MIN_ACCURACY_LEVEL..=Self::MAX_ACCURACY_LEVEL).contains(&accuracy_level) {
            return Err(Error::InvalidAccuracyLevel(accuracy_level as i64));
        }
        Ok(1 << (accuracy_level - 1))
    }

    /// The relative accuracy α of an accuracy level, by the spec's exact steps.
    ///
    /// Fails if the level is outside 1 to 16.
    pub fn accuracy_of_level(accuracy_level: u32) -> Result<f64, Error> {
        Ok(accuracy_of(Self::scaling_factor_of_level(accuracy_level)?))
    }

    /// The lowest (coarsest) accuracy level that is at least as accurate as `relative_accuracy`.
    ///
    /// Fails if α is NaN, 0 or less, or 1 or more, or finer than level 16.
    pub fn accuracy_level_for(relative_accuracy: f64) -> Result<u32, Error> {
        // The smallest allowed m is at most 32,768, so the next power of two up is too.
        let m = EulerSketch::scaling_factor_for(relative_accuracy)?;
        Ok(m.next_power_of_two().trailing_zeros() + 1)
    }

    /// Creates an empty sketch at the lowest accuracy level that is at least as accurate as
    /// `relative_accuracy`.
    pub fn for_accuracy(relative_accuracy: f64) -> Result<LadderEulerSketch, Error> {
        Self::of_accuracy_level(Self::accuracy_level_for(relative_accuracy)?)
    }

    /// This sketch's accuracy level, 1 to 16. A merge with a coarser sketch lowers it.
    pub fn accuracy_level(&self) -> u32 {
        self.inner.scaling_factor().trailing_zeros() + 1
    }

    /// The relative accuracy α of this sketch's level.
    pub fn relative_accuracy(&self) -> f64 {
        self.inner.relative_accuracy()
    }

    /// The total number of values counted.
    pub fn count(&self) -> u64 {
        self.inner.count()
    }

    /// Whether the sketch holds no values.
    pub fn is_empty(&self) -> bool {
        self.inner.is_empty()
    }

    /// Adds one value; see [`EulerSketch::add`].
    #[inline]
    pub fn add(&mut self, value: f64) -> Result<(), Error> {
        self.inner.add(value)
    }

    /// Adds a value `count` times; see [`EulerSketch::add_n`].
    pub fn add_n(&mut self, value: f64, count: u64) -> Result<(), Error> {
        self.inner.add_n(value, count)
    }

    /// Adds one whole number; see [`EulerSketch::add_i64`].
    pub fn add_i64(&mut self, value: i64) -> Result<(), Error> {
        self.inner.add_i64(value)
    }

    /// Adds one decimal, `unscaled × 10^(−scale)`; see [`EulerSketch::add_decimal`].
    pub fn add_decimal(&mut self, unscaled: i128, scale: i32) -> Result<(), Error> {
        self.inner.add_decimal(unscaled, scale)
    }

    /// Adds one decimal given as text; see [`EulerSketch::add_decimal_str`].
    pub fn add_decimal_str(&mut self, text: &str) -> Result<(), Error> {
        self.inner.add_decimal_str(text)
    }

    /// Merges `other` into this sketch. Any two ladder sketches merge, and the result takes the
    /// coarser (lower) accuracy level. `other` is not modified.
    ///
    /// Fails, leaving this sketch unchanged, if a count would reach 2^56 or the total would
    /// exceed 2^63 − 1.
    pub fn merge(&mut self, other: &LadderEulerSketch) -> Result<(), Error> {
        self.inner.merge(&other.inner)
    }

    /// The value at quantile q, or `None` for a sketch with no values; see
    /// [`EulerSketch::quantile`].
    pub fn quantile(&self, q: f64) -> Result<Option<f64>, Error> {
        self.inner.quantile(q)
    }

    /// The values at several quantiles; see [`EulerSketch::quantiles`].
    pub fn quantiles(&self, qs: &[f64]) -> Result<Vec<Option<f64>>, Error> {
        self.inner.quantiles(qs)
    }

    /// Encodes this sketch in its canonical byte form.
    pub fn encode(&self) -> Vec<u8> {
        self.inner.encode()
    }

    /// Decodes a sketch whose scaling factor is on the ladder.
    ///
    /// Fails with [`Error::Malformed`] if the bytes are not a well-formed sketch, and with
    /// [`Error::NotOnLadder`] if the sketch is well-formed but its factor is not a power of two.
    pub fn decode(bytes: &[u8]) -> Result<LadderEulerSketch, Error> {
        LadderEulerSketch::try_from(EulerSketch::decode(bytes)?)
    }

    /// This sketch's text form: the canonical bytes in standard Base64 with padding, on one
    /// line.
    pub fn to_text(&self) -> String {
        self.inner.to_text()
    }

    /// Reads a ladder sketch from its text form; see [`EulerSketch::from_text`].
    ///
    /// Fails as [`LadderEulerSketch::decode`] does, and also if the text is not Base64.
    pub fn from_text(text: &str) -> Result<LadderEulerSketch, Error> {
        LadderEulerSketch::try_from(EulerSketch::from_text(text)?)
    }

    /// This sketch as a general [`EulerSketch`], for example to merge it into one.
    pub fn as_sketch(&self) -> &EulerSketch {
        &self.inner
    }

    /// Converts this sketch into a general [`EulerSketch`].
    pub fn into_sketch(self) -> EulerSketch {
        self.inner
    }
}

impl Default for LadderEulerSketch {
    /// An empty sketch at the default accuracy level, 5 (about 1%).
    fn default() -> LadderEulerSketch {
        LadderEulerSketch::new()
    }
}

impl TryFrom<EulerSketch> for LadderEulerSketch {
    type Error = Error;

    /// Accepts a sketch whose scaling factor is a power of two; fails with
    /// [`Error::NotOnLadder`] for any other.
    fn try_from(sketch: EulerSketch) -> Result<LadderEulerSketch, Error> {
        if sketch.accuracy_level().is_none() {
            return Err(Error::NotOnLadder(sketch.scaling_factor()));
        }
        Ok(LadderEulerSketch { inner: sketch })
    }
}

impl From<LadderEulerSketch> for EulerSketch {
    fn from(sketch: LadderEulerSketch) -> EulerSketch {
        sketch.inner
    }
}
