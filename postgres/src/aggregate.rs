//! The aggregates: `euler_sketch_agg`, `euler_sketch_merge_agg` and the one-call
//! `euler_approx_percentile` and `euler_approx_percentiles`.
//!
//! Each keeps a Rust value as its `internal` state, in the aggregate's own memory context, and
//! has a combine function with serialize and deserialize functions, so PostgreSQL can split the
//! rows across parallel workers and merge their partial states.

use crate::{check_one_dimensional, decode, fail, fail_with};
use eulersketch_core::{Error, EulerSketch, LadderEulerSketch};
use pgrx::prelude::*;
use pgrx::{AnyNumeric, Array, Internal, PgList, PgMemoryContexts};

/// The accuracy level used when `euler_sketch_agg` is called with one argument.
const DEFAULT_ACCURACY_LEVEL: i32 = 5;

/// Moves `state` into the memory context of the running aggregate, where it lives until the
/// aggregate is done, and returns it as the `internal` value PostgreSQL hands back on each row.
fn keep_for_aggregate<T>(fcinfo: pg_sys::FunctionCallInfo, state: T) -> Internal {
    let mut context: pg_sys::MemoryContext = std::ptr::null_mut();
    // SAFETY: `fcinfo` is the live call frame PostgreSQL gave this function.
    if unsafe { pg_sys::AggCheckCallContext(fcinfo, &mut context) } == 0 {
        fail_with(
            PgSqlErrorCode::ERRCODE_FEATURE_NOT_SUPPORTED,
            "internal",
            "this function can only be called as part of an aggregate",
        );
    }
    let pointer = PgMemoryContexts::For(context).leak_and_drop_on_delete(state);
    Internal::from(Some(pg_sys::Datum::from(pointer)))
}

/// The state behind an `internal` argument, if there is one yet.
///
/// # Safety
///
/// `state` must be NULL or a value made by [`keep_for_aggregate`] or [`Internal::new`] with this
/// same `T`. Every function below is reachable only through the aggregates declared in
/// `sql/eulersketch.sql`, which pair each function with its own state type.
unsafe fn state_of<T>(state: &mut Internal) -> Option<&mut T> {
    unsafe { state.get_mut::<T>() }
}

// ---------------------------------------------------------------------------------------------
// euler_sketch_agg(value [, accuracy_level])
// ---------------------------------------------------------------------------------------------

struct BuildState {
    sketch: LadderEulerSketch,
    accuracy_level: i32,
    /// What a one-call percentile function was asked for; `None` in `euler_sketch_agg`.
    quantiles: Option<Quantiles>,
    /// True once PostgreSQL has said that q is a constant, so later rows need no comparing.
    quantiles_are_constant: bool,
}

/// The q of `euler_approx_percentile` or the array of q of `euler_approx_percentiles`, as the
/// bits of each double so that equal means identical. The outer `None` is a NULL argument and an
/// inner `None` a NULL element.
#[derive(Clone, PartialEq)]
struct Quantiles(Option<Vec<Option<u64>>>);

/// One input value, still in its SQL type. The core's typed adds do every conversion.
enum Value {
    Double(f64),
    Long(i64),
    Numeric(AnyNumeric),
}

/// Whether argument `position` of the running aggregate call is a constant: a literal, a
/// constant expression the planner folded, or a query parameter such as `$1`. `None` when the
/// call is not a plain aggregate (a window function), where PostgreSQL does not expose the call's
/// arguments to the function.
fn argument_is_constant(fcinfo: pg_sys::FunctionCallInfo, position: usize) -> Option<bool> {
    // SAFETY: `fcinfo` is the live call frame; the Aggref and its argument list belong to the
    // running plan and outlive this call.
    unsafe {
        let aggref = pg_sys::AggGetAggref(fcinfo);
        if aggref.is_null() {
            return None;
        }
        let arguments = PgList::<pg_sys::TargetEntry>::from_pg((*aggref).args);
        let argument = arguments.get_ptr(position)?;
        let expression = (*argument).expr.cast::<pg_sys::Node>();
        Some(match (*expression).type_ {
            pg_sys::NodeTag::T_Const => true,
            pg_sys::NodeTag::T_Param => {
                (*expression.cast::<pg_sys::Param>()).paramkind == pg_sys::ParamKind::PARAM_EXTERN
            }
            _ => false,
        })
    }
}

