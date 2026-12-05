//! fdlibm 5.3's `log` and `exp`, ported line for line from `e_log.c` and `e_exp.c`.
//!
//! These are the algorithms behind Java's `StrictMath.log` and `StrictMath.exp`. docs/SPEC.md
//! requires them everywhere, so that every implementation puts a value in the same bucket and
//! returns the same quantile, bit for bit. `f64::ln` and `f64::exp` call the platform's math
//! library, which can differ in the last bit, and must never be used for sketch arithmetic.
//!
//! The statements below keep fdlibm's order of operations. Rust evaluates `f64` arithmetic as
//! plain IEEE 754 double precision and never fuses a multiply and an add on its own, so the
//! results match on every target with standard double arithmetic. Do not rearrange an
//! expression here, and do not introduce `mul_add`.
//!
//! The module is public so that a caller can check the functions against the `log` and `exp`
//! vectors of the conformance suite.
//!
//! The original source carries this notice:
//!
//! ```text
//! Copyright (C) 1993 by Sun Microsystems, Inc. All rights reserved.
//!
//! Developed at SunSoft, a Sun Microsystems, Inc. business.
//! Permission to use, copy, modify, and distribute this
//! software is freely granted, provided that this notice
//! is preserved.
//! ```

/// The high 32 bits of a double, as fdlibm's signed `__HI(x)`.
#[inline]
fn high_word(x: f64) -> i32 {
    (x.to_bits() >> 32) as i32
}

/// The low 32 bits of a double, as fdlibm's unsigned `__LO(x)`.
#[inline]
fn low_word(x: f64) -> u32 {
    x.to_bits() as u32
}

/// `x` with its high 32 bits replaced, as an assignment to fdlibm's `__HI(x)`.
#[inline]
fn with_high_word(x: f64, high: i32) -> f64 {
    f64::from_bits((x.to_bits() & 0x0000_0000_ffff_ffff) | ((high as u32 as u64) << 32))
}

const LN2_HI: f64 = f64::from_bits(0x3fe6_2e42_fee0_0000); // 6.93147180369123816490e-01
const LN2_LO: f64 = f64::from_bits(0x3dea_39ef_3579_3c76); // 1.90821492927058770002e-10
const TWO54: f64 = f64::from_bits(0x4350_0000_0000_0000); // 1.80143985094819840000e+16
const LG1: f64 = f64::from_bits(0x3fe5_5555_5555_5593); // 6.666666666666735130e-01
const LG2: f64 = f64::from_bits(0x3fd9_9999_9997_fa04); // 3.999999999940941908e-01
const LG3: f64 = f64::from_bits(0x3fd2_4924_9422_9359); // 2.857142874366239149e-01
const LG4: f64 = f64::from_bits(0x3fcc_71c5_1d8e_78af); // 2.222219843214978396e-01
const LG5: f64 = f64::from_bits(0x3fc7_4664_96cb_03de); // 1.818357216161805012e-01
const LG6: f64 = f64::from_bits(0x3fc3_9a09_d078_c69f); // 1.531383769920937332e-01
const LG7: f64 = f64::from_bits(0x3fc2_f112_df3e_5244); // 1.479819860511658591e-01

/// The natural logarithm, fdlibm 5.3's `__ieee754_log`.
///
/// Returns minus infinity for ±0, NaN for a negative argument, and the argument itself for
/// positive infinity or NaN, as fdlibm does.
#[allow(clippy::excessive_precision)] // 0.33333333333333333 is fdlibm's own spelling
pub fn log(x: f64) -> f64 {
    let mut x = x;
    let mut hx: i32 = high_word(x);
    let lx: u32 = low_word(x);

    let mut k: i32 = 0;
    if hx < 0x0010_0000 {
        // x < 2**-1022
        if ((hx & 0x7fff_ffff) as u32 | lx) == 0 {
            return f64::NEG_INFINITY; // log(+-0) = -inf
        }
        if hx < 0 {
            return f64::NAN; // log(-#) = NaN
        }
        k -= 54;
        x *= TWO54; // subnormal number, scale up x
        hx = high_word(x);
    }
    if hx >= 0x7ff0_0000 {
        return x + x;
    }
    k += (hx >> 20) - 1023;
    hx &= 0x000f_ffff;
    let mut i: i32 = (hx + 0x95f64) & 0x10_0000;
    x = with_high_word(x, hx | (i ^ 0x3ff0_0000)); // normalize x or x/2
    k += i >> 20;
    let f: f64 = x - 1.0;
    if (0x000f_ffff & (2 + hx)) < 3 {
        // |f| < 2**-20
        if f == 0.0 {
            if k == 0 {
                return 0.0;
            }
            let dk = k as f64;
            return dk * LN2_HI + dk * LN2_LO;
        }
        let r: f64 = f * f * (0.5 - 0.33333333333333333 * f);
        if k == 0 {
            return f - r;
        }
        let dk = k as f64;
        return dk * LN2_HI - ((r - dk * LN2_LO) - f);
    }
    let s: f64 = f / (2.0 + f);
    let dk: f64 = k as f64;
    let z: f64 = s * s;
    i = hx - 0x6147a;
    let w: f64 = z * z;
    let j: i32 = 0x6b851 - hx;
    let t1: f64 = w * (LG2 + w * (LG4 + w * LG6));
    let t2: f64 = z * (LG1 + w * (LG3 + w * (LG5 + w * LG7)));
    i |= j;
    let r: f64 = t2 + t1;
    if i > 0 {
        let hfsq: f64 = 0.5 * f * f;
        if k == 0 {
            f - (hfsq - s * (hfsq + r))
        } else {
            dk * LN2_HI - ((hfsq - (s * (hfsq + r) + dk * LN2_LO)) - f)
        }
    } else if k == 0 {
        f - s * (f - r)
    } else {
        dk * LN2_HI - ((s * (f - r) - dk * LN2_LO) - f)
    }
}

