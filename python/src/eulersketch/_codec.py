"""The EulerSketch v1 byte format: canonical encoding and lenient, strictly checked decoding.

docs/SPEC.md describes the layout under "Binary layout", "Store layouts" and "Block
bit-packing". A store here is a plain ``dict`` from bucket index to count, holding only
non-empty buckets.
"""

from ._errors import MalformedSketchError

VERSION = 1
BLOCK_SIZE = 16
MAX_WIDTH = 56

#: The largest count a single bucket, or the zero count, may hold: 2^56 - 1.
MAX_BUCKET_COUNT = (1 << 56) - 1
#: The largest total count a sketch may hold: 2^63 - 1.
MAX_TOTAL_COUNT = (1 << 63) - 1
MAX_SCALING_FACTOR = 32768

FLAG_DOUBLE_COUNTS = 0x01
FLAG_ZERO_COUNT = 0x20
FLAGS_RESERVED = 0xC0
CODE_NONE = 0
CODE_SPARSE = 1
CODE_DENSE = 2

# ---------------------------------------------------------------- primitives


def _varint(value: int) -> bytes:
    """The shortest unsigned LEB128 varint of a whole number below 2^64."""
    out = bytearray()
    while value > 0x7F:
        out.append((value & 0x7F) | 0x80)
        value >>= 7
    out.append(value)
    return bytes(out)


def _zigzag(n: int) -> int:
    """A signed whole number as an unsigned one, so that small negative indexes stay short."""
    return (n << 1) if n >= 0 else ((-n << 1) - 1)


def _unzigzag(z: int) -> int:
    return (z >> 1) if z & 1 == 0 else -((z + 1) >> 1)


def _block_bytes(length: int, width: int) -> int:
    """Bytes taken by one block: the width byte plus ceil(length * width / 8) data bytes."""
    return 1 + (length * width + 7) // 8