fn invalid_level(message: &str) -> ! {
    fail_with(
        PgSqlErrorCode::ERRCODE_INVALID_PARAMETER_VALUE,
        "invalid_accuracy_level",
        message,
    )
}

/// The transition step shared by every input type. `accuracy_level` is `None` for the form
/// without a level and `Some(argument)` for the form with one, where the level is the aggregate's
/// argument number `level_position`, counted from 0.
fn build_step(
    mut state: Internal,
    value: Option<Value>,
    accuracy_level: Option<Option<i32>>,
    level_position: usize,
    fcinfo: pg_sys::FunctionCallInfo,
) -> Internal {
    // SAFETY: only the euler_sketch_agg aggregates call this, with a BuildState or NULL.
    if unsafe { state_of::<BuildState>(&mut state) }.is_none() {
        // First row of the group: this is where the level is checked, once.
        let level = match accuracy_level {
            None => DEFAULT_ACCURACY_LEVEL,
            Some(argument) => {
                if argument_is_constant(fcinfo, level_position) == Some(false) {
                    invalid_level(
                        "accuracy level must be a constant, not a value read from each row",
                    );
                }
                argument.unwrap_or_else(|| {
                    invalid_level("accuracy level must be a whole number from 1 to 16, got NULL")
                })
            }
        };
        let sketch = u32::try_from(level)
            .map_err(|_| Error::InvalidAccuracyLevel(i64::from(level)))
            .and_then(LadderEulerSketch::of_accuracy_level)
            .unwrap_or_else(|e| fail(e));
        state = keep_for_aggregate(
            fcinfo,
            BuildState {
                sketch,
                accuracy_level: level,
                quantiles: None,
                quantiles_are_constant: false,
            },
        );
    }
    // SAFETY: as above, and the state exists now.
    let build = unsafe { state_of::<BuildState>(&mut state) }.expect("state was just made");

    // Where PostgreSQL cannot say whether the level is a constant, the rows must at least agree.
    if let Some(argument) = accuracy_level {
        if argument != Some(build.accuracy_level) {
            invalid_level("accuracy level must be the same for every row");
        }
    }

    let added = match value {
        None => Ok(()),
        Some(Value::Double(v)) => build.sketch.add(v),
        Some(Value::Long(v)) => build.sketch.add_i64(v),
        Some(Value::Numeric(v)) => {
            // numeric has no fixed width, so it goes to the core as the digits PostgreSQL
            // prints, which the core rounds once to the nearest double. NaN and the infinities
            // are not numbers and are skipped, as they are for doubles.
            let text = v.to_string();
            if text == "NaN" || text.ends_with("Infinity") {
                Ok(())
            } else {
                build.sketch.add_decimal_str(&text)
            }
        }
    };
    added.unwrap_or_else(|e| fail(e));
    state
}

/// Declares the two transition functions of one input type.
macro_rules! build_transitions {
    ($one:ident, $two:ident, $sql_type:ty, $convert:expr) => {
        #[pg_extern(sql = false, immutable, parallel_safe)]
        fn $one(
            state: Internal,
            value: Option<$sql_type>,
            fcinfo: pg_sys::FunctionCallInfo,
        ) -> Internal {
            build_step(state, value.map($convert), None, 1, fcinfo)
        }

        #[pg_extern(sql = false, immutable, parallel_safe)]
        fn $two(
            state: Internal,
            value: Option<$sql_type>,
            accuracy_level: Option<i32>,
            fcinfo: pg_sys::FunctionCallInfo,
        ) -> Internal {
            build_step(state, value.map($convert), Some(accuracy_level), 1, fcinfo)
        }
    };
}

// A 32-bit float is exactly a double, and the smaller integers are exactly 64-bit integers, so
// these widenings lose nothing. PostgreSQL itself never casts a value on the way in: there is one
// aggregate per numeric type.
build_transitions!(
    euler_sketch_agg_float8,
    euler_sketch_agg_float8_level,
    f64,
    Value::Double
);
build_transitions!(
    euler_sketch_agg_float4,
    euler_sketch_agg_float4_level,
    f32,
    |v| Value::Double(f64::from(v))
);
build_transitions!(
    euler_sketch_agg_int8,
    euler_sketch_agg_int8_level,
    i64,
    Value::Long
);
build_transitions!(
    euler_sketch_agg_int4,
    euler_sketch_agg_int4_level,
    i32,
    |v| Value::Long(i64::from(v))
);
build_transitions!(
    euler_sketch_agg_int2,
    euler_sketch_agg_int2_level,
    i16,
    |v| Value::Long(i64::from(v))
);
build_transitions!(
    euler_sketch_agg_numeric,
    euler_sketch_agg_numeric_level,
    AnyNumeric,
    Value::Numeric
);

