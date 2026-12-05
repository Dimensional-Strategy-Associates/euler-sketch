//! Feeds damaged sketches to the decoder. Whatever the bytes, `decode` must return, never panic
//! or allocate without bound, and anything it accepts must behave as a sound sketch.

mod common;

use common::{mutate, suite_sketches, Random};
use eulersketch::EulerSketch;

/// Checks the properties every accepted sketch has, whatever bytes it came from.
fn check_accepted(sketch: &EulerSketch, input: &[u8]) {
    let canonical = sketch.encode();
    assert!(
        canonical.len() <= input.len() + 8,
        "canonical bytes grew: {input:02x?}"
    );
    let again = EulerSketch::decode(&canonical).expect("canonical bytes must decode");
    assert_eq!(again, *sketch, "{input:02x?}");
    assert_eq!(again.encode(), canonical, "{input:02x?}");
    assert_eq!(
        EulerSketch::from_text(&sketch.to_text()).as_ref(),
        Ok(sketch),
        "{input:02x?}"
    );
    assert!(sketch.count() <= i64::MAX as u64);

    let low = sketch.quantile(0.0).unwrap();
    let mid = sketch.quantile(0.5).unwrap();
    let high = sketch.quantile(1.0).unwrap();
    assert_eq!(low.is_none(), sketch.is_empty());
    if let (Some(low), Some(mid), Some(high)) = (low, mid, high) {
        assert!(low.is_finite() && high.is_finite());
        assert!(
            low <= mid && mid <= high,
            "{low} {mid} {high}: {input:02x?}"
        );
    }

    // A sketch always merges with itself unless a count limit is in the way.
    let mut doubled = sketch.clone();
    if doubled.merge(sketch).is_ok() {
        assert_eq!(doubled.count(), sketch.count() * 2);
        assert_eq!(doubled.quantile(0.0).unwrap(), low);
        assert_eq!(doubled.quantile(1.0).unwrap(), high);
    } else {
        assert_eq!(doubled, *sketch);
    }
}

#[test]
fn damaged_sketches_never_panic() {
    let seeds = suite_sketches();
    assert!(
        seeds.len() > 500,
        "found only {} sketches in the suite",
        seeds.len()
    );
    let mut random = Random::new(0x45756c6572); // "Euler"
    let (mut accepted, mut rejected) = (0u32, 0u32);
    for round in 0..200_000 {
        let base = &seeds[random.below(seeds.len() as u64) as usize];
        let other = &seeds[random.below(seeds.len() as u64) as usize];
        // Every seed goes through undamaged once, then only damaged.
        let bytes = if round < seeds.len() {
            seeds[round].clone()
        } else {
            mutate(&mut random, base, other)
        };
        match EulerSketch::decode(&bytes) {
            Ok(sketch) => {
                accepted += 1;
                check_accepted(&sketch, &bytes);
            }
            Err(_) => rejected += 1,
        }
    }
    println!("hardening: {accepted} accepted, {rejected} rejected");
    assert!(
        accepted > 10_000 && rejected > 10_000,
        "{accepted} accepted, {rejected} rejected"
    );
}

#[test]
fn random_bytes_never_panic() {
    let mut random = Random::new(7);
    for _ in 0..200_000 {
        let length = random.below(40) as usize;
        let mut bytes: Vec<u8> = (0..length).map(|_| random.next() as u8).collect();
        // Start most of them with a plausible header so the stores are reached.
        if length >= 3 && random.below(4) != 0 {
            bytes[0] = 1;
            bytes[1] &= 0x3E;
            bytes[2] = 1 << random.below(7);
        }
        if let Ok(sketch) = EulerSketch::decode(&bytes) {
            check_accepted(&sketch, &bytes);
        }
    }
}

#[test]
fn a_huge_claimed_store_is_refused_before_any_work() {
    // A dense store claiming 2^56 buckets in a handful of bytes, and a sparse one likewise.
    for bytes in [
        [
            0x01u8, 0x04, 0x10, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x01, 0x00, 0x00,
        ],
        [
            0x01u8, 0x02, 0x10, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x01, 0x00, 0x00,
        ],
    ] {
        let start = std::time::Instant::now();
        assert!(EulerSketch::decode(&bytes).is_err());
        assert!(start.elapsed().as_secs() < 1);
    }
}
