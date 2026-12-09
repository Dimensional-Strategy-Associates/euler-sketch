//! The ten scalar functions that read more from a sketch than a quantile: bounds on ranks, counts
//! and quantiles, the estimated sum and mean, subtraction and the two-sample tests.
//!
//! A result with several fields is a row, declared in `sql/eulersketch.sql` as the function's OUT
//! parameters under the spec's field names. The row is built here from the row type PostgreSQL
//! says the call returns, so the names and types are written once, in the SQL.

use crate::{decode, fail, fail_with};
use eulersketch_core::ValueWithBounds;
use pgrx::callconv::{BoxRet, FcInfo};
use pgrx::pgrx_sql_entity_graph::metadata::{
    ArgumentError, ReturnsError, ReturnsRef, SqlMappingRef, SqlTranslatable, TypeOrigin,
};
use pgrx::prelude::*;

/// A finished result row, ready to hand back to PostgreSQL.
struct Row(pg_sys::Datum);

// SAFETY: a Row is only made by `row`, from a tuple formed for the calling function's own result
// type and allocated in the call's memory context, which is what PostgreSQL expects back.
unsafe impl BoxRet for Row {
    unsafe fn box_into<'fcx>(self, fcinfo: &mut FcInfo<'fcx>) -> pgrx::datum::Datum<'fcx> {
        // SAFETY: as above; the caller returns this datum from the function.
        unsafe { fcinfo.return_raw_datum(self.0) }
    }
}

// The SQL is hand-written and every function is declared with `sql = false`, so this only tells
// pgrx's bookkeeping that the type is a row and is never an argument.
unsafe impl SqlTranslatable for Row {
    const TYPE_IDENT: &'static str = pgrx::pgrx_resolved_type!(Row);
    const TYPE_ORIGIN: TypeOrigin = TypeOrigin::External;
    const ARGUMENT_SQL: Result<SqlMappingRef, ArgumentError> =
        Err(ArgumentError::NotValidAsArgument("Row"));
    const RETURN_SQL: Result<ReturnsRef, ReturnsError> =
        Ok(ReturnsRef::One(SqlMappingRef::literal("record")));
}

/// One field of a result row; `None` is a NULL field.
type Field = Option<pg_sys::Datum>;

fn double(value: f64) -> Field {
    value.into_datum()
}

/// A count as a `bigint`. The format caps a sketch's total at 2^63 - 1, so this never wraps.
fn whole(value: u64) -> Field {
    (value as i64).into_datum()
}

/// The row this call returns, with these fields in the order of its OUT parameters.
fn row(fcinfo: pg_sys::FunctionCallInfo, fields: &[Field]) -> Row {
    let broken = || -> ! {
        fail_with(
            PgSqlErrorCode::ERRCODE_INTERNAL_ERROR,
            "internal",
            "the function is not declared with the row type it returns",
        )
    };
    let mut values: Vec<pg_sys::Datum> = fields
        .iter()
        .map(|field| field.unwrap_or(pg_sys::Datum::from(0usize)))
        .collect();
    let mut nulls: Vec<bool> = fields.iter().map(Option::is_none).collect();
    // SAFETY: `fcinfo` is the live call frame. The descriptor PostgreSQL returns for it describes
    // the OUT parameters, and it is checked to have exactly as many columns as there are fields
    // before a tuple is formed from the two arrays.
    unsafe {
        let mut descriptor: pg_sys::TupleDesc = std::ptr::null_mut();
        let class = pg_sys::get_call_result_type(fcinfo, std::ptr::null_mut(), &mut descriptor);
        if class != pg_sys::TypeFuncClass::TYPEFUNC_COMPOSITE || descriptor.is_null() {
            broken();
        }
        if (*descriptor).natts as usize != fields.len() {
            broken();
        }
        let descriptor = pg_sys::BlessTupleDesc(descriptor);
        let tuple = pg_sys::heap_form_tuple(descriptor, values.as_mut_ptr(), nulls.as_mut_ptr());
        Row(pg_sys::HeapTupleHeaderGetDatum((*tuple).t_data))
    }
}