#[pg_extern(sql = false, immutable, parallel_safe)]
fn euler_sketch_agg_combine(
    mut into: Internal,
    mut from: Internal,
    fcinfo: pg_sys::FunctionCallInfo,
) -> Internal {
    // SAFETY: only the euler_sketch_agg aggregates call this, with BuildStates or NULLs.
    let Some(from) = (unsafe { state_of::<BuildState>(&mut from) }) else {
        return into;
    };
    match unsafe { state_of::<BuildState>(&mut into) } {
        None => keep_for_aggregate(
            fcinfo,
            BuildState {
                sketch: from.sketch.clone(),
                accuracy_level: from.accuracy_level,
                quantiles: from.quantiles.clone(),
                quantiles_are_constant: false,
            },
        ),
        Some(state) => {
            if state.accuracy_level != from.accuracy_level {
                invalid_level("accuracy level must be the same for every row");
            }
            if state.quantiles != from.quantiles {
                invalid_quantile(Q_VARIES);
            }
            state.sketch.merge(&from.sketch).unwrap_or_else(|e| fail(e));
            into
        }
    }
}

/// A partial state on its way between processes: what a percentile function was asked for,
/// then the sketch's own bytes, which carry the level. The first byte is 0 for
/// `euler_sketch_agg`, 1 for a NULL q or array, and 2 for a list: its length as four
/// little-endian bytes, then nine bytes for each q, a 1 and the double's bits or a 0 and eight
/// zero bytes for a NULL element. Both ends are this same library, in one query, so the layout is
/// private to it.
#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_agg_serialize(mut state: Internal) -> Vec<u8> {
    // SAFETY: only the aggregates over a BuildState call this, with one.
    let state = unsafe { state_of::<BuildState>(&mut state) }.expect("strict: state is not NULL");
    let mut bytes = Vec::new();
    match &state.quantiles {
        None => bytes.push(0),
        Some(Quantiles(None)) => bytes.push(1),
        Some(Quantiles(Some(list))) => {
            bytes.push(2);
            bytes.extend_from_slice(&(list.len() as u32).to_le_bytes());
            for q in list {
                bytes.push(u8::from(q.is_some()));
                bytes.extend_from_slice(&q.unwrap_or(0).to_le_bytes());
            }
        }
    }
    bytes.extend_from_slice(&state.sketch.encode());
    bytes
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_agg_deserialize(bytes: &[u8], _unused: Internal) -> Internal {
    let broken = || -> ! {
        fail_with(
            PgSqlErrorCode::ERRCODE_INTERNAL_ERROR,
            "internal",
            "a partial aggregate state is damaged",
        )
    };
    let Some((&tag, mut rest)) = bytes.split_first() else {
        broken()
    };
    let quantiles = match tag {
        0 => None,
        1 => Some(Quantiles(None)),
        2 => {
            let Some((length, after)) = rest.split_first_chunk::<4>() else {
                broken()
            };
            let length = u32::from_le_bytes(*length) as usize;
            if after.len() / 9 < length {
                broken();
            }
            let (list, after) = after.split_at(9 * length);
            rest = after;
            let list = list
                .as_chunks::<9>()
                .0
                .iter()
                .map(|q| {
                    let bits = u64::from_le_bytes(q[1..].try_into().expect("eight bytes"));
                    (q[0] != 0).then_some(bits)
                })
                .collect();
            Some(Quantiles(Some(list)))
        }
        _ => broken(),
    };
    let sketch = LadderEulerSketch::decode(rest).unwrap_or_else(|e| fail(e));
    let accuracy_level = sketch.accuracy_level() as i32;
    // Lives in the caller's short-lived context; the combine function copies what it keeps.
    Internal::new(BuildState {
        sketch,
        accuracy_level,
        quantiles,
        quantiles_are_constant: false,
    })
}

/// NULL over no rows or over no countable values, never an empty sketch.
#[pg_extern(sql = false, immutable, parallel_safe)]
fn euler_sketch_agg_final(mut state: Internal) -> Option<Vec<u8>> {
    // SAFETY: only the euler_sketch_agg aggregates call this, with a BuildState or NULL.
    let state = unsafe { state_of::<BuildState>(&mut state) }?;
    if state.sketch.is_empty() {
        None
    } else {
        Some(state.sketch.encode())
    }
}

