"""The exceptions the package raises beyond Python's built-in ones."""


class MalformedSketchError(ValueError):
    """Bytes or text that are not a well-formed EulerSketch v1 sketch.

    ``reason`` is a short code for the rule of the specification's reader reject list that the
    sketch broke, such as ``"index_range"``. The codes are the ones the conformance suite uses.
    A sketch can break several rules at once, so the code is a diagnostic aid, not part of the
    format.
    """

    #: Every reason code and what it means.
    REASONS = {
        "version": "the version byte is not 1",
        "reserved_flag": "a reserved flag bit is set",
        "store_code": "store code 3 is reserved",
        "factor_range": "the scaling factor is not from 1 to 32768",
        "varint": "a varint runs past 10 bytes or overflows 64 bits",
        "width": "a block width is above 56",
        "truncated": "the bytes end early",
        "trailing_bytes": "bytes continue after the last part",
        "empty_part": "a present part is empty",
        "dense_all_zero": "a dense store's counts are all 0",
        "count_limit": "a count is 2^56 or more",
        "index_range": "a bucket index is outside the valid range",
        "total_overflow": "the total count exceeds 2^63 - 1",
        "text": "the text is not padded standard Base64",
    }

    def __init__(self, reason: str) -> None:
        super().__init__("malformed sketch: " + self.REASONS[reason])
        self.reason = reason

    def __reduce__(self):
        return (type(self), (self.reason,))


class IncompatibleSketchesError(ValueError):
    """A merge, a subtraction or a two-sample test of two sketches where neither scaling factor
    is a whole multiple of the other."""


class NotOnLadderError(ValueError):
    """A sketch whose scaling factor is not a power of two, where a ladder sketch is required."""


for _public in (MalformedSketchError, IncompatibleSketchesError, NotOnLadderError):
    _public.__module__ = "eulersketch"
del _public
