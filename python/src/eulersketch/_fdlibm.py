"""fdlibm 5.3's ``log``, ``exp`` and ``erfc``, ported line for line from ``e_log.c``,
``e_exp.c`` and ``s_erf.c``.

These are the algorithms behind Java's ``StrictMath.log`` and ``StrictMath.exp``. docs/SPEC.md
requires them everywhere, so that every implementation puts a value in the same bucket and
returns the same quantile, bit for bit. ``math.log`` and ``math.exp`` call the platform's math
library, which can differ in the last bit, and must never be used for sketch arithmetic.

The statements below keep fdlibm's order of operations. Every Python float operation is one
correctly rounded IEEE 754 double operation, and Python never fuses a multiply and an add, so
the results match on every platform. Do not rearrange an expression here.

The original source carries this notice::

    Copyright (C) 1993 by Sun Microsystems, Inc. All rights reserved.

    Developed at SunSoft, a Sun Microsystems, Inc. business.
    Permission to use, copy, modify, and distribute this
    software is freely granted, provided that this notice
    is preserved.
"""

import struct

_DOUBLE = struct.Struct("<d")
_UINT64 = struct.Struct("<Q")

_INFINITY = float("inf")
_NAN = float("nan")


def to_bits(x: float) -> int:
    """The 64 bits of a double, as an unsigned whole number."""
    return _UINT64.unpack(_DOUBLE.pack(x))[0]


def from_bits(bits: int) -> float:
    """The double with the given 64 bits."""
    return _DOUBLE.unpack(_UINT64.pack(bits))[0]


def _high_word(bits: int) -> int:
    """The high 32 bits of a double's bits, as fdlibm's signed ``__HI(x)``."""
    high = bits >> 32
    return high - 0x1_0000_0000 if high >= 0x8000_0000 else high


def _with_high_word(bits: int, high: int) -> float:
    """The double whose high 32 bits are replaced, as an assignment to fdlibm's ``__HI(x)``."""
    return from_bits((bits & 0xFFFF_FFFF) | ((high & 0xFFFF_FFFF) << 32))


_LN2_HI = from_bits(0x3FE62E42FEE00000)  # 6.93147180369123816490e-01
_LN2_LO = from_bits(0x3DEA39EF35793C76)  # 1.90821492927058770002e-10
_TWO54 = from_bits(0x4350000000000000)  # 1.80143985094819840000e+16
_LG1 = from_bits(0x3FE5555555555593)  # 6.666666666666735130e-01
_LG2 = from_bits(0x3FD999999997FA04)  # 3.999999999940941908e-01
_LG3 = from_bits(0x3FD2492494229359)  # 2.857142874366239149e-01
_LG4 = from_bits(0x3FCC71C51D8E78AF)  # 2.222219843214978396e-01
_LG5 = from_bits(0x3FC7466496CB03DE)  # 1.818357216161805012e-01
_LG6 = from_bits(0x3FC39A09D078C69F)  # 1.531383769920937332e-01
_LG7 = from_bits(0x3FC2F112DF3E5244)  # 1.479819860511658591e-01


def log(x: float) -> float:
    """The natural logarithm, fdlibm 5.3's ``__ieee754_log``.

    Returns minus infinity for +0 and -0, NaN for a negative argument, and the argument itself
    for positive infinity or NaN, as fdlibm does.
    """
    bits = to_bits(x)
    hx = _high_word(bits)
    lx = bits & 0xFFFF_FFFF

    k = 0
    if hx < 0x00100000:  # x < 2**-1022
        if ((hx & 0x7FFFFFFF) | lx) == 0:
            return -_INFINITY  # log(+-0) = -inf
        if hx < 0:
            return _NAN  # log(-#) = NaN
        k -= 54
        x *= _TWO54  # subnormal number, scale up x
        bits = to_bits(x)
        hx = _high_word(bits)
    if hx >= 0x7FF00000:
        return x + x
    k += (hx >> 20) - 1023
    hx &= 0x000FFFFF
    i = (hx + 0x95F64) & 0x100000
    x = _with_high_word(bits, hx | (i ^ 0x3FF00000))  # normalize x or x/2
    k += i >> 20
    f = x - 1.0
    if (0x000FFFFF & (2 + hx)) < 3:  # |f| < 2**-20
        if f == 0.0:
            if k == 0:
                return 0.0
            dk = float(k)
            return dk * _LN2_HI + dk * _LN2_LO
        r = f * f * (0.5 - 0.33333333333333333 * f)
        if k == 0:
            return f - r
        dk = float(k)
        return dk * _LN2_HI - ((r - dk * _LN2_LO) - f)
    s = f / (2.0 + f)
    dk = float(k)
    z = s * s
    i = hx - 0x6147A
    w = z * z
    j = 0x6B851 - hx
    t1 = w * (_LG2 + w * (_LG4 + w * _LG6))
    t2 = z * (_LG1 + w * (_LG3 + w * (_LG5 + w * _LG7)))
    i |= j
    r = t2 + t1
    if i > 0:
        hfsq = 0.5 * f * f
        if k == 0:
            return f - (hfsq - s * (hfsq + r))
        return dk * _LN2_HI - ((hfsq - (s * (hfsq + r) + dk * _LN2_LO)) - f)
    if k == 0:
        return f - s * (f - r)
    return dk * _LN2_HI - ((s * (f - r) - dk * _LN2_LO) - f)