// ---------------------------------------------------------------------------------------------
// euler_approx_percentile(value, q [, accuracy_level]) and
// euler_approx_percentiles(value, array of q [, accuracy_level])
//
// The sketch is built exactly as euler_sketch_agg builds it, through the same step, and the answer
// is what euler_sketch_quantile or euler_sketch_quantiles returns for that sketch. So these share
// euler_sketch_agg's state and its combine, serialize and deserialize functions, and add only
// what they were asked for.
// ---------------------------------------------------------------------------------------------

const Q_VARIES: &str =
    "q must be the same for every row. q is a fraction from 0 to 1, not a percentage";

fn invalid_quantile(message: &str) -> ! {
    fail_with(
        PgSqlErrorCode::ERRCODE_INVALID_PARAMETER_VALUE,
        "invalid_quantile",
        message,
    )
}

/// The transition step of the percentile functions: the step of `euler_sketch_agg`, then q. Like
/// the level, q must be a constant, which is checked once, when the group's first row arrives,
/// together with its range. Where PostgreSQL cannot say (a window function), the rows must agree.
/// A NULL q is accepted and gives NULL, as it does in `euler_sketch_quantile`.
fn percentile_step(
    state: Internal,
    value: Option<Value>,
    asked: impl FnOnce() -> Quantiles,
    accuracy_level: Option<Option<i32>>,
    fcinfo: pg_sys::FunctionCallInfo,
) -> Internal {
    let mut state = build_step(state, value, accuracy_level, 2, fcinfo);
    // SAFETY: only the percentile aggregates call this, and build_step made the state.
    let build = unsafe { state_of::<BuildState>(&mut state) }.expect("state was just made");
    match &build.quantiles {
        None => {
            let constant = argument_is_constant(fcinfo, 1);
            if constant == Some(false) {
                invalid_quantile(
                    "q must be a constant, not a value read from each row. q is a fraction \
                     from 0 to 1, not a percentage",
                );
            }
            let asked = asked();
            for bits in asked.0.iter().flatten().flatten() {
                let q = f64::from_bits(*bits);
                if !(0.0..=1.0).contains(&q) {
                    fail(Error::InvalidQuantile(q));
                }
            }
            build.quantiles = Some(asked);
            build.quantiles_are_constant = constant == Some(true);
        }
        Some(known) => {
            if !build.quantiles_are_constant && *known != asked() {
                invalid_quantile(Q_VARIES);
            }
        }
    }
    state
}

fn one_quantile(q: Option<f64>) -> Quantiles {
    Quantiles(q.map(|q| vec![Some(q.to_bits())]))
}

/// `position` is the array's place among the transition function's arguments.
fn several_quantiles(
    qs: Option<Array<f64>>,
    fcinfo: pg_sys::FunctionCallInfo,
    position: usize,
) -> Quantiles {
    Quantiles(qs.map(|qs| {
        // SAFETY: the argument at `position` is this array, which is not NULL.
        unsafe { check_one_dimensional(fcinfo, position) };
        qs.iter().map(|q| q.map(f64::to_bits)).collect()
    }))
}

/// Declares the four transition functions of one input type.
macro_rules! percentile_transitions {
    ($one:ident, $one_level:ident, $several:ident, $several_level:ident, $sql_type:ty, $convert:expr) => {
        #[pg_extern(sql = false, immutable, parallel_safe)]
        fn $one(
            state: Internal,
            value: Option<$sql_type>,
            q: Option<f64>,
            fcinfo: pg_sys::FunctionCallInfo,
        ) -> Internal {
            let asked = || one_quantile(q);
            percentile_step(state, value.map($convert), asked, None, fcinfo)
        }

        #[pg_extern(sql = false, immutable, parallel_safe)]
        fn $one_level(
            state: Internal,
            value: Option<$sql_type>,
            q: Option<f64>,
            accuracy_level: Option<i32>,
            fcinfo: pg_sys::FunctionCallInfo,
        ) -> Internal {
            let asked = || one_quantile(q);
            percentile_step(
                state,
                value.map($convert),
                asked,
                Some(accuracy_level),
                fcinfo,
            )
        }

        #[pg_extern(sql = false, immutable, parallel_safe)]
        fn $several(
            state: Internal,
            value: Option<$sql_type>,
            qs: Option<Array<f64>>,
            fcinfo: pg_sys::FunctionCallInfo,
        ) -> Internal {
            let asked = || several_quantiles(qs, fcinfo, 2);
            percentile_step(state, value.map($convert), asked, None, fcinfo)
        }

        #[pg_extern(sql = false, immutable, parallel_safe)]
        fn $several_level(
            state: Internal,
            value: Option<$sql_type>,
            qs: Option<Array<f64>>,
            accuracy_level: Option<i32>,
            fcinfo: pg_sys::FunctionCallInfo,
        ) -> Internal {
            let asked = || several_quantiles(qs, fcinfo, 2);
            percentile_step(
                state,
                value.map($convert),
                asked,
                Some(accuracy_level),
                fcinfo,
            )
        }
    };
}

