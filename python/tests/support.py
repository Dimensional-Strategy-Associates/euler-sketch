"""Shared by the tests and the random case generator: the value encodings of the conformance
suite (docs/CONFORMANCE.md), and a function that computes a case's ``expect`` object from this
package. The conformance runner checks the suite's expectations against it, and the random case
generator uses it to write expectations for the Java reference to check, so the two cannot
drift apart. Standard library only."""

import os
import re
import sys
from decimal import Decimal

_HERE = os.path.dirname(os.path.abspath(__file__))

try:
    import eulersketch
except ImportError:  # running from a checkout without installing the package
    sys.path.insert(0, os.path.join(_HERE, "..", "src"))
    import eulersketch

from eulersketch import (
    EulerSketch,
    IncompatibleSketchesError,
    LadderEulerSketch,
    MalformedSketchError,
    NotOnLadderError,
)
from eulersketch import _convert, _fdlibm

assert eulersketch.__version__

# The compiled package's module when its classes are the ones in use, else None. It converts
# numbers and computes log and exp in Rust, so the cases for those are checked against it too.
_NATIVE = sys.modules.get("_eulersketch_native") if eulersketch.IMPLEMENTATION == "native" else None

# A run that is meant to test one implementation says which, so that it cannot quietly test the
# other: "pure" or "native".
_EXPECTED = os.environ.get("EULERSKETCH_EXPECT_IMPLEMENTATION")
if _EXPECTED and _EXPECTED != eulersketch.IMPLEMENTATION:
    raise AssertionError(
        f"expected the {_EXPECTED} implementation, but {eulersketch.IMPLEMENTATION} is in use"
    )


def suite_dir() -> str:
    """The shared suite: ``conformance/v1/`` at the repository root."""
    return os.environ.get("EULERSKETCH_CONFORMANCE_DIR") or os.path.normpath(
        os.path.join(_HERE, "..", "..", "conformance", "v1")
    )


# ---------------------------------------------------------------- value encodings

_HEX_FLOAT = re.compile(r"-?0x(1\.[0-9a-f]+p-?[0-9]+|0\.[0-9a-f]+p-1022|0\.0p0)")
_HEX_BYTES = re.compile(r"[0-9a-f]{2}( [0-9a-f]{2})*")
_UNSIGNED = re.compile(r"0|[1-9][0-9]*")
_SIGNED = re.compile(r"0|-?[1-9][0-9]*")
_NON_FINITE = {"NaN": float("nan"), "Infinity": float("inf"), "-Infinity": float("-inf")}


def parse_double(text: str) -> float:
    if text in _NON_FINITE:
        return _NON_FINITE[text]
    if not _HEX_FLOAT.fullmatch(text):
        raise ValueError(f"not a hex float: {text!r}")
    return float.fromhex(text)


def format_double(d: float) -> str:
    """A finite double in the spelling of Java's ``Double.toHexString``."""
    # Python writes 0x1.8000000000000p+1; the suite writes 0x1.8p1.
    mantissa, exponent = d.hex().split("p")
    if "." not in mantissa:
        mantissa += ".0"
    whole, fraction = mantissa.split(".")
    return f"{whole}.{fraction.rstrip('0') or '0'}p{int(exponent)}"


def parse_bytes(text: str) -> bytes:
    if not _HEX_BYTES.fullmatch(text):
        raise ValueError(f"not hex bytes: {text!r}")
    return bytes.fromhex(text)


def format_bytes(data: bytes) -> str:
    return data.hex(" ")


def unsigned(text: str) -> int:
    if not _UNSIGNED.fullmatch(text):
        raise ValueError(f"not a canonical integer: {text!r}")
    return int(text)


def signed(text: str) -> int:
    if not _SIGNED.fullmatch(text):
        raise ValueError(f"not a canonical signed integer: {text!r}")
    return int(text)