_HALF = (0.5, -0.5)
_HUGE = 1.0e300
_TWOM1000 = from_bits(0x0170000000000000)  # 2**-1000
_O_THRESHOLD = from_bits(0x40862E42FEFA39EF)  # 7.09782712893383973096e+02
_U_THRESHOLD = from_bits(0xC0874910D52D3051)  # -7.45133219101941108420e+02
_LN2HI = (
    from_bits(0x3FE62E42FEE00000),  # 6.93147180369123816490e-01
    from_bits(0xBFE62E42FEE00000),
)
_LN2LO = (
    from_bits(0x3DEA39EF35793C76),  # 1.90821492927058770002e-10
    from_bits(0xBDEA39EF35793C76),
)
_INVLN2 = from_bits(0x3FF71547652B82FE)  # 1.44269504088896338700e+00
_P1 = from_bits(0x3FC555555555553E)  # 1.66666666666666019037e-01
_P2 = from_bits(0xBF66C16C16BEBD93)  # -2.77777777770155933842e-03
_P3 = from_bits(0x3F11566AAF25DE2C)  # 6.61375632143793436117e-05
_P4 = from_bits(0xBEBBBD41C5D26BF1)  # -1.65339022054652515390e-06
_P5 = from_bits(0x3E66376972BEA4D0)  # 4.13813679705723846039e-08


def exp(x: float) -> float:
    """The exponential function, fdlibm 5.3's ``__ieee754_exp``.

    Overflows to positive infinity above about 709.78 and underflows to 0 below about -745.13,
    as fdlibm does.
    """
    hi = 0.0
    lo = 0.0
    k = 0

    bits = to_bits(x)
    hx = bits >> 32  # the high word, unsigned
    xsb = (hx >> 31) & 1  # sign bit of x
    hx &= 0x7FFFFFFF  # high word of |x|

    # filter out non-finite argument
    if hx >= 0x40862E42:  # if |x| >= 709.78...
        if hx >= 0x7FF00000:
            if ((hx & 0xFFFFF) | (bits & 0xFFFF_FFFF)) != 0:
                return x + x  # NaN
            return x if xsb == 0 else 0.0  # exp(+-inf) = {inf, 0}
        if x > _O_THRESHOLD:
            return _HUGE * _HUGE  # overflow
        if x < _U_THRESHOLD:
            return _TWOM1000 * _TWOM1000  # underflow

    # argument reduction
    if hx > 0x3FD62E42:  # if |x| > 0.5 ln2
        if hx < 0x3FF0A2B2:  # and |x| < 1.5 ln2
            hi = x - _LN2HI[xsb]
            lo = _LN2LO[xsb]
            k = 1 - xsb - xsb
        else:
            k = int(_INVLN2 * x + _HALF[xsb])  # int() truncates toward zero, as C does
            t = float(k)
            hi = x - t * _LN2HI[0]  # t*ln2HI is exact here
            lo = t * _LN2LO[0]
        x = hi - lo
    elif hx < 0x3E300000:  # when |x| < 2**-28
        if _HUGE + x > 1.0:
            return 1.0 + x  # trigger inexact

    # x is now in primary range
    t = x * x
    c = x - t * (_P1 + t * (_P2 + t * (_P3 + t * (_P4 + t * _P5))))
    if k == 0:
        return 1.0 - ((x * c) / (c - 2.0) - x)
    y = 1.0 - ((lo - (x * c) / (2.0 - c)) - hi)
    # add k to y's exponent
    y_bits = to_bits(y)
    if k >= -1021:
        return _with_high_word(y_bits, _high_word(y_bits) + (k << 20))
    return _with_high_word(y_bits, _high_word(y_bits) + ((k + 1000) << 20)) * _TWOM1000