const HALF: [f64; 2] = [0.5, -0.5];
const HUGE: f64 = 1.0e+300;
const TWOM1000: f64 = f64::from_bits(0x0170_0000_0000_0000); // 2**-1000
const O_THRESHOLD: f64 = f64::from_bits(0x4086_2e42_fefa_39ef); // 7.09782712893383973096e+02
const U_THRESHOLD: f64 = f64::from_bits(0xc087_4910_d52d_3051); // -7.45133219101941108420e+02
const LN2HI: [f64; 2] = [
    f64::from_bits(0x3fe6_2e42_fee0_0000), // 6.93147180369123816490e-01
    f64::from_bits(0xbfe6_2e42_fee0_0000),
];
const LN2LO: [f64; 2] = [
    f64::from_bits(0x3dea_39ef_3579_3c76), // 1.90821492927058770002e-10
    f64::from_bits(0xbdea_39ef_3579_3c76),
];
const INVLN2: f64 = f64::from_bits(0x3ff7_1547_652b_82fe); // 1.44269504088896338700e+00
const P1: f64 = f64::from_bits(0x3fc5_5555_5555_553e); // 1.66666666666666019037e-01
const P2: f64 = f64::from_bits(0xbf66_c16c_16be_bd93); // -2.77777777770155933842e-03
const P3: f64 = f64::from_bits(0x3f11_566a_af25_de2c); // 6.61375632143793436117e-05
const P4: f64 = f64::from_bits(0xbebb_bd41_c5d2_6bf1); // -1.65339022054652515390e-06
const P5: f64 = f64::from_bits(0x3e66_3769_72be_a4d0); // 4.13813679705723846039e-08

/// The exponential function, fdlibm 5.3's `__ieee754_exp`.
///
/// Overflows to positive infinity above about 709.78 and underflows to 0 below about −745.13,
/// as fdlibm does.
pub fn exp(x: f64) -> f64 {
    let mut x = x;
    let mut hi: f64 = 0.0;
    let mut lo: f64 = 0.0;
    let mut k: i32 = 0;

    let mut hx: u32 = high_word(x) as u32;
    let xsb: usize = ((hx >> 31) & 1) as usize; // sign bit of x
    hx &= 0x7fff_ffff; // high word of |x|

    // filter out non-finite argument
    if hx >= 0x4086_2e42 {
        // if |x| >= 709.78...
        if hx >= 0x7ff0_0000 {
            if ((hx & 0xf_ffff) | low_word(x)) != 0 {
                return x + x; // NaN
            }
            return if xsb == 0 { x } else { 0.0 }; // exp(+-inf) = {inf, 0}
        }
        if x > O_THRESHOLD {
            return HUGE * HUGE; // overflow
        }
        if x < U_THRESHOLD {
            return TWOM1000 * TWOM1000; // underflow
        }
    }

    // argument reduction
    if hx > 0x3fd6_2e42 {
        // if |x| > 0.5 ln2
        if hx < 0x3ff0_a2b2 {
            // and |x| < 1.5 ln2
            hi = x - LN2HI[xsb];
            lo = LN2LO[xsb];
            k = 1 - (xsb as i32) - (xsb as i32);
        } else {
            k = (INVLN2 * x + HALF[xsb]) as i32;
            let t: f64 = k as f64;
            hi = x - t * LN2HI[0]; // t*ln2HI is exact here
            lo = t * LN2LO[0];
        }
        x = hi - lo;
    } else if hx < 0x3e30_0000 {
        // when |x| < 2**-28
        if HUGE + x > 1.0 {
            return 1.0 + x; // trigger inexact
        }
    }

    // x is now in primary range
    let t: f64 = x * x;
    let c: f64 = x - t * (P1 + t * (P2 + t * (P3 + t * (P4 + t * P5))));
    if k == 0 {
        return 1.0 - ((x * c) / (c - 2.0) - x);
    }
    let y: f64 = 1.0 - ((lo - (x * c) / (2.0 - c)) - hi);
    if k >= -1021 {
        // add k to y's exponent
        with_high_word(y, high_word(y).wrapping_add(k << 20))
    } else {
        with_high_word(y, high_word(y).wrapping_add((k + 1000) << 20)) * TWOM1000
    }
}

#[cfg(test)]
mod tests {
    use super::{exp, log};

    #[test]
    fn known_values() {
        assert_eq!(log(1.0).to_bits(), 0.0f64.to_bits());
        assert_eq!(log(2.0).to_bits(), 0x3fe6_2e42_fefa_39ef);
        assert_eq!(exp(0.0).to_bits(), 1.0f64.to_bits());
        // 1 / s at m = 16 gives gamma (docs/CONFORMANCE.md, math/exp-gamma-m16).
        assert_eq!(
            exp(f64::from_bits(0x3f94_7ae1_47ae_147b)).to_bits(),
            0x3ff0_52be_a3ec_0132
        );
    }

    #[test]
    fn special_arguments() {
        assert_eq!(log(0.0), f64::NEG_INFINITY);
        assert_eq!(log(-0.0), f64::NEG_INFINITY);
        assert!(log(-1.0).is_nan());
        assert!(log(f64::NAN).is_nan());
        assert_eq!(log(f64::INFINITY), f64::INFINITY);
        assert_eq!(exp(f64::INFINITY), f64::INFINITY);
        assert_eq!(exp(f64::NEG_INFINITY), 0.0);
        assert!(exp(f64::NAN).is_nan());
        assert_eq!(exp(710.0), f64::INFINITY);
        assert_eq!(exp(-746.0), 0.0);
    }
}
