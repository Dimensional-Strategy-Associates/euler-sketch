//! EulerSketch for PostgreSQL: the `eulersketch` column type and the twenty-two `euler_sketch_` and
//! `euler_approx_` SQL functions of `docs/SPEC.md`, section "Engine integration".
//!
//! This crate is glue only. Every byte of sketch arithmetic, the numeric conversions and the text
//! form live in the core crate in `../rust`; nothing here computes a bucket, parses a number or
//! reads a varint.
//!
//! The SQL is written by hand in `sql/eulersketch.sql`, so the function signatures, strictness,
//! parallel safety and the aggregates' combine functions are all in one readable file. The Rust
//! functions below are therefore declared with `sql = false`, and take and return a sketch as the
//! `bytea` it is stored as: an `eulersketch` value has the same bytes on disk as a `bytea`.

use eulersketch_core::{Error, EulerSketch};
use pgrx::prelude::*;
use pgrx::{Array, Internal};
use std::ffi::{CStr, CString};

mod aggregate;
mod analysis;

pgrx::pg_module_magic!(name, version);

pgrx::extension_sql_file!("../sql/eulersketch.sql", name = "eulersketch");

/// Ends the query with `error`. The message ends with the conformance suite's name for the
/// category in brackets, such as `(malformed_sketch)`, as the other engine plugins do.
pub(crate) fn fail(error: Error) -> ! {
    let (sqlstate, code) = match &error {
        Error::Malformed(eulersketch_core::MalformedReason::Text) => (
            PgSqlErrorCode::ERRCODE_INVALID_TEXT_REPRESENTATION,
            "malformed_sketch",
        ),
        Error::Malformed(_) => (
            PgSqlErrorCode::ERRCODE_INVALID_BINARY_REPRESENTATION,
            "malformed_sketch",
        ),
        Error::InvalidQuantile(_) => (
            PgSqlErrorCode::ERRCODE_INVALID_PARAMETER_VALUE,
            "invalid_quantile",
        ),
        Error::InvalidAccuracyLevel(_) => (
            PgSqlErrorCode::ERRCODE_INVALID_PARAMETER_VALUE,
            "invalid_accuracy_level",
        ),
        Error::IncompatibleFactors(_, _) => (
            PgSqlErrorCode::ERRCODE_DATA_EXCEPTION,
            "incompatible_factors",
        ),
        Error::CountLimit => (
            PgSqlErrorCode::ERRCODE_NUMERIC_VALUE_OUT_OF_RANGE,
            "count_limit",
        ),
        Error::TotalOverflow => (
            PgSqlErrorCode::ERRCODE_NUMERIC_VALUE_OUT_OF_RANGE,
            "total_overflow",
        ),
        Error::InvalidValue => (
            PgSqlErrorCode::ERRCODE_INVALID_PARAMETER_VALUE,
            "invalid_value",
        ),
        Error::InvalidRange(_, _) => (
            PgSqlErrorCode::ERRCODE_INVALID_PARAMETER_VALUE,
            "invalid_range",
        ),
        Error::SumTooLarge => (
            PgSqlErrorCode::ERRCODE_NUMERIC_VALUE_OUT_OF_RANGE,
            "sum_too_large",
        ),
        Error::NegativeCount => (PgSqlErrorCode::ERRCODE_DATA_EXCEPTION, "negative_count"),
        // The functions here never ask the core for anything that fails another way.
        _ => (PgSqlErrorCode::ERRCODE_INTERNAL_ERROR, "internal"),
    };
    fail_with(sqlstate, code, &error.to_string())
}

/// Ends the query with a message of this plugin's own, in the same shape as [`fail`].
pub(crate) fn fail_with(sqlstate: PgSqlErrorCode, code: &str, message: &str) -> ! {
    ereport!(
        PgLogLevel::ERROR,
        sqlstate,
        format!("eulersketch: {message} ({code})")
    );
    unreachable!()
}

/// Reads a sketch argument, or ends the query if a reader must reject its bytes.
pub(crate) fn decode(bytes: &[u8]) -> EulerSketch {
    EulerSketch::decode(bytes).unwrap_or_else(|e| fail(e))
}

fn from_text(text: &str) -> Vec<u8> {
    EulerSketch::from_text(text)
        .unwrap_or_else(|e| fail(e))
        .encode()
}

// ---------------------------------------------------------------------------------------------
// The eulersketch type: text input and output, binary input and output, and the cast from bytea.
// Every way in checks the bytes and stores them in canonical form, so a stored value is always a
// valid sketch.
// ---------------------------------------------------------------------------------------------

/// Type input: the spec's text form, Base64.
#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn eulersketch_in(input: &CStr) -> Vec<u8> {
    match input.to_str() {
        Ok(text) => from_text(text),
        Err(_) => fail(Error::Malformed(eulersketch_core::MalformedReason::Text)),
    }
}

