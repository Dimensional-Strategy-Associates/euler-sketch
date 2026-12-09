//! fdlibm 5.3's `log`, `exp` and `erfc`, ported line for line from `e_log.c`, `e_exp.c` and
//! `s_erf.c`.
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

const ERFC_TINY: f64 = 1e-300;
const ERX: f64 = f64::from_bits(0x3feb_0ac1_6000_0000); // 8.45062911510467529297e-01
const PP0: f64 = f64::from_bits(0x3fc0_6eba_8214_db68); // 1.28379167095512558561e-01
const PP1: f64 = f64::from_bits(0xbfd4_cd7d_691c_b913); // -3.25042107247001499370e-01
const PP2: f64 = f64::from_bits(0xbf9d_2a51_dbd7_194f); // -2.84817495755985104766e-02
const PP3: f64 = f64::from_bits(0xbf77_a291_2366_68e4); // -5.77027029648944159157e-03
const PP4: f64 = f64::from_bits(0xbef8_ead6_1200_16ac); // -2.37630166566501626084e-05
const QQ1: f64 = f64::from_bits(0x3fd9_7779_cdda_dc09); // 3.97917223959155352819e-01
const QQ2: f64 = f64::from_bits(0x3fb0_a54c_5536_ceba); // 6.50222499887672944485e-02
const QQ3: f64 = f64::from_bits(0x3f74_d022_c4d3_6b0f); // 5.08130628187576562776e-03
const QQ4: f64 = f64::from_bits(0x3f21_5dc9_221c_1a10); // 1.32494738004321644526e-04
const QQ5: f64 = f64::from_bits(0xbed0_9c43_42a2_6120); // -3.96022827877536812320e-06
const PA0: f64 = f64::from_bits(0xbf63_59b8_bef7_7538); // -2.36211856075265944077e-03
const PA1: f64 = f64::from_bits(0x3fda_8d00_ad92_b34d); // 4.14856118683748331666e-01
const PA2: f64 = f64::from_bits(0xbfd7_d240_fbb8_c3f1); // -3.72207876035701323847e-01
const PA3: f64 = f64::from_bits(0x3fd4_5fca_8051_20e4); // 3.18346619901161753674e-01
const PA4: f64 = f64::from_bits(0xbfbc_6398_3d3e_28ec); // -1.10894694282396677476e-01
const PA5: f64 = f64::from_bits(0x3fa2_2a36_5997_95eb); // 3.54783043256182359371e-02
const PA6: f64 = f64::from_bits(0xbf61_bf38_0a96_073f); // -2.16637559486879084300e-03
const QA1: f64 = f64::from_bits(0x3fbb_3e66_18ee_e323); // 1.06420880400844228286e-01
const QA2: f64 = f64::from_bits(0x3fe1_4af0_92eb_6f33); // 5.40397917702171048937e-01
const QA3: f64 = f64::from_bits(0x3fb2_635c_d99f_e9a7); // 7.18286544141962662868e-02
const QA4: f64 = f64::from_bits(0x3fc0_2660_e763_351f); // 1.26171219808761642112e-01
const QA5: f64 = f64::from_bits(0x3f8b_edc2_6b51_dd1c); // 1.36370839120290507362e-02
const QA6: f64 = f64::from_bits(0x3f88_8b54_5735_151d); // 1.19844998467991074170e-02
const RA0: f64 = f64::from_bits(0xbf84_3412_600d_6435); // -9.86494403484714822705e-03
const RA1: f64 = f64::from_bits(0xbfe6_3416_e4ba_7360); // -6.93858572707181764372e-01
const RA2: f64 = f64::from_bits(0xc025_1e04_41b0_e726); // -1.05586262253232909814e+01
const RA3: f64 = f64::from_bits(0xc04f_300a_e4cb_a38d); // -6.23753324503260060396e+01
const RA4: f64 = f64::from_bits(0xc064_4cb1_8428_2266); // -1.62396669462573470355e+02
const RA5: f64 = f64::from_bits(0xc067_135c_ebcc_abb2); // -1.84605092906711035994e+02
const RA6: f64 = f64::from_bits(0xc054_5265_57e4_d2f2); // -8.12874355063065934246e+01
const RA7: f64 = f64::from_bits(0xc023_a0ef_c69a_c25c); // -9.81432934416914548592e+00
const SA1: f64 = f64::from_bits(0x4033_a6b9_bd70_7687); // 1.96512716674392571292e+01
const SA2: f64 = f64::from_bits(0x4061_350c_526a_e721); // 1.37657754143519042600e+02
const SA3: f64 = f64::from_bits(0x407b_290d_d58a_1a71); // 4.34565877475229228821e+02
const SA4: f64 = f64::from_bits(0x4084_2b19_21ec_2868); // 6.45387271733267880336e+02
const SA5: f64 = f64::from_bits(0x407a_d021_5770_0314); // 4.29008140027567833386e+02
const SA6: f64 = f64::from_bits(0x405b_28a3_ee48_ae2c); // 1.08635005541779435134e+02
const SA7: f64 = f64::from_bits(0x401a_47ef_8e48_4a93); // 6.57024977031928170135e+00
const SA8: f64 = f64::from_bits(0xbfae_eff2_ee74_9a62); // -6.04244152148580987438e-02
const RB0: f64 = f64::from_bits(0xbf84_3412_39e8_6f4a); // -9.86494292470009928597e-03
const RB1: f64 = f64::from_bits(0xbfe9_93ba_70c2_85de); // -7.99283237680523006574e-01
const RB2: f64 = f64::from_bits(0xc031_c209_555f_995a); // -1.77579549177547519889e+01
const RB3: f64 = f64::from_bits(0xc064_145d_43c5_ed98); // -1.60636384855821916062e+02
const RB4: f64 = f64::from_bits(0xc083_ec88_1375_f228); // -6.37566443368389627722e+02
const RB5: f64 = f64::from_bits(0xc090_0461_6a2e_5992); // -1.02509513161107724954e+03
const RB6: f64 = f64::from_bits(0xc07e_384e_9bdc_383f); // -4.83519191608651397019e+02
const SB1: f64 = f64::from_bits(0x403e_568b_261d_5190); // 3.03380607434824582924e+01
const SB2: f64 = f64::from_bits(0x4074_5cae_221b_9f0a); // 3.25792512996573918826e+02
const SB3: f64 = f64::from_bits(0x4098_02eb_189d_5118); // 1.53672958608443695994e+03
const SB4: f64 = f64::from_bits(0x40a8_ffb7_688c_246a); // 3.19985821950859553908e+03
const SB5: f64 = f64::from_bits(0x40a3_f219_cedf_3be6); // 2.55305040643316442583e+03
const SB6: f64 = f64::from_bits(0x407d_a874_e79f_e763); // 4.74528541206955367215e+02
const SB7: f64 = f64::from_bits(0xc036_70e2_4271_2d62); // -2.24409524465858183362e+01

