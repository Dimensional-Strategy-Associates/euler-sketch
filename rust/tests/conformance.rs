//! Runs the shared conformance suite in `conformance/v1/` against this crate, following the
//! runner contract in docs/CONFORMANCE.md. It uses only the crate's public API.
//!
//! Every case must pass: there is no skip list. Bytes compare as bytes, doubles by their 64
//! bits, and every canonical sketch in the suite must decode and re-encode to the same bytes.

mod common;

use common::evaluate::{decode, evaluate, same_keys, signed, string, text, unsigned};
use common::{format_bytes, format_double, parse_bytes, parse_double, Json};
use std::collections::HashSet;

const SUITE: &str = "eulersketch-conformance";
const FORMAT: i64 = 3;
const SKETCH_VERSION: i64 = 1;

/// The input keys and the result keys of each operation.
fn keys_of(op: &str) -> Option<(&'static [&'static str], &'static [&'static str])> {
    Some(match op {
        "build" => (&["m", "values"], &["sketch"]),
        "decode" => (&["sketch"], &["canonical"]),
        "query" => (&["sketch", "quantiles"], &["count", "accuracy", "values"]),
        "merge" => (&["a", "b"], &["sketch"]),
        "choose_m" => (&["accuracy"], &["m"]),
        "to_text" => (&["sketch"], &["text"]),
        "from_text" => (&["text"], &["canonical"]),
        "level_to_m" => (&["accuracy_level"], &["m", "accuracy"]),
        "level_of" => (&["sketch"], &["accuracy_level"]),
        "choose_level" => (&["accuracy"], &["accuracy_level"]),
        "convert_integer" => (&["integer"], &["double"]),
        "convert_decimal" => (&["unscaled", "scale"], &["double"]),
        "log" | "exp" | "erfc" => (&["x"], &["y"]),
        "rank_bounds" => (&["sketch", "values"], &["bounds"]),
        "count_between_bounds" => (&["sketch", "ranges"], &["counts"]),
        "quantile_with_bounds" => (&["sketch", "quantiles"], &["results"]),
        "sum" => (&["sketch"], &["sum"]),
        "mean" => (&["sketch"], &["mean"]),
        "sum_with_bounds" | "mean_with_bounds" => (&["sketch"], &["result"]),
        "subtract" => (&["a", "b"], &["sketch"]),
        "mann_whitney" => (&["a", "b"], &["result"]),
        "threshold_test" => (&["a", "b", "threshold"], &["result"]),
        _ => return None,
    })
}

/// Checks one case, including its shape and the implicit round trip of canonical sketches.
fn check(file_stem: &str, case: &Json) -> Result<(), String> {
    let id = string(case, "id")?;
    let op = string(case, "op")?;
    string(case, "note")?;
    if !id.starts_with(&format!("{file_stem}/")) {
        return Err(format!("id must start with \"{file_stem}/\""));
    }
    let (inputs, results) = keys_of(op).ok_or(format!("unknown op \"{op}\""))?;
    let mut allowed = vec!["id", "op", "note", "expect"];
    allowed.extend_from_slice(inputs);
    if !same_keys(&case.keys(), &allowed) {
        return Err(format!(
            "keys {:?} are not exactly {allowed:?}",
            case.keys()
        ));
    }
    let expect = case.get("expect").filter(|e| matches!(e, Json::Object(_)));
    let expect = expect.ok_or("\"expect\" must be an object")?;
    if !same_keys(&expect.keys(), &["error"]) && !same_keys(&expect.keys(), results) {
        return Err(format!("unexpected \"expect\" keys {:?}", expect.keys()));
    }

    let actual = evaluate(case)?;
    let same = same_keys(&actual.keys(), &expect.keys())
        && expect
            .keys()
            .iter()
            .all(|key| actual.get(key) == expect.get(key));
    if !same {
        return Err(format!("\n  expected: {expect:?}\n  actual:   {actual:?}"));
    }

    // Every canonical sketch in the suite must decode and re-encode to the same bytes.
    let mut canonical: Vec<&str> = Vec::new();
    for key in ["sketch", "canonical"] {
        canonical.extend(expect.get(key).and_then(Json::as_str));
    }
    if file_stem != "accept" && file_stem != "reject" {
        for key in ["sketch", "a", "b"] {
            canonical.extend(case.get(key).and_then(Json::as_str));
        }
    }
    for hex in canonical {
        let again = format_bytes(&decode(hex)?.encode());
        if again != hex {
            return Err(format!("round trip changed {hex} to {again}"));
        }
    }
    Ok(())
}

