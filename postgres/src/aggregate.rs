//! The two aggregates, `euler_sketch_agg` and `euler_sketch_merge_agg`.
//!
//! Each keeps a Rust value as its `internal` state, in the aggregate's own memory context, and
//! has a combine function with serialize and deserialize functions, so PostgreSQL can split the
//! rows across parallel workers and merge their partial states.

use crate::{decode, fail, fail_with};
use eulersketch_core::{Error, EulerSketch, LadderEulerSketch};
use pgrx::prelude::*;
use pgrx::{AnyNumeric, Internal, PgList, PgMemoryContexts};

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
}

/// One input value, still in its SQL type. The core's typed adds do every conversion.
enum Value {
    Double(f64),
    Long(i64),
    Numeric(AnyNumeric),
}

/// Whether the accuracy level of the running `euler_sketch_agg` call is a constant: a literal, a
/// constant expression the planner folded, or a query parameter such as `$1`. `None` when the
/// call is not a plain aggregate (a window function), where PostgreSQL does not expose the call's
/// arguments to the function.
fn level_is_constant(fcinfo: pg_sys::FunctionCallInfo) -> Option<bool> {
    // SAFETY: `fcinfo` is the live call frame; the Aggref and its argument list belong to the
    // running plan and outlive this call.
    unsafe {
        let aggref = pg_sys::AggGetAggref(fcinfo);
        if aggref.is_null() {
            return None;
        }
        let arguments = PgList::<pg_sys::TargetEntry>::from_pg((*aggref).args);
        let level = arguments.get_ptr(1)?;
        let expression = (*level).expr.cast::<pg_sys::Node>();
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

/// The transition step shared by every input type. `accuracy_level` is `None` for the
/// one-argument form and `Some(argument)` for the two-argument form.
fn build_step(
    mut state: Internal,
    value: Option<Value>,
    accuracy_level: Option<Option<i32>>,
    fcinfo: pg_sys::FunctionCallInfo,
) -> Internal {
    // SAFETY: only the euler_sketch_agg aggregates call this, with a BuildState or NULL.
    if unsafe { state_of::<BuildState>(&mut state) }.is_none() {
        // First row of the group: this is where the level is checked, once.
        let level = match accuracy_level {
            None => DEFAULT_ACCURACY_LEVEL,
            Some(argument) => {
                if level_is_constant(fcinfo) == Some(false) {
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
            build_step(state, value.map($convert), None, fcinfo)
        }

        #[pg_extern(sql = false, immutable, parallel_safe)]
        fn $two(
            state: Internal,
            value: Option<$sql_type>,
            accuracy_level: Option<i32>,
            fcinfo: pg_sys::FunctionCallInfo,
        ) -> Internal {
            build_step(state, value.map($convert), Some(accuracy_level), fcinfo)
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
            },
        ),
        Some(state) => {
            if state.accuracy_level != from.accuracy_level {
                invalid_level("accuracy level must be the same for every row");
            }
            state.sketch.merge(&from.sketch).unwrap_or_else(|e| fail(e));
            into
        }
    }
}

/// A partial state on its way between processes: the sketch's own bytes, which carry the level.
#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_agg_serialize(mut state: Internal) -> Vec<u8> {
    // SAFETY: only the euler_sketch_agg aggregates call this, with a BuildState.
    let state = unsafe { state_of::<BuildState>(&mut state) }.expect("strict: state is not NULL");
    state.sketch.encode()
}

#[pg_extern(sql = false, immutable, strict, parallel_safe)]
fn euler_sketch_agg_deserialize(bytes: &[u8], _unused: Internal) -> Internal {
    let sketch = LadderEulerSketch::decode(bytes).unwrap_or_else(|e| fail(e));
    let accuracy_level = sketch.accuracy_level() as i32;
    // Lives in the caller's short-lived context; the combine function copies what it keeps.
    Internal::new(BuildState {
        sketch,
        accuracy_level,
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
