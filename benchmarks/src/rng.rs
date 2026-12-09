//! The random-number generator and the distributions built on it.
//!
//! Everything here is plain IEEE 754 arithmetic (add, subtract, multiply, divide, square root)
//! plus fdlibm's `log` and `exp` from the released crate. No platform math library is called, so
//! a dataset is the same bits on every machine.
//!
//! - Bits: xoshiro256++ (Blackman and Vigna), its state filled by SplitMix64 from a 64-bit seed.
//! - Uniform on (0, 1): `(k + 0.5) / 2^52` for a 52-bit k, so 0 and 1 never occur.
//! - Normal: Marsaglia's polar method.
//! - Gamma: Marsaglia and Tsang (2000), with the usual boost for shapes below 1.
//! - Poisson: Knuth's multiplication method, in steps of at most 30.

use eulersketch::fdlibm::{exp, log};

pub struct Rng {
    s: [u64; 4],
    spare: Option<f64>,
}

impl Rng {
    pub fn from_seed(seed: u64) -> Rng {
        let mut x = seed;
        let mut next = || {
            x = x.wrapping_add(0x9E37_79B9_7F4A_7C15);
            let mut z = x;
            z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
            z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
            z ^ (z >> 31)
        };
        Rng {
            s: [next(), next(), next(), next()],
            spare: None,
        }
    }

    #[inline]
    pub fn next_u64(&mut self) -> u64 {
        let s = &mut self.s;
        let result = s[0].wrapping_add(s[3]).rotate_left(23).wrapping_add(s[0]);
        let t = s[1] << 17;
        s[2] ^= s[0];
        s[3] ^= s[1];
        s[1] ^= s[2];
        s[0] ^= s[3];
        s[2] ^= t;
        s[3] = s[3].rotate_left(45);
        result
    }

    /// Uniform on the open interval (0, 1).
    #[inline]
    pub fn open01(&mut self) -> f64 {
        ((self.next_u64() >> 12) as f64 + 0.5) * (1.0 / 4_503_599_627_370_496.0)
    }

    /// A whole number from 0 to n − 1, each equally likely.
    pub fn below(&mut self, n: u64) -> u64 {
        let zone = u64::MAX - (u64::MAX % n + 1) % n;
        loop {
            let v = self.next_u64();
            if v <= zone {
                return v % n;
            }
        }
    }

    pub fn normal(&mut self) -> f64 {
        if let Some(v) = self.spare.take() {
            return v;
        }
        loop {
            let u = 2.0 * self.open01() - 1.0;
            let v = 2.0 * self.open01() - 1.0;
            let r = u * u + v * v;
            if r < 1.0 && r > 0.0 {
                let f = (-2.0 * log(r) / r).sqrt();
                self.spare = Some(v * f);
                return u * f;
            }
        }
    }

    /// Exponential with mean 1.
    pub fn exponential(&mut self) -> f64 {
        -log(self.open01())
    }

    /// Gamma with the given shape and scale 1.
    pub fn gamma(&mut self, shape: f64) -> f64 {
        if shape < 1.0 {
            let boost = exp(log(self.open01()) / shape);
            return self.gamma(shape + 1.0) * boost;
        }
        let d = shape - 1.0 / 3.0;
        let c = 1.0 / (9.0 * d).sqrt();
        loop {
            let x = self.normal();
            let v = 1.0 + c * x;
            if v <= 0.0 {
                continue;
            }
            let v = v * v * v;
            let u = self.open01();
            let x2 = x * x;
            if u < 1.0 - 0.0331 * x2 * x2 {
                return d * v;
            }
            if log(u) < 0.5 * x2 + d * (1.0 - v + log(v)) {
                return d * v;
            }
        }
    }

    pub fn poisson(&mut self, mut lambda: f64) -> f64 {
        let mut total = 0.0;
        while lambda > 30.0 {
            total += self.poisson_small(30.0);
            lambda -= 30.0;
        }
        total + self.poisson_small(lambda)
    }

    fn poisson_small(&mut self, lambda: f64) -> f64 {
        let limit = exp(-lambda);
        let mut k = 0.0;
        let mut p = 1.0;
        loop {
            p *= self.open01();
            if p <= limit {
                return k;
            }
            k += 1.0;
        }
    }
}
