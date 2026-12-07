"""Converts exact numbers to doubles the way docs/SPEC.md requires: the input's exact value,
rounded once to the nearest double, ties to even.

Every implementation goes through these steps instead of a platform's own cast, so the same
number lands in the same bucket everywhere. The work is done with Python's whole numbers, which
have no size limit, so the result does not depend on the interpreter.

A value too large for a double gives positive or negative infinity, which a sketch skips like
any other infinity. A value too small gives zero.
"""

import operator
from decimal import Decimal

from ._fdlibm import from_bits

_INFINITY = float("inf")
_NAN = float("nan")
_TWO_53 = 1 << 53


def _nearest_double(numerator: int, denominator: int) -> float:
    """The nearest double to numerator / denominator, ties to even. Both must be positive."""
    # Find E with 2^E <= value < 2^(E + 1).
    exponent = numerator.bit_length() - denominator.bit_length()
    if exponent >= 0:
        below = numerator < (denominator << exponent)
    else:
        below = (numerator << -exponent) < denominator
    if below:
        exponent -= 1

    # A double holds 53 significant bits, so its last bit is worth 2^(E - 52). Below the
    # smallest normal double, 2^-1022, the last bit stays at 2^-1074.
    unit = max(exponent, -1022) - 52
    if unit >= 0:
        quotient, remainder = divmod(numerator, denominator << unit)
        divisor = denominator << unit
    else:
        quotient, remainder = divmod(numerator << -unit, denominator)
        divisor = denominator
    # Round to nearest, and to the even neighbour on a tie.
    if 2 * remainder > divisor or (2 * remainder == divisor and quotient & 1):
        quotient += 1

    # The value is now quotient * 2^unit, with quotient at most 2^53.
    if quotient == _TWO_53:
        quotient >>= 1
        unit += 1
    if quotient < (1 << 52):
        return from_bits(quotient)  # zero or a subnormal: unit is -1074
    biased_exponent = unit + 52 + 1023
    if biased_exponent > 2046:
        return _INFINITY
    return from_bits((biased_exponent << 52) | (quotient - (1 << 52)))


def integer_to_double(value: int) -> float:
    """The nearest double to a whole number of any size, ties to even."""
    if -_TWO_53 <= value <= _TWO_53:
        return float(value)  # exact
    magnitude = -value if value < 0 else value
    if magnitude.bit_length() > 1024:
        return -_INFINITY if value < 0 else _INFINITY
    result = _nearest_double(magnitude, 1)
    return -result if value < 0 else result


def decimal_to_double(unscaled: int, scale: int) -> float:
    """The nearest double to the decimal ``unscaled * 10**(-scale)``, ties to even.

    ``unscaled`` may have any number of digits and ``scale`` may be any whole number. A decimal
    zero gives positive zero, and a negative value that rounds to zero gives negative zero.
    """
    if unscaled == 0:
        return 0.0
    negative = unscaled < 0
    magnitude = -unscaled if negative else unscaled

    # Settle values far outside the double range before raising 10 to a huge power. The number
    # of decimal digits is bounded from the number of bits: log10(2) is about 0.30103.
    bits = magnitude.bit_length()
    if (bits - 1) * 30102 // 100000 - scale >= 310:
        result = _INFINITY  # at least 10^310
    elif bits * 30103 // 100000 + 1 - scale <= -330:
        result = 0.0  # below 10^-330, less than half the smallest double
    elif scale >= 0:
        result = _nearest_double(magnitude, 10**scale)
    else:
        result = _nearest_double(magnitude * 10**-scale, 1)
    return -result if negative else result


def _decimal_object_to_double(value: Decimal) -> float:
    sign, digits, exponent = value.as_tuple()
    if not isinstance(exponent, int):
        # 'n' and 'N' mark NaN and 'F' marks an infinity. A sketch skips both.
        return _NAN if exponent != "F" else (-_INFINITY if sign else _INFINITY)
    coefficient = 0
    for digit in digits:
        coefficient = coefficient * 10 + digit
    return decimal_to_double(-coefficient if sign else coefficient, -exponent)


def to_double(value) -> float:
    """The double that a sketch counts for ``value``.

    Accepts a ``float``, a whole number (an ``int`` or any object with ``__index__``, such as
    a NumPy integer) and a ``decimal.Decimal``. Raises ``TypeError`` for anything else, ``bool``
    included, so that no value is ever rounded by a rule the specification does not define.
    """
    if isinstance(value, float):
        return float(value)
    if isinstance(value, bool):
        raise TypeError("a sketch counts numbers, not bool")
    if isinstance(value, int):
        return integer_to_double(value)
    if isinstance(value, Decimal):
        return _decimal_object_to_double(value)
    try:
        whole = operator.index(value)
    except TypeError:
        raise TypeError(
            "a sketch counts float, int and decimal.Decimal values, not "
            + type(value).__name__
        ) from None
    return integer_to_double(whole)