/// Type output: Base64 on one line.
#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn eulersketch_out(sketch: &[u8]) -> CString {
    CString::new(decode(sketch).to_text()).expect("Base64 has no NUL")
}

/// Binary input, as used by `COPY ... (FORMAT binary)` and binary-mode clients: the sketch bytes.
#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn eulersketch_recv(message: Internal) -> Vec<u8> {
    let buffer = message
        .unwrap()
        .map(|datum| datum.cast_mut_ptr::<pg_sys::StringInfoData>())
        .filter(|pointer| !pointer.is_null())
        .unwrap_or_else(|| {
            fail_with(
                PgSqlErrorCode::ERRCODE_INTERNAL_ERROR,
                "internal",
                "no message to read",
            )
        });
    // SAFETY: PostgreSQL passes a receive function a valid StringInfo whose unread bytes run from
    // `cursor` to `len`. They are copied before anything else can touch the buffer.
    let bytes = unsafe {
        let start = (*buffer).cursor as usize;
        let end = (*buffer).len as usize;
        let bytes = std::slice::from_raw_parts((*buffer).data.cast::<u8>().add(start), end - start)
            .to_vec();
        (*buffer).cursor = (*buffer).len;
        bytes
    };
    decode(&bytes).encode()
}

/// Binary output: the sketch bytes.
#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn eulersketch_send(sketch: &[u8]) -> Vec<u8> {
    sketch.to_vec()
}

/// The cast from `bytea`: checks the bytes and stores them in canonical form.
#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn eulersketch_from_bytea(bytes: &[u8]) -> Vec<u8> {
    decode(bytes).encode()
}

/// Ends the query if the array in argument `index` has more than one dimension. A result has its
/// input's length and order, which only means something for a plain list.
///
/// # Safety
///
/// Argument `index` of `fcinfo` must be a non-NULL array.
pub(crate) unsafe fn check_one_dimensional(fcinfo: pg_sys::FunctionCallInfo, index: usize) {
    // SAFETY: the caller says the argument is a non-NULL array, and detoasting one gives a valid
    // ArrayType header.
    let dimensions = unsafe {
        let datum = pgrx::pg_get_nullable_datum(fcinfo, index).value;
        (*pg_sys::pg_detoast_datum(datum.cast_mut_ptr()).cast::<pg_sys::ArrayType>()).ndim
    };
    if dimensions > 1 {
        fail_with(
            PgSqlErrorCode::ERRCODE_ARRAY_ELEMENT_ERROR,
            "invalid_quantile",
            "the quantiles must be a one-dimensional array",
        );
    }
}

// ---------------------------------------------------------------------------------------------
// The eight scalar functions. All are STRICT in SQL, so a NULL argument gives NULL before any of
// this code runs.
// ---------------------------------------------------------------------------------------------

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_merge(a: &[u8], b: &[u8]) -> Vec<u8> {
    let mut merged = decode(a);
    merged.merge(&decode(b)).unwrap_or_else(|e| fail(e));
    merged.encode()
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_quantile(sketch: &[u8], q: f64) -> Option<f64> {
    decode(sketch).quantile(q).unwrap_or_else(|e| fail(e))
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_quantiles(
    sketch: &[u8],
    qs: Array<f64>,
    fcinfo: pg_sys::FunctionCallInfo,
) -> Vec<Option<f64>> {
    // SAFETY: argument 1 is a non-NULL array, since the function is STRICT.
    unsafe { check_one_dimensional(fcinfo, 1) };
    let sketch = decode(sketch);
    // The core answers a list of quantiles in one walk and knows nothing of NULL, so the NULL
    // elements step aside and come back in their own positions.
    let elements: Vec<Option<f64>> = qs.iter().collect();
    let asked: Vec<f64> = elements.iter().flatten().copied().collect();
    let mut answers = sketch
        .quantiles(&asked)
        .unwrap_or_else(|e| fail(e))
        .into_iter();
    elements
        .iter()
        .map(|element| element.and_then(|_| answers.next().expect("one answer per q")))
        .collect()
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_count(sketch: &[u8]) -> i64 {
    // The format caps a sketch's total at 2^63 - 1, so this never wraps.
    decode(sketch).count() as i64
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_accuracy(sketch: &[u8]) -> f64 {
    decode(sketch).relative_accuracy()
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_accuracy_level(sketch: &[u8]) -> Option<i32> {
    decode(sketch).accuracy_level().map(|level| level as i32)
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_to_text(sketch: &[u8]) -> String {
    decode(sketch).to_text()
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_from_text(text: &str) -> Vec<u8> {
    from_text(text)
}