fn check_text(file_stem: &str, json: &str) -> Result<(), String> {
    check(file_stem, &Json::parse(json)?)
}

#[test]
fn passes_every_case_of_the_shared_suite() {
    let dir = common::suite_dir();
    let mut files: Vec<_> = std::fs::read_dir(&dir)
        .unwrap_or_else(|e| panic!("cannot list {}: {e}", dir.display()))
        .map(|entry| entry.unwrap().path())
        .filter(|path| path.extension().is_some_and(|ext| ext == "json"))
        .collect();
    files.sort();
    assert!(!files.is_empty(), "no case files in {}", dir.display());

    let mut ids = HashSet::new();
    let mut failures = Vec::new();
    for file in &files {
        let name = file.file_name().unwrap().to_string_lossy().into_owned();
        let stem = name.trim_end_matches(".json");
        let content = std::fs::read_to_string(file).unwrap();
        let envelope = Json::parse(&content).unwrap_or_else(|e| panic!("{name}: {e}"));
        assert!(
            same_keys(
                &envelope.keys(),
                &["suite", "format", "sketch_version", "cases"]
            ) && envelope.get("suite") == Some(&text(SUITE))
                && envelope.get("format") == Some(&Json::Number(FORMAT))
                && envelope.get("sketch_version") == Some(&Json::Number(SKETCH_VERSION)),
            "{name}: unknown envelope, format or sketch version"
        );
        for case in envelope
            .get("cases")
            .and_then(Json::as_array)
            .expect("cases must be an array")
        {
            let id = case
                .get("id")
                .and_then(Json::as_str)
                .unwrap_or("(no id)")
                .to_string();
            if let Err(message) = check(stem, case) {
                failures.push(format!("{id}: {message}"));
            }
            assert!(ids.insert(id.clone()), "duplicate case id {id}");
        }
    }
    println!(
        "conformance: {} cases run, {} failed",
        ids.len(),
        failures.len()
    );
    assert!(
        failures.is_empty(),
        "{} cases failed:\n{}",
        failures.len(),
        failures.join("\n")
    );
}

#[test]
fn runner_refuses_what_it_does_not_understand() {
    let good = r#"{"id":"build/x","op":"build","note":"","m":"16","values":[],"expect":{"sketch":"01 00 10"}}"#;
    check_text("build", good).unwrap();
    // An unknown op, an unknown key, a wrong expectation and an id from another file.
    assert!(check_text(
        "build",
        r#"{"id":"build/x","op":"frobnicate","note":"","expect":{}}"#
    )
    .is_err());
    assert!(check_text(
        "build",
        &good.replace(r#""values":[],"#, r#""values":[],"extra":"1","#)
    )
    .is_err());
    assert!(check_text("build", &good.replace("01 00 10", "01 00 11")).is_err());
    assert!(check_text("build", &good.replace("build/x", "other/x")).is_err());
    assert!(check_text(
        "build",
        &good.replace(r#"{"sketch":"01 00 10"}"#, r#"{"error":"x"}"#)
    )
    .is_err());
    // Values outside the suite's canonical spellings.
    assert!(parse_double("1.5").is_err());
    assert!(parse_double("0x1.80p0").is_err());
    assert!(parse_double("0x1.8p+0").is_err());
    assert!(unsigned("016").is_err());
    assert!(signed("-0").is_err());
    assert!(parse_bytes("01 2A").is_err());
    assert!(parse_bytes("").is_err());
}

#[test]
fn hex_floats_round_trip() {
    for bits in [
        0u64,
        1 << 63,
        1,
        0x000F_FFFF_FFFF_FFFF,
        0x0010_0000_0000_0000,
        0x3FF0_0000_0000_0000,
        0x3FF0_28F5_C28F_5C29,
        0x7FEF_FFFF_FFFF_FFFF,
        0xBFF8_0000_0000_0000,
    ] {
        let d = f64::from_bits(bits);
        assert_eq!(parse_double(&format_double(d)).unwrap().to_bits(), bits);
    }
    assert_eq!(format_double(1.01), "0x1.028f5c28f5c29p0");
    assert_eq!(format_double(-1.5), "-0x1.8p0");
    assert_eq!(format_double(0.0), "0x0.0p0");
    assert_eq!(format_double(f64::MIN_POSITIVE / 2.0), "0x0.8p-1022");
    assert_eq!(format_double(f64::MAX), "0x1.fffffffffffffp1023");
}