def same_bits(a: float, b: float) -> bool:
    return _fdlibm.to_bits(a) == _fdlibm.to_bits(b)


def _to_double(value) -> float:
    """The double a sketch counts for a value, which the compiled package must agree on."""
    d = _convert.to_double(value)
    if _NATIVE is not None and not same_bits(_NATIVE._to_double(value), d):
        raise AssertionError(f"the compiled package converts {value!r} differently")
    return d


# ---------------------------------------------------------------- evaluating a case


def decode(hex_bytes: str) -> EulerSketch:
    return EulerSketch.from_bytes(parse_bytes(hex_bytes))


def _finite_or_null(d: float):
    """A finite double as a hex float, or None for an infinity, which a sketch would skip."""
    return None if d in (float("inf"), float("-inf")) else format_double(d)


def _merge(into: EulerSketch, other: EulerSketch) -> dict:
    target = into.copy()
    try:
        target.merge(other)
    except IncompatibleSketchesError:
        code = "incompatible_factors"
    except OverflowError as error:
        code = "total_overflow" if "total" in str(error) else "count_limit"
    else:
        return {"sketch": format_bytes(target.to_bytes())}
    if target != into:
        raise AssertionError("a failed merge changed the sketch")
    return {"error": code}


def _only_keys(mapping: dict, keys) -> None:
    if set(mapping) != set(keys):
        raise ValueError(f"keys {sorted(mapping)} are not exactly {sorted(keys)}")