_ERFC_TINY = 1e-300
_ERX = from_bits(0x3FEB0AC160000000)  # 8.45062911510467529297e-01
_PP0 = from_bits(0x3FC06EBA8214DB68)  # 1.28379167095512558561e-01
_PP1 = from_bits(0xBFD4CD7D691CB913)  # -3.25042107247001499370e-01
_PP2 = from_bits(0xBF9D2A51DBD7194F)  # -2.84817495755985104766e-02
_PP3 = from_bits(0xBF77A291236668E4)  # -5.77027029648944159157e-03
_PP4 = from_bits(0xBEF8EAD6120016AC)  # -2.37630166566501626084e-05
_QQ1 = from_bits(0x3FD97779CDDADC09)  # 3.97917223959155352819e-01
_QQ2 = from_bits(0x3FB0A54C5536CEBA)  # 6.50222499887672944485e-02
_QQ3 = from_bits(0x3F74D022C4D36B0F)  # 5.08130628187576562776e-03
_QQ4 = from_bits(0x3F215DC9221C1A10)  # 1.32494738004321644526e-04
_QQ5 = from_bits(0xBED09C4342A26120)  # -3.96022827877536812320e-06
_PA0 = from_bits(0xBF6359B8BEF77538)  # -2.36211856075265944077e-03
_PA1 = from_bits(0x3FDA8D00AD92B34D)  # 4.14856118683748331666e-01
_PA2 = from_bits(0xBFD7D240FBB8C3F1)  # -3.72207876035701323847e-01
_PA3 = from_bits(0x3FD45FCA805120E4)  # 3.18346619901161753674e-01
_PA4 = from_bits(0xBFBC63983D3E28EC)  # -1.10894694282396677476e-01
_PA5 = from_bits(0x3FA22A36599795EB)  # 3.54783043256182359371e-02
_PA6 = from_bits(0xBF61BF380A96073F)  # -2.16637559486879084300e-03
_QA1 = from_bits(0x3FBB3E6618EEE323)  # 1.06420880400844228286e-01
_QA2 = from_bits(0x3FE14AF092EB6F33)  # 5.40397917702171048937e-01
_QA3 = from_bits(0x3FB2635CD99FE9A7)  # 7.18286544141962662868e-02
_QA4 = from_bits(0x3FC02660E763351F)  # 1.26171219808761642112e-01
_QA5 = from_bits(0x3F8BEDC26B51DD1C)  # 1.36370839120290507362e-02
_QA6 = from_bits(0x3F888B545735151D)  # 1.19844998467991074170e-02
_RA0 = from_bits(0xBF843412600D6435)  # -9.86494403484714822705e-03
_RA1 = from_bits(0xBFE63416E4BA7360)  # -6.93858572707181764372e-01
_RA2 = from_bits(0xC0251E0441B0E726)  # -1.05586262253232909814e+01
_RA3 = from_bits(0xC04F300AE4CBA38D)  # -6.23753324503260060396e+01
_RA4 = from_bits(0xC0644CB184282266)  # -1.62396669462573470355e+02
_RA5 = from_bits(0xC067135CEBCCABB2)  # -1.84605092906711035994e+02
_RA6 = from_bits(0xC054526557E4D2F2)  # -8.12874355063065934246e+01
_RA7 = from_bits(0xC023A0EFC69AC25C)  # -9.81432934416914548592e+00
_SA1 = from_bits(0x4033A6B9BD707687)  # 1.96512716674392571292e+01
_SA2 = from_bits(0x4061350C526AE721)  # 1.37657754143519042600e+02
_SA3 = from_bits(0x407B290DD58A1A71)  # 4.34565877475229228821e+02
_SA4 = from_bits(0x40842B1921EC2868)  # 6.45387271733267880336e+02
_SA5 = from_bits(0x407AD02157700314)  # 4.29008140027567833386e+02
_SA6 = from_bits(0x405B28A3EE48AE2C)  # 1.08635005541779435134e+02
_SA7 = from_bits(0x401A47EF8E484A93)  # 6.57024977031928170135e+00
_SA8 = from_bits(0xBFAEEFF2EE749A62)  # -6.04244152148580987438e-02
_RB0 = from_bits(0xBF84341239E86F4A)  # -9.86494292470009928597e-03
_RB1 = from_bits(0xBFE993BA70C285DE)  # -7.99283237680523006574e-01
_RB2 = from_bits(0xC031C209555F995A)  # -1.77579549177547519889e+01
_RB3 = from_bits(0xC064145D43C5ED98)  # -1.60636384855821916062e+02
_RB4 = from_bits(0xC083EC881375F228)  # -6.37566443368389627722e+02
_RB5 = from_bits(0xC09004616A2E5992)  # -1.02509513161107724954e+03
_RB6 = from_bits(0xC07E384E9BDC383F)  # -4.83519191608651397019e+02
_SB1 = from_bits(0x403E568B261D5190)  # 3.03380607434824582924e+01
_SB2 = from_bits(0x40745CAE221B9F0A)  # 3.25792512996573918826e+02
_SB3 = from_bits(0x409802EB189D5118)  # 1.53672958608443695994e+03
_SB4 = from_bits(0x40A8FFB7688C246A)  # 3.19985821950859553908e+03
_SB5 = from_bits(0x40A3F219CEDF3BE6)  # 2.55305040643316442583e+03
_SB6 = from_bits(0x407DA874E79FE763)  # 4.74528541206955367215e+02
_SB7 = from_bits(0xC03670E242712D62)  # -2.24409524465858183362e+01


