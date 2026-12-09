//! Computes the `expect` object of a conformance case from this crate, using only its public
//! API. The conformance runner checks the suite's expectations against it, and the random case
//! generator uses it to write expectations for the Java reference to check, so the two cannot
//! drift apart.

use super::{format_bytes, format_double, is_canonical_integer, parse_bytes, parse_double, Json};
use eulersketch::{convert, fdlibm, Error, EulerSketch, LadderEulerSketch, ValueWithBounds};

pub fn same_keys(actual: &[&str], expected: &[&str]) -> bool {
    actual.len() == expected.len() && expected.iter().all(|key| actual.contains(key))
}

pub fn string<'a>(case: &'a Json, key: &str) -> Result<&'a str, String> {
    case.get(key)
        .and_then(Json::as_str)
        .ok_or(format!("\"{key}\" must be a string"))
}

pub fn array<'a>(case: &'a Json, key: &str) -> Result<&'a [Json], String> {
    case.get(key)
        .and_then(Json::as_array)
        .ok_or(format!("\"{key}\" must be an array"))
}

pub fn object(entries: &[(&str, Json)]) -> Json {
    Json::Object(
        entries
            .iter()
            .map(|(k, v)| (k.to_string(), v.clone()))
            .collect(),
    )
}

pub fn text(value: impl Into<String>) -> Json {
    Json::String(value.into())
}

pub fn error(code: &str) -> Json {
    object(&[("error", text(code))])
}

pub fn unsigned(value: &str) -> Result<u64, String> {
    if !is_canonical_integer(value, false) {
        return Err(format!("not a canonical integer: {value}"));
    }
    value
        .parse()
        .map_err(|_| format!("integer out of range: {value}"))
}

pub fn signed(value: &str) -> Result<&str, String> {
    if !is_canonical_integer(value, true) {
        return Err(format!("not a canonical signed integer: {value}"));
    }
    Ok(value)
}

pub fn decode(hex: &str) -> Result<EulerSketch, String> {
    EulerSketch::decode(&parse_bytes(hex)?).map_err(|e| format!("{hex} did not decode: {e}"))
}

/// The suite's code for a decode or text error.
pub fn malformed_code(e: &Error) -> Result<Json, String> {
    match e {
        Error::Malformed(reason) => Ok(error(reason.code())),
        other => Err(format!("unexpected error: {other}")),
    }
}

/// A finite double as a hex float, or null for an infinity, which a sketch would skip.
pub fn finite_or_null(d: f64) -> Json {
    if d.is_infinite() {
        Json::Null
    } else {
        text(format_double(d))
    }
}

/// The argument and result of a math vector must both be finite.
pub fn finite(d: f64) -> Result<f64, String> {
    if d.is_finite() {
        Ok(d)
    } else {
        Err("math vectors must be finite".into())
    }
}

fn double(d: f64) -> Json {
    text(format_double(d))
}

fn with_bounds(result: Option<ValueWithBounds>) -> Json {
    result.map_or(Json::Null, |r| {
        object(&[
            ("value", double(r.value)),
            ("lower", double(r.lower)),
            ("upper", double(r.upper)),
        ])
    })
}

pub fn merge(into: &EulerSketch, other: &EulerSketch) -> Result<Json, String> {
    let mut target = into.clone();
    match target.merge(other) {
        Ok(()) => Ok(object(&[("sketch", text(format_bytes(&target.encode())))])),
        Err(Error::IncompatibleFactors(..)) => Ok(error("incompatible_factors")),
        Err(Error::CountLimit) => Ok(error("count_limit")),
        Err(Error::TotalOverflow) => Ok(error("total_overflow")),
        Err(other) => Err(format!("unexpected merge error: {other}")),
    }
}

