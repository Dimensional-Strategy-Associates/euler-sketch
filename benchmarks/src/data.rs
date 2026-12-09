//! Generating a dataset, reading and writing it as little-endian doubles, sorting it and
//! summing it exactly.

use crate::catalog::{seed_text, CHUNK};
use crate::dist::{Sampler, D};
use crate::sha256::Sha256;
use std::fs::File;
use std::io::{BufReader, BufWriter, Read, Write};

pub fn threads() -> usize {
    std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(1)
}

fn chunk(name: &str, stream: &str, dist: &D, k: u64, out: &mut [f64]) {
    let mut sampler = Sampler::new(Sha256::seed(&seed_text(name, stream, k)));
    for slot in out.iter_mut() {
        *slot = sampler.draw(dist);
    }
}

/// The first n values of a stream. Chunks are generated on several threads; the result does not
/// depend on how many.
pub fn generate(name: &str, stream: &str, dist: &D, n: u64) -> Vec<f64> {
    let mut values = vec![0.0f64; n as usize];
    let chunks: Vec<(u64, &mut [f64])> = values
        .chunks_mut(CHUNK as usize)
        .enumerate()
        .map(|(k, c)| (k as u64, c))
        .collect();
    let workers = threads().min(chunks.len().max(1));
    let queue = std::sync::Mutex::new(chunks.into_iter());
    std::thread::scope(|scope| {
        for _ in 0..workers {
            scope.spawn(|| loop {
                let next = queue.lock().unwrap().next();
                match next {
                    Some((k, out)) => chunk(name, stream, dist, k, out),
                    None => break,
                }
            });
        }
    });
    values
}

pub fn write_file(path: &str, values: &[f64]) -> std::io::Result<()> {
    let mut w = BufWriter::with_capacity(1 << 20, File::create(path)?);
    for v in values {
        w.write_all(&v.to_le_bytes())?;
    }
    w.flush()
}

pub fn read_file(path: &str, limit: u64) -> std::io::Result<Vec<f64>> {
    let file = File::open(path)?;
    let n = (file.metadata()?.len() / 8).min(limit) as usize;
    let mut r = BufReader::with_capacity(1 << 20, file);
    let mut values = Vec::with_capacity(n);
    let mut buf = [0u8; 8];
    for _ in 0..n {
        r.read_exact(&mut buf)?;
        values.push(f64::from_le_bytes(buf));
    }
    Ok(values)
}

/// The SHA-256 of the values as little-endian doubles, at each of the given prefix sizes.
pub fn prefix_hashes(values: &[f64], sizes: &[u64]) -> Vec<String> {
    let mut hash = Sha256::new();
    let mut done = 0usize;
    let mut out = Vec::new();
    let mut buf = Vec::with_capacity(8 << 13);
    for size in sizes {
        let end = *size as usize;
        for block in values[done..end].chunks(1 << 13) {
            buf.clear();
            for v in block {
                buf.extend_from_slice(&v.to_le_bytes());
            }
            hash.update(&buf);
        }
        done = end;
        out.push(hash.hex());
    }
    out
}

fn merge(a: &[f64], b: &[f64], out: &mut Vec<f64>) {
    let (mut i, mut j) = (0, 0);
    while i < a.len() && j < b.len() {
        if b[j].total_cmp(&a[i]).is_lt() {
            out.push(b[j]);
            j += 1;
        } else {
            out.push(a[i]);
            i += 1;
        }
    }
    out.extend_from_slice(&a[i..]);
    out.extend_from_slice(&b[j..]);
}

/// A sorted copy, in IEEE total order (so −0.0 sorts before +0.0).
pub fn sorted(values: &[f64]) -> Vec<f64> {
    let mut v = values.to_vec();
    if v.len() < 2_000_000 || threads() < 4 {
        v.sort_unstable_by(|a, b| a.total_cmp(b));
        return v;
    }
    let quarter = v.len() / 4;
    {
        let (a, rest) = v.split_at_mut(quarter);
        let (b, rest) = rest.split_at_mut(quarter);
        let (c, d) = rest.split_at_mut(quarter);
        std::thread::scope(|s| {
            for part in [a, b, c, d] {
                s.spawn(move || part.sort_unstable_by(|x, y| x.total_cmp(y)));
            }
        });
    }
    let mut left = Vec::with_capacity(2 * quarter);
    let mut right = Vec::with_capacity(v.len() - 2 * quarter);
    std::thread::scope(|s| {
        s.spawn(|| merge(&v[..quarter], &v[quarter..2 * quarter], &mut left));
        s.spawn(|| merge(&v[2 * quarter..3 * quarter], &v[3 * quarter..], &mut right));
    });
    let mut out = Vec::with_capacity(v.len());
    drop(v);
    merge(&left, &right, &mut out);
    out
}

/// An exact sum of doubles, rounded once to nearest (ties to even) at the end: Shewchuk's
/// algorithm, as in Python's `math.fsum`. Returns None if the exact sum is too large for a
/// double.
pub fn exact_sum(values: impl Iterator<Item = f64>) -> Option<f64> {
    let mut partials: Vec<f64> = Vec::new();
    for mut x in values {
        let mut kept = 0;
        for j in 0..partials.len() {
            let mut y = partials[j];
            if x.abs() < y.abs() {
                std::mem::swap(&mut x, &mut y);
            }
            let hi = x + y;
            if hi.is_infinite() {
                return None;
            }
            let lo = y - (hi - x);
            if lo != 0.0 {
                partials[kept] = lo;
                kept += 1;
            }
            x = hi;
        }
        partials.truncate(kept);
        partials.push(x);
    }
    let mut n = partials.len();
    if n == 0 {
        return Some(0.0);
    }
    n -= 1;
    let mut hi = partials[n];
    let mut lo = 0.0;
    while n > 0 {
        let x = hi;
        n -= 1;
        let y = partials[n];
        hi = x + y;
        let yr = hi - x;
        lo = y - yr;
        if lo != 0.0 {
            break;
        }
    }
    if n > 0 && ((lo < 0.0 && partials[n - 1] < 0.0) || (lo > 0.0 && partials[n - 1] > 0.0)) {
        let y = lo * 2.0;
        let x = hi + y;
        if y == x - hi {
            hi = x;
        }
    }
    if hi.is_infinite() {
        return None;
    }
    Some(if hi == 0.0 { 0.0 } else { hi })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exact_sum_cancels_and_rounds_once() {
        assert_eq!(exact_sum([1e100, 1.0, -1e100].into_iter()), Some(1.0));
        assert_eq!(exact_sum([0.1; 10].into_iter()), Some(1.0));
        assert_eq!(exact_sum([f64::MAX, f64::MAX].into_iter()), None);
        assert_eq!(exact_sum([f64::MAX, f64::MAX, -f64::MAX].into_iter()), None);
    }

    #[test]
    fn sizes_are_prefixes_and_thread_count_does_not_matter() {
        let d = D::LogNormal(0.0, 1.0);
        let big = generate("test", "main", &d, 2_500_000);
        let small = generate("test", "main", &d, 1000);
        assert_eq!(&big[..1000], &small[..]);
        let s = sorted(&big);
        assert!(s.windows(2).all(|w| w[0] <= w[1]));
    }
}
