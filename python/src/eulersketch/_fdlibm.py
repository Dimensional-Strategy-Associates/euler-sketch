"""fdlibm 5.3's ``log`` and ``exp``, ported line for line from ``e_log.c`` and ``e_exp.c``.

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