/// Runs a case's operation and returns what its `expect` object should be.
pub fn evaluate(case: &Json) -> Result<Json, String> {
    match string(case, "op")? {
        "build" => {
            let m = u32::try_from(unsigned(string(case, "m")?)?).map_err(|e| e.to_string())?;
            let mut sketch = EulerSketch::new(m).map_err(|e| e.to_string())?;
            for value in array(case, "values")? {
                let added = match value {
                    Json::String(v) => sketch.add(parse_double(v)?),
                    repeat => {
                        if !same_keys(&repeat.keys(), &["value", "times"]) {
                            return Err("bad repeat object".into());
                        }
                        sketch.add_n(
                            parse_double(string(repeat, "value")?)?,
                            unsigned(string(repeat, "times")?)?,
                        )
                    }
                };
                added.map_err(|e| e.to_string())?;
            }
            Ok(object(&[("sketch", text(format_bytes(&sketch.encode())))]))
        }
        "decode" => match EulerSketch::decode(&parse_bytes(string(case, "sketch")?)?) {
            Ok(sketch) => Ok(object(&[(
                "canonical",
                text(format_bytes(&sketch.encode())),
            )])),
            Err(e) => malformed_code(&e),
        },
        "query" => {
            let sketch = decode(string(case, "sketch")?)?;
            let mut quantiles = Vec::new();
            for q in array(case, "quantiles")? {
                quantiles.push(parse_double(
                    q.as_str().ok_or("a quantile must be a string")?,
                )?);
            }
            let mut values = Vec::new();
            for &q in &quantiles {
                match sketch.quantile(q) {
                    Ok(Some(v)) => values.push(text(format_double(v))),
                    Ok(None) => values.push(Json::Null),
                    Err(Error::InvalidQuantile(_)) => {
                        if sketch.quantiles(&quantiles).is_ok() {
                            return Err("quantiles accepted a q that quantile refused".into());
                        }
                        return Ok(error("invalid_quantile"));
                    }
                    Err(other) => return Err(format!("unexpected query error: {other}")),
                }
            }
            // The several-at-once call must agree with the one-at-a-time call, bit for bit.
            let together: Vec<Json> = sketch
                .quantiles(&quantiles)
                .map_err(|e| e.to_string())?
                .into_iter()
                .map(|v| v.map_or(Json::Null, |v| text(format_double(v))))
                .collect();
            if together != values {
                return Err("quantiles disagrees with quantile".into());
            }
            Ok(object(&[
                ("count", text(sketch.count().to_string())),
                ("accuracy", text(format_double(sketch.relative_accuracy()))),
                ("values", Json::Array(values)),
            ]))
        }
        "merge" => {
            let a = decode(string(case, "a")?)?;
            let b = decode(string(case, "b")?)?;
            let ab = merge(&a, &b)?;
            let ba = merge(&b, &a)?;
            if ab != ba {
                return Err(format!("merge is not commutative: {ab:?} vs {ba:?}"));
            }
            Ok(ab)
        }
        "choose_m" => {
            match EulerSketch::scaling_factor_for(parse_double(string(case, "accuracy")?)?) {
                Ok(m) => Ok(object(&[("m", text(m.to_string()))])),
                Err(Error::InvalidAccuracy(_)) => Ok(error("invalid_accuracy")),
                Err(other) => Err(format!("unexpected error: {other}")),
            }
        }
        "to_text" => Ok(object(&[(
            "text",
            text(decode(string(case, "sketch")?)?.to_text()),
        )])),
        "from_text" => match EulerSketch::from_text(string(case, "text")?) {
            Ok(sketch) => Ok(object(&[(
                "canonical",
                text(format_bytes(&sketch.encode())),
            )])),
            Err(e) => malformed_code(&e),
        },
        "level_to_m" => {
            // A level too large for the argument type is as invalid as any other.
            let Ok(level) = signed(string(case, "accuracy_level")?)?.parse::<u32>() else {
                return Ok(error("invalid_accuracy_level"));
            };
            let m = match LadderEulerSketch::scaling_factor_of_level(level) {
                Ok(m) => m,
                Err(Error::InvalidAccuracyLevel(_)) => {
                    if LadderEulerSketch::of_accuracy_level(level).is_ok()
                        || LadderEulerSketch::accuracy_of_level(level).is_ok()
                    {
                        return Err("the ladder type accepted an invalid level".into());
                    }
                    return Ok(error("invalid_accuracy_level"));
                }
                Err(other) => return Err(format!("unexpected error: {other}")),
            };
            let accuracy =
                LadderEulerSketch::accuracy_of_level(level).map_err(|e| e.to_string())?;
            // The ladder type must agree with the two conversions.
            let sketch = LadderEulerSketch::of_accuracy_level(level).map_err(|e| e.to_string())?;
            if sketch.as_sketch().scaling_factor() != m
                || sketch.relative_accuracy().to_bits() != accuracy.to_bits()
                || sketch.accuracy_level() != level
            {
                return Err("the ladder type disagrees with the level conversions".into());
            }
            Ok(object(&[
                ("m", text(m.to_string())),
                ("accuracy", text(format_double(accuracy))),
            ]))
        }
        "level_of" => {
            let sketch = decode(string(case, "sketch")?)?;
            let level = sketch.accuracy_level();
            // The ladder type accepts exactly the sketches that have a level.
            match (level, LadderEulerSketch::try_from(sketch)) {
                (Some(l), Ok(ladder)) if ladder.accuracy_level() == l => {}
                (None, Err(Error::NotOnLadder(_))) => {}
                _ => return Err("the ladder type disagrees with accuracy_level".into()),
            }
            Ok(object(&[(
                "accuracy_level",
                level.map_or(Json::Null, |l| text(l.to_string())),
            )]))
        }
        "choose_level" => {
            match LadderEulerSketch::accuracy_level_for(parse_double(string(case, "accuracy")?)?) {
                Ok(level) => Ok(object(&[("accuracy_level", text(level.to_string()))])),
                Err(Error::InvalidAccuracy(_)) => Ok(error("invalid_accuracy")),
                Err(other) => Err(format!("unexpected error: {other}")),
            }
        }
        "convert_integer" => {
            let value: i64 = signed(string(case, "integer")?)?
                .parse()
                .map_err(|_| "integer does not fit 64 bits")?;
            Ok(object(&[(
                "double",
                finite_or_null(convert::i64_to_f64(value)),
            )]))
        }
        "convert_decimal" => {
            let unscaled = signed(string(case, "unscaled")?)?;
            let scale: i32 = signed(string(case, "scale")?)?
                .parse()
                .map_err(|_| "scale does not fit 32 bits")?;
            // The text entry point takes digits of any length. The value is unscaled × 10^(−scale).
            let spelled = format!("{unscaled}e{}", -(scale as i64));
            let d = convert::decimal_str_to_f64(&spelled).map_err(|e| e.to_string())?;
            // Where the digits fit the whole-number entry point, it must agree bit for bit.
            if let Ok(narrow) = unscaled.parse::<i128>() {
                let direct = convert::decimal_to_f64(narrow, scale);
                if direct.to_bits() != d.to_bits() {
                    return Err(format!(
                        "decimal_to_f64 gave {} but decimal_str_to_f64 gave {}",
                        format_double(direct),
                        format_double(d)
                    ));
                }
            }
            Ok(object(&[("double", finite_or_null(d))]))
        }
        "log" => {
            let y = fdlibm::log(finite(parse_double(string(case, "x")?)?)?);
            Ok(object(&[("y", text(format_double(finite(y)?)))]))
        }
        "exp" => {
            let y = fdlibm::exp(finite(parse_double(string(case, "x")?)?)?);
            Ok(object(&[("y", text(format_double(finite(y)?)))]))
        }
        "erfc" => {
            let x = finite(parse_double(string(case, "x")?)?)?;
            if x < 0.0 {
                return Err("erfc vectors must not be negative".into());
            }
            Ok(object(&[(
                "y",
                text(format_double(finite(fdlibm::erfc(x))?)),
            )]))
        }
        "rank_bounds" => {
            let sketch = decode(string(case, "sketch")?)?;
            let mut bounds = Vec::new();
            for value in array(case, "values")? {
                let x = parse_double(value.as_str().ok_or("a value must be a string")?)?;
                match sketch.rank_bounds(x) {
                    Ok(Some(r)) => bounds.push(object(&[
                        ("lower", double(r.lower)),
                        ("upper", double(r.upper)),
                    ])),
                    Ok(None) => bounds.push(Json::Null),
                    Err(Error::InvalidValue) => return Ok(error("invalid_value")),
                    Err(other) => return Err(format!("unexpected error: {other}")),
                }
            }
            Ok(object(&[("bounds", Json::Array(bounds))]))
        }
        "count_between_bounds" => {
            let sketch = decode(string(case, "sketch")?)?;
            let mut counts = Vec::new();
            for range in array(case, "ranges")? {
                if !same_keys(&range.keys(), &["low", "high"]) {
                    return Err("bad range object".into());
                }
                let low = parse_double(string(range, "low")?)?;
                let high = parse_double(string(range, "high")?)?;
                match sketch.count_between_bounds(low, high) {
                    Ok(r) => counts.push(object(&[
                        ("lower", text(r.lower.to_string())),
                        ("upper", text(r.upper.to_string())),
                    ])),
                    Err(Error::InvalidValue) => return Ok(error("invalid_value")),
                    Err(Error::InvalidRange(..)) => return Ok(error("invalid_range")),
                    Err(other) => return Err(format!("unexpected error: {other}")),
                }
            }
            Ok(object(&[("counts", Json::Array(counts))]))
        }
        "quantile_with_bounds" => {
            let sketch = decode(string(case, "sketch")?)?;
            let mut results = Vec::new();
            for q in array(case, "quantiles")? {
                let q = parse_double(q.as_str().ok_or("a quantile must be a string")?)?;
                match sketch.quantile_with_bounds(q) {
                    Ok(Some(r)) => {
                        // The value must be the plain quantile, bit for bit.
                        let plain = sketch.quantile(q).map_err(|e| e.to_string())?;
                        if plain.map(f64::to_bits) != Some(r.value.to_bits()) {
                            return Err("quantile_with_bounds disagrees with quantile".into());
                        }
                        results.push(object(&[
                            ("value", double(r.value)),
                            ("value_lower", double(r.value_lower)),
                            ("value_upper", double(r.value_upper)),
                            ("rank_lower", double(r.rank_lower)),
                            ("rank_upper", double(r.rank_upper)),
                        ]));
                    }
                    Ok(None) => results.push(Json::Null),
                    Err(Error::InvalidQuantile(_)) => return Ok(error("invalid_quantile")),
                    Err(other) => return Err(format!("unexpected error: {other}")),
                }
            }
            Ok(object(&[("results", Json::Array(results))]))
        }
        "sum" => match decode(string(case, "sketch")?)?.sum() {
            Ok(v) => Ok(object(&[("sum", v.map_or(Json::Null, double))])),
            Err(Error::SumTooLarge) => Ok(error("sum_too_large")),
            Err(other) => Err(format!("unexpected error: {other}")),
        },
        "mean" => Ok(object(&[(
            "mean",
            decode(string(case, "sketch")?)?
                .mean()
                .map_or(Json::Null, double),
        )])),
        "sum_with_bounds" => match decode(string(case, "sketch")?)?.sum_with_bounds() {
            Ok(v) => Ok(object(&[("result", with_bounds(v))])),
            Err(Error::SumTooLarge) => Ok(error("sum_too_large")),
            Err(other) => Err(format!("unexpected error: {other}")),
        },
        "mean_with_bounds" => Ok(object(&[(
            "result",
            with_bounds(decode(string(case, "sketch")?)?.mean_with_bounds()),
        )])),
        "subtract" => {
            let mut a = decode(string(case, "a")?)?;
            let b = decode(string(case, "b")?)?;
            let before = a.clone();
            match a.subtract(&b) {
                Ok(()) => Ok(object(&[("sketch", text(format_bytes(&a.encode())))])),
                Err(e) if a != before => Err(format!("a failed subtract changed the sketch: {e}")),
                Err(Error::IncompatibleFactors(..)) => Ok(error("incompatible_factors")),
                Err(Error::NegativeCount) => Ok(error("negative_count")),
                Err(Error::CountLimit) => Ok(error("count_limit")),
                Err(other) => Err(format!("unexpected subtract error: {other}")),
            }
        }
        "mann_whitney" => {
            let a = decode(string(case, "a")?)?;
            let b = decode(string(case, "b")?)?;
            match a.mann_whitney(&b) {
                Ok(Some(r)) => Ok(object(&[(
                    "result",
                    object(&[
                        ("probability", double(r.probability)),
                        ("probability_lower", double(r.probability_lower)),
                        ("probability_upper", double(r.probability_upper)),
                        ("p_value", r.p_value.map_or(Json::Null, double)),
                    ]),
                )])),
                Ok(None) => Ok(object(&[("result", Json::Null)])),
                Err(Error::IncompatibleFactors(..)) => Ok(error("incompatible_factors")),
                Err(Error::CountLimit) => Ok(error("count_limit")),
                Err(other) => Err(format!("unexpected error: {other}")),
            }
        }
        "threshold_test" => {
            let a = decode(string(case, "a")?)?;
            let b = decode(string(case, "b")?)?;
            let threshold = parse_double(string(case, "threshold")?)?;
            match a.threshold_test(&b, threshold) {
                Ok(Some(r)) => Ok(object(&[(
                    "result",
                    object(&[
                        ("share_a", double(r.share_a)),
                        ("share_b", double(r.share_b)),
                        ("p_value", r.p_value.map_or(Json::Null, double)),
                    ]),
                )])),
                Ok(None) => Ok(object(&[("result", Json::Null)])),
                Err(Error::IncompatibleFactors(..)) => Ok(error("incompatible_factors")),
                Err(Error::InvalidValue) => Ok(error("invalid_value")),
                Err(Error::CountLimit) => Ok(error("count_limit")),
                Err(other) => Err(format!("unexpected error: {other}")),
            }
        }
        other => Err(format!("unknown op \"{other}\"")),
    }
}