def _pack_blocks(values) -> bytes:
    """A sequence of values bit-packed in blocks of 16, each block after its width byte."""
    out = bytearray()
    for start in range(0, len(values), BLOCK_SIZE):
        block = values[start : start + BLOCK_SIZE]
        width = max(block).bit_length()
        if width > MAX_WIDTH:
            raise OverflowError("a count of 2^56 or more cannot be written")
        out.append(width)
        # Value j occupies bits j * width onward of the block's bit stream, least significant
        # bit first, which is one whole number written in little-endian byte order.
        stream = 0
        for j, value in enumerate(block):
            stream |= value << (j * width)
        out += stream.to_bytes((len(block) * width + 7) // 8, "little")
    return bytes(out)


# ---------------------------------------------------------------- encoding


def _encode_store(store: dict) -> tuple:
    """One store's layout code and bytes: whichever layout is smaller, dense on a tie.

    Both layouts are sized in a single pass over the sorted buckets and only the smaller one is
    written, so a store with two buckets far apart never builds its long dense form.
    """
    if not store:
        return CODE_NONE, b""
    keys = sorted(store)
    counts = [store[key] for key in keys]
    first = keys[0]
    n = keys[-1] - first + 1  # dense: buckets from the lowest to the highest non-empty index
    k = len(keys)  # sparse: non-empty buckets
    first_bytes = _varint(_zigzag(first))

    dense_size = len(_varint(n)) + len(first_bytes)
    sparse_size = len(_varint(k)) + len(first_bytes)
    dense_block = 0  # which block of 16 dense positions is open
    dense_or = 0  # the OR of the open block's values has the bit length of the largest
    gap_length = gap_or = 0
    count_length = count_or = 0
    gaps = []
    for j, key in enumerate(keys):
        count = counts[j]
        block = (key - first) // BLOCK_SIZE
        if block != dense_block:
            # Close the open block. Every wholly empty block in between is a lone width byte.
            dense_size += _block_bytes(BLOCK_SIZE, dense_or.bit_length())
            dense_size += block - dense_block - 1
            dense_block = block
            dense_or = 0
        dense_or |= count

        if j > 0:
            gap = key - keys[j - 1] - 1
            gaps.append(gap)
            gap_or |= gap
            gap_length += 1
            if gap_length == BLOCK_SIZE:
                sparse_size += _block_bytes(BLOCK_SIZE, gap_or.bit_length())
                gap_length = gap_or = 0
        count_or |= count - 1
        count_length += 1
        if count_length == BLOCK_SIZE:
            sparse_size += _block_bytes(BLOCK_SIZE, count_or.bit_length())
            count_length = count_or = 0
    dense_size += _block_bytes(n - BLOCK_SIZE * dense_block, dense_or.bit_length())
    if gap_length:
        sparse_size += _block_bytes(gap_length, gap_or.bit_length())
    if count_length:
        sparse_size += _block_bytes(count_length, count_or.bit_length())

    if sparse_size < dense_size:
        # The gaps are all packed first, then the counts minus 1, each starting a fresh block.
        body = _pack_blocks(gaps) + _pack_blocks([count - 1 for count in counts])
        encoded = _varint(k) + first_bytes + body
        code = CODE_SPARSE
    else:
        dense = [0] * n
        for key, count in zip(keys, counts):
            dense[key - first] = count
        encoded = _varint(n) + first_bytes + _pack_blocks(dense)
        code = CODE_DENSE
    assert len(encoded) == min(dense_size, sparse_size), "the sized and written lengths differ"
    return code, encoded


def encode(scaling_factor: int, zero_count: int, positive: dict, negative: dict) -> bytes:
    """The canonical bytes of a sketch: the same sketch always gives the same bytes."""
    positive_code, positive_bytes = _encode_store(positive)
    negative_code, negative_bytes = _encode_store(negative)
    flags = (positive_code << 1) | (negative_code << 3)
    zero_bytes = b""
    if zero_count > 0:
        if zero_count > MAX_BUCKET_COUNT:
            raise OverflowError("a count of 2^56 or more cannot be written")
        flags |= FLAG_ZERO_COUNT
        zero_bytes = _varint(zero_count)
    header = bytes((VERSION, flags)) + _varint(scaling_factor)
    return header + zero_bytes + positive_bytes + negative_bytes


# ---------------------------------------------------------------- decoding


class _Reader:
    """A position in the bytes being decoded."""

    def __init__(self, data: bytes) -> None:
        self.data = data
        self.position = 0

    def read_byte(self) -> int:
        if self.position >= len(self.data):
            raise MalformedSketchError("truncated")
        byte = self.data[self.position]
        self.position += 1
        return byte

    def read_varint(self) -> int:
        """An unsigned LEB128 varint of at most 10 bytes; longer-than-needed forms are fine."""
        result = 0
        for j in range(10):
            byte = self.read_byte()
            if j == 9 and (byte & 0x7F) > 1:
                raise MalformedSketchError("varint")  # overflows 64 bits
            result |= (byte & 0x7F) << (7 * j)
            if byte & 0x80 == 0:
                return result
        raise MalformedSketchError("varint")  # runs past 10 bytes


def _block_end(data: bytes, position: int, length: int) -> int:
    """Checks a block's width byte at ``position`` and returns the position past its data."""
    if position >= len(data):
        raise MalformedSketchError("truncated")
    width = data[position]
    if width > MAX_WIDTH:
        raise MalformedSketchError("width")
    data_bytes = (length * width + 7) // 8
    if data_bytes > len(data) - position - 1:
        raise MalformedSketchError("truncated")
    return position + 1 + data_bytes


def _skip_blocks(data: bytes, position: int, count: int) -> int:
    """The position just past a sequence of ``count`` values, checking each block header."""
    while count > 0:
        length = min(count, BLOCK_SIZE)
        position = _block_end(data, position, length)
        count -= length
    return position


def _read_blocks(data: bytes, position: int, count: int):
    """Yields ``count`` values bit-packed in blocks of 16, then the position past them.

    Each block is checked only when the values before it have been taken, so that a sketch
    which breaks two rules reports the one that comes first in the bytes.
    """
    while count > 0:
        length = min(count, BLOCK_SIZE)
        end = _block_end(data, position, length)
        width = data[position]
        stream = int.from_bytes(data[position + 1 : end], "little")
        mask = (1 << width) - 1
        for j in range(length):
            yield (stream >> (j * width)) & mask  # bits past the last value are padding
        position = end
        count -= length
    yield position


def _read_store(reader: _Reader, code: int, lo: int, hi: int, total: int):
    """Reads one store. Returns its buckets and the running total count."""
    store = {}
    if code == CODE_NONE:
        return store, total
    data = reader.data
    length = reader.read_varint()  # n for dense, k for sparse
    if length == 0:
        raise MalformedSketchError("empty_part")
    # Every block of 16 values takes at least its width byte, so a larger store can never be
    # complete. Checked before anything is sized or looped by `length`.
    if length > 16 * (len(data) - reader.position):
        raise MalformedSketchError("truncated")
    first = _unzigzag(reader.read_varint())
    if first < lo or first > hi:
        raise MalformedSketchError("index_range")

    if code == CODE_DENSE:
        if first + length - 1 > hi:
            raise MalformedSketchError("index_range")
        counts = _read_blocks(data, reader.position, length)
        for index in range(first, first + length):
            count = next(counts)
            if count != 0:
                if count > MAX_TOTAL_COUNT - total:
                    raise MalformedSketchError("total_overflow")
                store[index] = count
                total += count
        if not store:
            raise MalformedSketchError("dense_all_zero")
        reader.position = next(counts)
    else:
        # The gaps are all packed before the counts. Find where the counts start, then read
        # the two sequences side by side.
        counts_start = _skip_blocks(data, reader.position, length - 1)
        gaps = _read_blocks(data, reader.position, length - 1)
        counts = _read_blocks(data, counts_start, length)
        index = first
        for j in range(length):
            if j > 0:
                index += next(gaps) + 1
                if index > hi:
                    raise MalformedSketchError("index_range")
            count = next(counts) + 1
            if count > MAX_BUCKET_COUNT:
                raise MalformedSketchError("count_limit")
            if count > MAX_TOTAL_COUNT - total:
                raise MalformedSketchError("total_overflow")
            store[index] = count
            total += count
        reader.position = next(counts)
    return store, total


def decode(data: bytes, index_range):
    """Reads a sketch's bytes, rejecting every malformed sketch the specification lists.

    ``index_range`` maps a scaling factor to its lowest and highest valid bucket index. Returns
    the scaling factor, the zero count, the positive store, the negative store and the total.
    Well-formed but non-canonical bytes are accepted.
    """
    reader = _Reader(data)
    if reader.read_byte() != VERSION:
        raise MalformedSketchError("version")
    flags = reader.read_byte()
    if flags & (FLAG_DOUBLE_COUNTS | FLAGS_RESERVED):
        raise MalformedSketchError("reserved_flag")
    positive_code = (flags >> 1) & 3
    negative_code = (flags >> 3) & 3
    if positive_code == 3 or negative_code == 3:
        raise MalformedSketchError("store_code")
    scaling_factor = reader.read_varint()
    if scaling_factor == 0 or scaling_factor > MAX_SCALING_FACTOR:
        raise MalformedSketchError("factor_range")

    zero_count = 0
    if flags & FLAG_ZERO_COUNT:
        zero_count = reader.read_varint()
        if zero_count == 0:
            raise MalformedSketchError("empty_part")
        if zero_count > MAX_BUCKET_COUNT:
            raise MalformedSketchError("count_limit")
    lo, hi = index_range(scaling_factor)
    total = zero_count
    positive, total = _read_store(reader, positive_code, lo, hi, total)
    negative, total = _read_store(reader, negative_code, lo, hi, total)
    if reader.position != len(data):
        raise MalformedSketchError("trailing_bytes")
    return scaling_factor, zero_count, positive, negative, total