percentile_transitions!(
    euler_approx_percentile_float8,
    euler_approx_percentile_float8_level,
    euler_approx_percentiles_float8,
    euler_approx_percentiles_float8_level,
    f64,
    Value::Double
);
percentile_transitions!(
    euler_approx_percentile_float4,
    euler_approx_percentile_float4_level,
    euler_approx_percentiles_float4,
    euler_approx_percentiles_float4_level,
    f32,
    |v| Value::Double(f64::from(v))
);
percentile_transitions!(
    euler_approx_percentile_int8,
    euler_approx_percentile_int8_level,
    euler_approx_percentiles_int8,
    euler_approx_percentiles_int8_level,
    i64,
    Value::Long
);
percentile_transitions!(
    euler_approx_percentile_int4,
    euler_approx_percentile_int4_level,
    euler_approx_percentiles_int4,
    euler_approx_percentiles_int4_level,
    i32,
    |v| Value::Long(i64::from(v))
);
percentile_transitions!(
    euler_approx_percentile_int2,
    euler_approx_percentile_int2_level,
    euler_approx_percentiles_int2,
    euler_approx_percentiles_int2_level,
    i16,
    |v| Value::Long(i64::from(v))
);
percentile_transitions!(
    euler_approx_percentile_numeric,
    euler_approx_percentile_numeric_level,
    euler_approx_percentiles_numeric,
    euler_approx_percentiles_numeric_level,
    AnyNumeric,
    Value::Numeric
);

/// The sketch and the list of q to answer from, or `None` when the answer is NULL: no rows, no
/// countable values, or a NULL q.
fn answering(state: &mut Internal) -> Option<(&LadderEulerSketch, &[Option<u64>])> {
    // SAFETY: only the percentile aggregates call this, with a BuildState or NULL.
    let state = unsafe { state_of::<BuildState>(state) }?;
    let asked = state.quantiles.as_ref()?.0.as_ref()?;
    if state.sketch.is_empty() {
        None
    } else {
        Some((&state.sketch, asked))
    }
}

#[pg_extern(sql = false, immutable, parallel_safe)]
fn euler_approx_percentile_final(mut state: Internal) -> Option<f64> {
    let (sketch, asked) = answering(&mut state)?;
    let q = f64::from_bits(asked.first().copied().flatten()?);
    sketch.quantile(q).unwrap_or_else(|e| fail(e))
}

#[pg_extern(sql = false, immutable, parallel_safe)]
fn euler_approx_percentiles_final(mut state: Internal) -> Option<Vec<Option<f64>>> {
    let (sketch, asked) = answering(&mut state)?;
    Some(
        asked
            .iter()
            .map(|q| {
                let q = f64::from_bits((*q)?);
                sketch.quantile(q).unwrap_or_else(|e| fail(e))
            })
            .collect(),
    )
}

// ---------------------------------------------------------------------------------------------
// euler_sketch_merge_agg(sketch)
// ---------------------------------------------------------------------------------------------

/// The sketches merged so far and every distinct scaling factor among them. The spec fails a
/// merge when any two inputs have factors that do not divide one another, whatever order they
/// arrive in, so the factors are remembered, here and in the partial state.
struct MergeState {
    sketch: EulerSketch,
    factors: Vec<u32>,
}

impl MergeState {
    fn of(sketch: EulerSketch) -> MergeState {
        let factors = vec![sketch.scaling_factor()];
        MergeState { sketch, factors }
    }

    /// Notes a factor, failing if it does not divide, or is not divided by, one already seen.
    fn note_factor(&mut self, factor: u32) {
        if self.factors.contains(&factor) {
            return;
        }
        if let Some(&other) = self
            .factors
            .iter()
            .find(|&&f| !f.is_multiple_of(factor) && !factor.is_multiple_of(f))
        {
            fail(Error::IncompatibleFactors(other, factor));
        }
        self.factors.push(factor);
    }