fn value_with_bounds(fcinfo: pg_sys::FunctionCallInfo, result: ValueWithBounds) -> Row {
    row(
        fcinfo,
        &[
            double(result.value),
            double(result.lower),
            double(result.upper),
        ],
    )
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_rank_bounds(
    sketch: &[u8],
    value: f64,
    fcinfo: pg_sys::FunctionCallInfo,
) -> Option<Row> {
    let bounds = decode(sketch)
        .rank_bounds(value)
        .unwrap_or_else(|e| fail(e))?;
    Some(row(fcinfo, &[double(bounds.lower), double(bounds.upper)]))
}

/// Not STRICT: a NULL threshold means no limit on that side. A NULL sketch still gives NULL.
#[pg_extern(sql = false, immutable, parallel_safe)]
fn euler_sketch_count_between_bounds(
    sketch: Option<&[u8]>,
    low: Option<f64>,
    high: Option<f64>,
    fcinfo: pg_sys::FunctionCallInfo,
) -> Option<Row> {
    let bounds = decode(sketch?)
        .count_between_bounds(
            low.unwrap_or(f64::NEG_INFINITY),
            high.unwrap_or(f64::INFINITY),
        )
        .unwrap_or_else(|e| fail(e));
    Some(row(fcinfo, &[whole(bounds.lower), whole(bounds.upper)]))
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_quantile_with_bounds(
    sketch: &[u8],
    q: f64,
    fcinfo: pg_sys::FunctionCallInfo,
) -> Option<Row> {
    let result = decode(sketch)
        .quantile_with_bounds(q)
        .unwrap_or_else(|e| fail(e))?;
    Some(row(
        fcinfo,
        &[
            double(result.value),
            double(result.value_lower),
            double(result.value_upper),
            double(result.rank_lower),
            double(result.rank_upper),
        ],
    ))
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_sum(sketch: &[u8]) -> Option<f64> {
    decode(sketch).sum().unwrap_or_else(|e| fail(e))
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_mean(sketch: &[u8]) -> Option<f64> {
    decode(sketch).mean()
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_sum_with_bounds(sketch: &[u8], fcinfo: pg_sys::FunctionCallInfo) -> Option<Row> {
    let result = decode(sketch)
        .sum_with_bounds()
        .unwrap_or_else(|e| fail(e))?;
    Some(value_with_bounds(fcinfo, result))
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_mean_with_bounds(sketch: &[u8], fcinfo: pg_sys::FunctionCallInfo) -> Option<Row> {
    let result = decode(sketch).mean_with_bounds()?;
    Some(value_with_bounds(fcinfo, result))
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_subtract(a: &[u8], b: &[u8]) -> Vec<u8> {
    let mut left = decode(a);
    left.subtract(&decode(b)).unwrap_or_else(|e| fail(e));
    left.encode()
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_ab_mann_whitney(
    a: &[u8],
    b: &[u8],
    fcinfo: pg_sys::FunctionCallInfo,
) -> Option<Row> {
    let result = decode(a)
        .mann_whitney(&decode(b))
        .unwrap_or_else(|e| fail(e))?;
    Some(row(
        fcinfo,
        &[
            double(result.probability),
            double(result.probability_lower),
            double(result.probability_upper),
            result.p_value.and_then(double),
        ],
    ))
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_ab_threshold_test(
    a: &[u8],
    b: &[u8],
    threshold: f64,
    fcinfo: pg_sys::FunctionCallInfo,
) -> Option<Row> {
    let result = decode(a)
        .threshold_test(&decode(b), threshold)
        .unwrap_or_else(|e| fail(e))?;
    Some(row(
        fcinfo,
        &[
            double(result.share_a),
            double(result.share_b),
            result.p_value.and_then(double),
        ],
    ))
}