/// The complementary error function, fdlibm 5.3's `erfc` from `s_erf.c`, ported line for line.
/// The two-sample tests take their p-values from it.
///
/// erfc(NaN) is NaN, erfc(+∞) is 0 and erfc(−∞) is 2, as fdlibm gives.
pub fn erfc(x: f64) -> f64 {
    let hx: i32 = high_word(x);
    let ix: i32 = hx & 0x7fff_ffff;
    if ix >= 0x7ff0_0000 {
        // erfc(nan)=nan, erfc(+-inf)=0,2
        return (((hx as u32) >> 31) << 1) as f64 + 1.0 / x;
    }

    if ix < 0x3feb_0000 {
        // |x|<0.84375
        if ix < 0x3c70_0000 {
            // |x|<2**-56
            return 1.0 - x;
        }
        let z = x * x;
        let r = PP0 + z * (PP1 + z * (PP2 + z * (PP3 + z * PP4)));
        let s = 1.0 + z * (QQ1 + z * (QQ2 + z * (QQ3 + z * (QQ4 + z * QQ5))));
        let y = r / s;
        if hx < 0x3fd0_0000 {
            // x<1/4
            return 1.0 - (x + x * y);
        } else {
            let mut r = x * y;
            r += x - 0.5;
            return 0.5 - r;
        }
    }
    if ix < 0x3ff4_0000 {
        // 0.84375 <= |x| < 1.25
        let s = x.abs() - 1.0;
        let p = PA0 + s * (PA1 + s * (PA2 + s * (PA3 + s * (PA4 + s * (PA5 + s * PA6)))));
        let q = 1.0 + s * (QA1 + s * (QA2 + s * (QA3 + s * (QA4 + s * (QA5 + s * QA6)))));
        if hx >= 0 {
            let z = 1.0 - ERX;
            return z - p / q;
        } else {
            let z = ERX + p / q;
            return 1.0 + z;
        }
    }
    if ix < 0x403c_0000 {
        // |x|<28
        let x = x.abs();
        let s = 1.0 / (x * x);
        let (r, big_s) = if ix < 0x4006_db6d {
            // |x| < 1/.35 ~ 2.857143
            let r = RA0
                + s * (RA1 + s * (RA2 + s * (RA3 + s * (RA4 + s * (RA5 + s * (RA6 + s * RA7))))));
            let big_s = 1.0
                + s * (SA1
                    + s * (SA2
                        + s * (SA3 + s * (SA4 + s * (SA5 + s * (SA6 + s * (SA7 + s * SA8)))))));
            (r, big_s)
        } else {
            // |x| >= 1/.35 ~ 2.857143
            if hx < 0 && ix >= 0x4018_0000 {
                return 2.0 - ERFC_TINY; // x < -6
            }
            let r = RB0 + s * (RB1 + s * (RB2 + s * (RB3 + s * (RB4 + s * (RB5 + s * RB6)))));
            let big_s = 1.0
                + s * (SB1 + s * (SB2 + s * (SB3 + s * (SB4 + s * (SB5 + s * (SB6 + s * SB7))))));
            (r, big_s)
        };
        // z is x with its low word cleared.
        let z = f64::from_bits(x.to_bits() & 0xffff_ffff_0000_0000);
        let r = exp(-z * z - 0.5625) * exp((z - x) * (z + x) + r / big_s);
        if hx > 0 {
            r / x
        } else {
            2.0 - r / x
        }
    } else if hx > 0 {
        ERFC_TINY * ERFC_TINY
    } else {
        2.0 - ERFC_TINY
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