    fn merge(&mut self, sketch: &EulerSketch) {
        self.note_factor(sketch.scaling_factor());
        self.sketch.merge(sketch).unwrap_or_else(|e| fail(e));
    }

    fn merge_state(&mut self, other: &MergeState) {
        for &factor in &other.factors {
            self.note_factor(factor);
        }
        self.sketch.merge(&other.sketch).unwrap_or_else(|e| fail(e));
    }
}

#[pg_extern(sql = false, immutable, parallel_safe)]
fn euler_sketch_merge_agg_step(
    mut state: Internal,
    sketch: Option<&[u8]>,
    fcinfo: pg_sys::FunctionCallInfo,
) -> Internal {
    // A NULL sketch is skipped.
    let Some(bytes) = sketch else {
        return state;
    };
    let sketch = decode(bytes);
    // SAFETY: only euler_sketch_merge_agg calls this, with a MergeState or NULL.
    match unsafe { state_of::<MergeState>(&mut state) } {
        None => keep_for_aggregate(fcinfo, MergeState::of(sketch)),
        Some(merged) => {
            merged.merge(&sketch);
            state
        }
    }
}

#[pg_extern(sql = false, immutable, parallel_safe)]
fn euler_sketch_merge_agg_combine(
    mut into: Internal,
    mut from: Internal,
    fcinfo: pg_sys::FunctionCallInfo,
) -> Internal {
    // SAFETY: only euler_sketch_merge_agg calls this, with MergeStates or NULLs.
    let Some(from) = (unsafe { state_of::<MergeState>(&mut from) }) else {
        return into;
    };
    match unsafe { state_of::<MergeState>(&mut into) } {
        None => keep_for_aggregate(
            fcinfo,
            MergeState {
                sketch: from.sketch.clone(),
                factors: from.factors.clone(),
            },
        ),
        Some(state) => {
            state.merge_state(from);
            into
        }
    }
}

/// A partial state on its way between processes: the number of factors seen as one byte (a
/// chain of factors that divide one another is at most 16 long), each factor as four
/// little-endian bytes, then the merged sketch's bytes. Both ends are this same library, in one
/// query, so the layout is private to it.
#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_merge_agg_serialize(mut state: Internal) -> Vec<u8> {
    // SAFETY: only euler_sketch_merge_agg calls this, with a MergeState.
    let state = unsafe { state_of::<MergeState>(&mut state) }.expect("strict: state is not NULL");
    let sketch = state.sketch.encode();
    let mut bytes = Vec::with_capacity(1 + 4 * state.factors.len() + sketch.len());
    bytes.push(u8::try_from(state.factors.len()).expect("at most 16 factors"));
    for factor in &state.factors {
        bytes.extend_from_slice(&factor.to_le_bytes());
    }
    bytes.extend_from_slice(&sketch);
    bytes
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_merge_agg_deserialize(bytes: &[u8], _unused: Internal) -> Internal {
    let broken = || -> ! {
        fail_with(
            PgSqlErrorCode::ERRCODE_INTERNAL_ERROR,
            "internal",
            "a partial merge state is damaged",
        )
    };
    let Some((&count, rest)) = bytes.split_first() else {
        broken()
    };
    let count = usize::from(count);
    if rest.len() < 4 * count {
        broken();
    }
    let (factor_bytes, sketch_bytes) = rest.split_at(4 * count);
    let factors = factor_bytes
        .as_chunks::<4>()
        .0
        .iter()
        .map(|chunk| u32::from_le_bytes(*chunk))
        .collect();
    let sketch = decode(sketch_bytes);
    // Lives in the caller's short-lived context; the combine function copies what it keeps.
    Internal::new(MergeState { sketch, factors })
}

/// NULL over no rows or only NULL sketches, because there is no m to give an empty result.
/// Otherwise the merged sketch, which is empty if every input was.
#[pg_extern(sql = false, immutable, parallel_safe)]
fn euler_sketch_merge_agg_final(mut state: Internal) -> Option<Vec<u8>> {
    // SAFETY: only euler_sketch_merge_agg calls this, with a MergeState or NULL.
    let state = unsafe { state_of::<MergeState>(&mut state) }?;
    Some(state.sketch.encode())
}