def erfc(x: float) -> float:
    """The complementary error function, fdlibm 5.3's ``erfc`` from ``s_erf.c``. The two-sample
    tests take their p-values from it.

    erfc(NaN) is NaN, erfc(+inf) is 0 and erfc(-inf) is 2, as fdlibm gives.
    """
    bits = to_bits(x)
    hx = _high_word(bits)
    ix = hx & 0x7FFFFFFF
    if ix >= 0x7FF00000:  # erfc(nan)=nan, erfc(+-inf)=0,2
        if x != x:
            return x + x
        return 2.0 if hx < 0 else 0.0

    if ix < 0x3FEB0000:  # |x|<0.84375
        if ix < 0x3C700000:  # |x|<2**-56
            return 1.0 - x
        z = x * x
        r = _PP0 + z * (_PP1 + z * (_PP2 + z * (_PP3 + z * _PP4)))
        s = 1.0 + z * (_QQ1 + z * (_QQ2 + z * (_QQ3 + z * (_QQ4 + z * _QQ5))))
        y = r / s
        if hx < 0x3FD00000:  # x<1/4
            return 1.0 - (x + x * y)
        r = x * y
        r += x - 0.5
        return 0.5 - r
    if ix < 0x3FF40000:  # 0.84375 <= |x| < 1.25
        s = abs(x) - 1.0
        p = _PA0 + s * (_PA1 + s * (_PA2 + s * (_PA3 + s * (_PA4 + s * (_PA5 + s * _PA6)))))
        q = 1.0 + s * (_QA1 + s * (_QA2 + s * (_QA3 + s * (_QA4 + s * (_QA5 + s * _QA6)))))
        if hx >= 0:
            z = 1.0 - _ERX
            return z - p / q
        z = _ERX + p / q
        return 1.0 + z
    if ix < 0x403C0000:  # |x|<28
        x = abs(x)
        s = 1.0 / (x * x)
        if ix < 0x4006DB6D:  # |x| < 1/.35 ~ 2.857143
            r = _RA0 + s * (
                _RA1 + s * (_RA2 + s * (_RA3 + s * (_RA4 + s * (_RA5 + s * (_RA6 + s * _RA7)))))
            )
            big_s = 1.0 + s * (
                _SA1
                + s
                * (
                    _SA2
                    + s * (_SA3 + s * (_SA4 + s * (_SA5 + s * (_SA6 + s * (_SA7 + s * _SA8)))))
                )
            )
        else:  # |x| >= 1/.35 ~ 2.857143
            if hx < 0 and ix >= 0x40180000:
                return 2.0 - _ERFC_TINY  # x < -6
            r = _RB0 + s * (_RB1 + s * (_RB2 + s * (_RB3 + s * (_RB4 + s * (_RB5 + s * _RB6)))))
            big_s = 1.0 + s * (
                _SB1 + s * (_SB2 + s * (_SB3 + s * (_SB4 + s * (_SB5 + s * (_SB6 + s * _SB7)))))
            )
        # z is x with its low word cleared.
        z = from_bits(to_bits(x) & 0xFFFF_FFFF_0000_0000)
        r = exp(-z * z - 0.5625) * exp((z - x) * (z + x) + r / big_s)
        if hx > 0:
            return r / x
        return 2.0 - r / x
    if hx > 0:
        return _ERFC_TINY * _ERFC_TINY
    return 2.0 - _ERFC_TINY
