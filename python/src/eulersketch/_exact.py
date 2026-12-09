"""Exact whole-number arithmetic for the bounds, sums and tests: a result is formed exactly and
rounded once to a double (see "Bounds, sums and subtraction" in docs/SPEC.md).

Python's whole numbers have no size limit, so the exact sums and products need no special
care here; only the one rounding at the end does.
"""

from ._fdlibm import from_bits, to_bits

_INFINITY = float("inf")
_MAX_DOUBLE = 1.7976931348623157e308

#: Round to the nearest double, ties to even.
NEAREST = 0
#: Round toward minus infinity: a lower bound.
DOWN = 1
#: Round toward plus infinity: an upper bound.
UP = 2

#: Every double is a whole number times 2^-1074.
DOUBLE_SCALE = -1074


def scaled(d: float) -> int:
    """The whole number d * 2^1074, exactly. ``d`` must be finite."""
    bits = to_bits(d)
    exponent = (bits >> 52) & 0x7FF
    fraction = bits & 0x000F_FFFF_FFFF_FFFF
    magnitude = fraction if exponent == 0 else (fraction | (1 << 52)) << (exponent - 1)
    return -magnitude if bits >> 63 else magnitude


def _power_of_two(e: int) -> float:
    """2^e as a double, for e from -1074 to 1023."""
    if e >= -1022:
        return from_bits((e + 1023) << 52)
    return from_bits(1 << (e + 1074))


def ratio(numerator: int, denominator: int, exponent: int, mode: int) -> float:
    """The exact number ``numerator / denominator * 2^exponent`` rounded once to a double.
    ``denominator`` must be positive.

    With ``NEAREST`` the result is infinite when the magnitude is at or above 2^1024 - 2^970.
    With ``DOWN`` and ``UP`` it is infinite whenever the exact magnitude is above the largest
    finite double, in either direction, so a caller can treat every infinity as "too large". A
    zero result is always +0.0.
    """
    if numerator == 0:
        return 0.0
    negative = numerator < 0
    num = -numerator if negative else numerator
    # Rounding of the magnitude: to nearest, toward zero or away from zero.
    nearest = mode == NEAREST
    away = (mode == UP and not negative) or (mode == DOWN and negative)

    # q = floor(num * 2^shift / den), with shift chosen so that 2^54 <= q < 2^56: at least two
    # bits more than a double keeps. sticky records whether the division left a remainder.
    shift = 55 - (num.bit_length() - denominator.bit_length())
    if shift >= 0:
        q, remainder = divmod(num << shift, denominator)
    else:
        q, remainder = divmod(num, denominator << -shift)
    sticky = remainder != 0

    length = q.bit_length()  # 55 or 56
    # The magnitude is (q + a fraction) * 2^scale, and 2^top <= magnitude < 2^(top + 1).
    scale = exponent - shift
    top = length - 1 + scale
    if top > 1023:
        magnitude = _INFINITY
    else:
        # Low bits of q to round away: all but 53 for a normal double; for a subnormal,
        # everything below 2^-1074.
        drop = length - 53 if top >= -1022 else -1074 - scale
        if drop > length + 1:
            # Below a quarter of the smallest subnormal.
            mantissa = 0
            inexact = True
            up = away
        else:
            mantissa = q >> drop
            rest = q & ((1 << drop) - 1)
            half = 1 << (drop - 1)
            inexact = rest != 0 or sticky
            if nearest:
                up = rest > half or (rest == half and (sticky or mantissa & 1 == 1))
            else:
                up = away and inexact
        if up:
            mantissa += 1
        # mantissa is at most 2^53, so the conversion is exact, and the multiplication only
        # moves the exponent: it overflows to infinity exactly when the rounded value is 2^1024.
        magnitude = float(mantissa) * _power_of_two(scale + drop)
        if not nearest and not away and inexact and magnitude == _MAX_DOUBLE:
            # Rounded toward zero onto the largest finite double: the exact magnitude is above.
            magnitude = _INFINITY
    # A result that rounds to zero is +0.0, whatever the sign of the exact number.
    return -magnitude if negative and magnitude != 0.0 else magnitude