def evaluate(case: dict) -> dict:
    """Runs a case's operation and returns what its ``expect`` object should be."""
    op = case["op"]
    if op == "build":
        sketch = EulerSketch(scaling_factor=unsigned(case["m"]))
        for value in case["values"]:
            if isinstance(value, str):
                sketch.add(parse_double(value))
            else:
                _only_keys(value, ["value", "times"])
                sketch.add(parse_double(value["value"]), count=unsigned(value["times"]))
        return {"sketch": format_bytes(sketch.to_bytes())}

    if op == "decode":
        try:
            sketch = EulerSketch.from_bytes(parse_bytes(case["sketch"]))
        except MalformedSketchError as error:
            return {"error": error.reason}
        return {"canonical": format_bytes(sketch.to_bytes())}

    if op == "query":
        sketch = decode(case["sketch"])
        quantiles = [parse_double(q) for q in case["quantiles"]]
        values = []
        for q in quantiles:
            try:
                value = sketch.quantile(q)
            except ValueError:
                try:
                    sketch.quantiles(quantiles)
                except ValueError:
                    return {"error": "invalid_quantile"}
                raise AssertionError("quantiles accepted a q that quantile refused")
            values.append(None if value is None else format_double(value))
        # The several-at-once call must agree with the one-at-a-time call, bit for bit.
        together = [None if v is None else format_double(v) for v in sketch.quantiles(quantiles)]
        if together != values:
            raise AssertionError("quantiles disagrees with quantile")
        return {
            "count": str(sketch.count),
            "accuracy": format_double(sketch.relative_accuracy),
            "values": values,
        }

    if op == "merge":
        a = decode(case["a"])
        b = decode(case["b"])
        ab = _merge(a, b)
        ba = _merge(b, a)
        if ab != ba:
            raise AssertionError(f"merge is not commutative: {ab} vs {ba}")
        return ab

    if op == "choose_m":
        try:
            m = EulerSketch.scaling_factor_for(parse_double(case["accuracy"]))
        except ValueError:
            return {"error": "invalid_accuracy"}
        return {"m": str(m)}

    if op == "to_text":
        return {"text": decode(case["sketch"]).to_text()}

    if op == "from_text":
        try:
            sketch = EulerSketch.from_text(case["text"])
        except MalformedSketchError as error:
            return {"error": error.reason}
        return {"canonical": format_bytes(sketch.to_bytes())}

    if op == "level_to_m":
        level = signed(case["accuracy_level"])
        try:
            m = LadderEulerSketch.scaling_factor_of_level(level)
        except ValueError:
            for refuses in (
                lambda: LadderEulerSketch(accuracy_level=level),
                lambda: LadderEulerSketch.accuracy_of_level(level),
            ):
                try:
                    refuses()
                except ValueError:
                    continue
                raise AssertionError("the ladder class accepted an invalid level")
            return {"error": "invalid_accuracy_level"}
        accuracy = LadderEulerSketch.accuracy_of_level(level)
        # The ladder class must agree with the two conversions.
        sketch = LadderEulerSketch(accuracy_level=level)
        if (
            sketch.scaling_factor != m
            or not same_bits(sketch.relative_accuracy, accuracy)
            or sketch.accuracy_level != level
        ):
            raise AssertionError("the ladder class disagrees with the level conversions")
        return {"m": str(m), "accuracy": format_double(accuracy)}

    if op == "level_of":
        data = parse_bytes(case["sketch"])
        level = EulerSketch.from_bytes(data).accuracy_level
        # The ladder class accepts exactly the sketches that have a level.
        try:
            ladder_level = LadderEulerSketch.from_bytes(data).accuracy_level
        except NotOnLadderError:
            ladder_level = None
        if ladder_level != level:
            raise AssertionError("the ladder class disagrees with accuracy_level")
        return {"accuracy_level": None if level is None else str(level)}

    if op == "choose_level":
        try:
            level = LadderEulerSketch.accuracy_level_for(parse_double(case["accuracy"]))
        except ValueError:
            return {"error": "invalid_accuracy"}
        return {"accuracy_level": str(level)}

    if op == "convert_integer":
        value = signed(case["integer"])
        if not -(1 << 63) <= value < (1 << 63):
            raise ValueError("integer does not fit 64 bits")
        return {"double": _finite_or_null(_to_double(value))}

    if op == "convert_decimal":
        unscaled = signed(case["unscaled"])
        scale = signed(case["scale"])
        if not -(1 << 31) <= scale < (1 << 31):
            raise ValueError("scale does not fit 32 bits")
        d = _convert.decimal_to_double(unscaled, scale)
        # A Decimal built from the same digits must agree bit for bit.
        digits = tuple(int(ch) for ch in str(abs(unscaled)))
        through_decimal = _to_double(Decimal((1 if unscaled < 0 else 0, digits, -scale)))
        if not same_bits(through_decimal, d):
            raise AssertionError(
                f"decimal_to_double gave {d!r} but a Decimal gave {through_decimal!r}"
            )
        return {"double": _finite_or_null(d)}

    if op in ("log", "exp", "erfc"):
        x = parse_double(case["x"])
        y = getattr(_fdlibm, op)(x)
        if _NATIVE is not None:
            native_y = getattr(_NATIVE, "_" + op)(x)
            if not same_bits(native_y, y):
                raise AssertionError(f"the compiled package computes {op}({x!r}) differently")
        if x != x or y != y or abs(x) == float("inf") or abs(y) == float("inf"):
            raise ValueError("math vectors must be finite")
        if op == "erfc" and x < 0.0:
            raise ValueError("erfc vectors must not be negative")
        return {"y": format_double(y)}

    if op == "rank_bounds":
        sketch = decode(case["sketch"])
        bounds = []
        for value in case["values"]:
            try:
                result = sketch.rank_bounds(parse_double(value))
            except ValueError:
                return {"error": "invalid_value"}
            bounds.append(
                None
                if result is None
                else {"lower": format_double(result.lower), "upper": format_double(result.upper)}
            )
        return {"bounds": bounds}

    if op == "count_between_bounds":
        sketch = decode(case["sketch"])
        counts = []
        for one in case["ranges"]:
            _only_keys(one, ("low", "high"))
            low, high = parse_double(one["low"]), parse_double(one["high"])
            try:
                result = sketch.count_between_bounds(low, high)
            except ValueError:
                return {"error": "invalid_value" if low != low or high != high else "invalid_range"}
            if type(result.lower) is not int or type(result.upper) is not int:
                raise AssertionError("counts must be whole numbers")
            counts.append({"lower": str(result.lower), "upper": str(result.upper)})
        return {"counts": counts}

    if op == "quantile_with_bounds":
        sketch = decode(case["sketch"])
        results = []
        for q in case["quantiles"]:
            q = parse_double(q)
            try:
                result = sketch.quantile_with_bounds(q)
            except ValueError:
                return {"error": "invalid_quantile"}
            if result is None:
                results.append(None)
                continue
            # The value must be the plain quantile, bit for bit.
            if not same_bits(result.value, sketch.quantile(q)):
                raise AssertionError("quantile_with_bounds disagrees with quantile")
            results.append({name: format_double(v) for name, v in zip(result._fields, result)})
        return {"results": results}

    if op in ("sum", "mean"):
        sketch = decode(case["sketch"])
        try:
            result = sketch.sum() if op == "sum" else sketch.mean()
        except OverflowError:
            return {"error": "sum_too_large"}
        return {op: None if result is None else format_double(result)}

    if op in ("sum_with_bounds", "mean_with_bounds"):
        sketch = decode(case["sketch"])
        try:
            result = getattr(sketch, op)()
        except OverflowError:
            return {"error": "sum_too_large"}
        if result is None:
            return {"result": None}
        return {"result": {name: format_double(v) for name, v in zip(result._fields, result)}}

    if op == "subtract":
        a, b = decode(case["a"]), decode(case["b"])
        before = a.copy()
        try:
            a.subtract(b)
        except IncompatibleSketchesError:
            code = "incompatible_factors"
        except OverflowError:
            code = "count_limit"
        except ValueError:
            code = "negative_count"
        else:
            return {"sketch": format_bytes(a.to_bytes())}
        if a != before:
            raise AssertionError("a failed subtract changed the sketch")
        return {"error": code}

    if op in ("mann_whitney", "threshold_test"):
        a, b = decode(case["a"]), decode(case["b"])
        try:
            if op == "mann_whitney":
                result = a.mann_whitney(b)
            else:
                result = a.threshold_test(b, parse_double(case["threshold"]))
        except IncompatibleSketchesError:
            return {"error": "incompatible_factors"}
        except OverflowError:
            return {"error": "count_limit"}
        except ValueError:
            return {"error": "invalid_value"}
        if result is None:
            return {"result": None}
        return {
            "result": {
                name: None if v is None else format_double(v)
                for name, v in zip(result._fields, result)
            }
        }

    raise ValueError(f'unknown op "{op}"')


# ---------------------------------------------------------------- damaged sketches

_INTERESTING = (0x00, 0x01, 0x02, 0x10, 0x38, 0x39, 0x3F, 0x40, 0x7F, 0x80, 0xFE, 0xFF)


def mutate(random, data: bytes, other: bytes) -> bytes:
    """One to three random edits of ``data``: flipped bits, changed, inserted or removed
    bytes, a cut, or a splice with the tail of ``other``."""
    out = bytearray(data)
    for _ in range(1 + random.randrange(3)):
        choice = random.randrange(7)
        if choice == 0 and out:
            out[random.randrange(len(out))] ^= 1 << random.randrange(8)
        elif choice == 1 and out:
            out[random.randrange(len(out))] = random.randrange(256)
        elif choice == 2 and out:
            out[random.randrange(len(out))] = random.choice(_INTERESTING)
        elif choice == 3:
            out.insert(random.randrange(len(out) + 1), random.randrange(256))
        elif choice == 4 and out:
            del out[random.randrange(len(out))]
        elif choice == 5:
            del out[random.randrange(len(out) + 1) :]
        else:
            del out[random.randrange(len(out) + 1) :]
            out += other[random.randrange(len(other) + 1) :]
    return bytes(out)
