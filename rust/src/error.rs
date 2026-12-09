use std::fmt;

/// Which rule of the spec's reader reject list a sketch broke.
///
/// A sketch can break several rules at once, and readers may check them in different orders, so
/// the reason is a diagnostic aid, not part of the format.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
#[non_exhaustive]
pub enum MalformedReason {
    /// The version byte is not 1.
    Version,
    /// Flag bit 0, 6 or 7 is set.
    ReservedFlag,
    /// A store code is 3.
    StoreCode,
    /// The scaling factor is 0 or above 32,768.
    FactorRange,
    /// A varint runs past 10 bytes or overflows 64 bits.
    Varint,
    /// A block's width is above 56.
    Width,
    /// The bytes end early, or a store claims more buckets than the bytes left could hold.
    Truncated,
    /// Bytes continue after the last part.
    TrailingBytes,
    /// A present part is empty: zero count 0, n = 0 or k = 0.
    EmptyPart,
    /// A dense store's counts are all 0.
    DenseAllZero,
    /// A count, or the zero count, is 2^56 or more.
    CountLimit,
    /// A bucket index falls outside lo to hi for the sketch's scaling factor.
    IndexRange,
    /// The total count exceeds 2^63 − 1.
    TotalOverflow,
    /// A sketch's text form is not padded standard Base64.
    Text,
}

impl MalformedReason {
    /// The lowercase code used by the conformance suite, such as `index_range`.
    pub fn code(self) -> &'static str {
        match self {
            MalformedReason::Version => "version",
            MalformedReason::ReservedFlag => "reserved_flag",
            MalformedReason::StoreCode => "store_code",
            MalformedReason::FactorRange => "factor_range",
            MalformedReason::Varint => "varint",
            MalformedReason::Width => "width",
            MalformedReason::Truncated => "truncated",
            MalformedReason::TrailingBytes => "trailing_bytes",
            MalformedReason::EmptyPart => "empty_part",
            MalformedReason::DenseAllZero => "dense_all_zero",
            MalformedReason::CountLimit => "count_limit",
            MalformedReason::IndexRange => "index_range",
            MalformedReason::TotalOverflow => "total_overflow",
            MalformedReason::Text => "text",
        }
    }

    fn describe(self) -> &'static str {
        match self {
            MalformedReason::Version => "the version byte is not 1",
            MalformedReason::ReservedFlag => "a reserved flag bit is set",
            MalformedReason::StoreCode => "store code 3 is reserved",
            MalformedReason::FactorRange => "the scaling factor is not from 1 to 32768",
            MalformedReason::Varint => "a varint runs past 10 bytes or overflows 64 bits",
            MalformedReason::Width => "a block width is above 56",
            MalformedReason::Truncated => "the bytes end early",
            MalformedReason::TrailingBytes => "bytes continue after the last part",
            MalformedReason::EmptyPart => "a present part is empty",
            MalformedReason::DenseAllZero => "a dense store's counts are all 0",
            MalformedReason::CountLimit => "a count is 2^56 or more",
            MalformedReason::IndexRange => "a bucket index is outside the valid range",
            MalformedReason::TotalOverflow => "the total count exceeds 2^63 - 1",
            MalformedReason::Text => "the text is not padded standard Base64",
        }
    }
}

/// Every way an EulerSketch operation can fail.
#[derive(Clone, Debug, PartialEq)]
#[non_exhaustive]
pub enum Error {
    /// A scaling factor m outside 1 to 32,768.
    InvalidScalingFactor(u32),
    /// An accuracy level outside 1 to 16. A level is not a scaling factor: level L means
    /// m = 2^(L − 1).
    InvalidAccuracyLevel(i64),
    /// A requested accuracy that is NaN, 0 or less, 1 or more, or finer than the finest sketch
    /// allowed. The request is never clamped.
    InvalidAccuracy(f64),
    /// A quantile that is NaN or outside 0 to 1.
    InvalidQuantile(f64),
    /// A merge, a subtraction or a two-sample test of two scaling factors where neither is a
    /// whole multiple of the other.
    IncompatibleFactors(u32, u32),
    /// A bucket count, or the zero count, would reach 2^56. The sketch is left unchanged.
    CountLimit,
    /// The total count would exceed 2^63 − 1. The sketch is left unchanged.
    TotalOverflow,
    /// Bytes or text that are not a well-formed EulerSketch v1 sketch.
    Malformed(MalformedReason),
    /// A well-formed sketch whose scaling factor is not a power of two, where a ladder sketch
    /// was asked for.
    NotOnLadder(u32),
    /// Text that does not spell a decimal number.
    InvalidDecimal,
    /// A NaN where a value or a threshold was asked for.
    InvalidValue,
    /// A low threshold above the high threshold.
    InvalidRange(f64, f64),
    /// A sum, or one of its bounds, too large for a double.
    SumTooLarge,
    /// A subtraction that would take a count below zero: the sketch taken out was not part of
    /// the other. The sketch is left unchanged.
    NegativeCount,
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Error::InvalidScalingFactor(m) => {
                write!(f, "scaling factor must be from 1 to 32768, got {m}")
            }
            Error::InvalidAccuracyLevel(level) => write!(
                f,
                "accuracy level must be a whole number from 1 to 16, got {level} \
                 (a level is not a scaling factor: level L means m = 2^(L - 1))"
            ),
            Error::InvalidAccuracy(a) => write!(
                f,
                "relative accuracy must be above 0, below 1 and no finer than the finest \
                 sketch allowed (about 0.0000049), got {a}"
            ),
            Error::InvalidQuantile(q) => write!(f, "quantile must be from 0 to 1, got {q}"),
            Error::IncompatibleFactors(a, b) => write!(
                f,
                "cannot combine scaling factors {a} and {b}: neither divides the other"
            ),
            Error::CountLimit => write!(f, "a bucket count would reach 2^56"),
            Error::TotalOverflow => write!(f, "the total count would exceed 2^63 - 1"),
            Error::Malformed(reason) => write!(f, "malformed sketch: {}", reason.describe()),
            Error::NotOnLadder(m) => write!(
                f,
                "a ladder sketch needs a scaling factor that is a power of two, got {m}"
            ),
            Error::InvalidDecimal => write!(f, "the text does not spell a decimal number"),
            Error::InvalidValue => write!(f, "a value or threshold must not be NaN"),
            Error::InvalidRange(low, high) => {
                write!(f, "low must not be above high, got {low} and {high}")
            }
            Error::SumTooLarge => write!(f, "the sum is too large for a double"),
            Error::NegativeCount => write!(f, "a count would go below zero"),
        }
    }
}

impl std::error::Error for Error {}

pub(crate) fn malformed(reason: MalformedReason) -> Error {
    Error::Malformed(reason)
}
