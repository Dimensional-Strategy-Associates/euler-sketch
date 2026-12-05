//! The EulerSketch v1 byte format: canonical encoding and lenient, strictly checked decoding.

use crate::error::{malformed, Error, MalformedReason as Reason};
use crate::sketch::{EulerSketch, MAX_BUCKET_COUNT, MAX_TOTAL_COUNT};
use crate::store::Store;

const VERSION: u8 = 1;
const BLOCK_SIZE: u64 = 16;
const MAX_WIDTH: u32 = 56;

const FLAG_DOUBLE_COUNTS: u8 = 0x01;
const FLAG_ZERO_COUNT: u8 = 0x20;
const FLAGS_RESERVED: u8 = 0xC0;
const CODE_NONE: u8 = 0;
const CODE_SPARSE: u8 = 1;
const CODE_DENSE: u8 = 2;

// ---------------------------------------------------------------- primitives

/// Bytes in the shortest varint of an unsigned 64-bit value.
fn varint_length(value: u64) -> u64 {
    let bits = 64 - (value | 1).leading_zeros();
    bits.div_ceil(7) as u64
}

fn zigzag(n: i64) -> u64 {
    ((n << 1) ^ (n >> 63)) as u64
}

fn unzigzag(z: u64) -> i64 {
    ((z >> 1) as i64) ^ -((z & 1) as i64)
}

/// Bit length of the largest value in a block, given the OR of all its values.
fn width(or_of_values: u64) -> u32 {
    64 - or_of_values.leading_zeros()
}

/// Bytes taken by one block: the width byte plus ceil(length × width / 8) data bytes.
fn block_bytes(length: u64, width: u32) -> u64 {
    1 + (length * width as u64).div_ceil(8)
}

// ---------------------------------------------------------------- encoding

/// One store's sorted buckets and the size of each layout, computed in a single pass.
struct Plan<'a> {
    keys: &'a [i32],
    counts: Vec<u64>,
    dense_size: u64,
    sparse_size: u64,
}

impl<'a> Plan<'a> {
    fn new(store: &'a Store) -> Plan<'a> {
        let keys = store.sorted_keys();
        let k = keys.len();
        let mut counts = Vec::with_capacity(k);
        if k == 0 {
            return Plan {
                keys,
                counts,
                dense_size: 0,
                sparse_size: 0,
            };
        }
        let first = keys[0] as i64;
        let n = (keys[k - 1] as i64 - first + 1) as u64;
        let first_length = varint_length(zigzag(first));
        let mut dense = varint_length(n) + first_length;
        let mut sparse = varint_length(k as u64) + first_length;

        let mut dense_block: u64 = 0; // which block of 16 dense positions is open
        let mut dense_or: u64 = 0;
        let mut gap_length: u64 = 0;
        let mut gap_or: u64 = 0;
        let mut count_length: u64 = 0;
        let mut count_or: u64 = 0;

        for j in 0..k {
            let count = store.get(keys[j]);
            debug_assert!((1..=MAX_BUCKET_COUNT).contains(&count));
            counts.push(count);

            let block = ((keys[j] as i64 - first) as u64) >> 4;
            if block != dense_block {
                // Close the open block; every wholly empty block in between is a lone width byte.
                dense += block_bytes(BLOCK_SIZE, width(dense_or)) + (block - dense_block - 1);
                dense_block = block;
                dense_or = 0;
            }
            dense_or |= count;

            if j > 0 {
                gap_or |= (keys[j] as i64 - keys[j - 1] as i64 - 1) as u64;
                gap_length += 1;
                if gap_length == BLOCK_SIZE {
                    sparse += block_bytes(BLOCK_SIZE, width(gap_or));
                    gap_length = 0;
                    gap_or = 0;
                }
            }
            count_or |= count - 1;
            count_length += 1;
            if count_length == BLOCK_SIZE {
                sparse += block_bytes(BLOCK_SIZE, width(count_or));
                count_length = 0;
                count_or = 0;
            }
        }
        dense += block_bytes(n - BLOCK_SIZE * dense_block, width(dense_or));
        if gap_length > 0 {
            sparse += block_bytes(gap_length, width(gap_or));
        }
        if count_length > 0 {
            sparse += block_bytes(count_length, width(count_or));
        }
        Plan {
            keys,
            counts,
            dense_size: dense,
            sparse_size: sparse,
        }
    }

    /// Sparse only when strictly smaller; a tie goes to dense.
    fn code(&self) -> u8 {
        if self.keys.is_empty() {
            CODE_NONE
        } else if self.sparse_size < self.dense_size {
            CODE_SPARSE
        } else {
            CODE_DENSE
        }
    }

    fn size(&self) -> u64 {
        self.dense_size.min(self.sparse_size)
    }
}

pub(crate) fn encode(sketch: &EulerSketch) -> Vec<u8> {
    debug_assert!(sketch.zero_count <= MAX_BUCKET_COUNT);
    let pos = Plan::new(&sketch.positive);
    let neg = Plan::new(&sketch.negative);
    let m = sketch.scaling_factor() as u64;

    let mut size = 2 + varint_length(m) + pos.size() + neg.size();
    let mut flags = (pos.code() << 1) | (neg.code() << 3);
    if sketch.zero_count > 0 {
        flags |= FLAG_ZERO_COUNT;
        size += varint_length(sketch.zero_count);
    }

    let mut out = Writer::new(size as usize);
    out.buf.push(VERSION);
    out.buf.push(flags);
    out.put_varint(m);
    if sketch.zero_count > 0 {
        out.put_varint(sketch.zero_count);
    }
    write_store(&mut out, &pos);
    write_store(&mut out, &neg);
    debug_assert_eq!(
        out.buf.len() as u64,
        size,
        "the sized and written lengths differ"
    );
    out.buf
}

fn write_store(out: &mut Writer, plan: &Plan) {
    let keys = plan.keys;
    let counts = &plan.counts;
    let k = keys.len();
    match plan.code() {
        CODE_DENSE => {
            out.put_varint((keys[k - 1] as i64 - keys[0] as i64 + 1) as u64);
            out.put_varint(zigzag(keys[0] as i64));
            out.put(counts[0]);
            for j in 1..k {
                for _ in 0..(keys[j] as i64 - keys[j - 1] as i64 - 1) {
                    out.put(0);
                }
                out.put(counts[j]);
            }
            out.end_blocks();
        }
        CODE_SPARSE => {
            out.put_varint(k as u64);
            out.put_varint(zigzag(keys[0] as i64));
            for j in 1..k {
                out.put((keys[j] as i64 - keys[j - 1] as i64 - 1) as u64);
            }
            out.end_blocks();
            for &count in counts {
                out.put(count - 1);
            }
            out.end_blocks();
        }
        _ => {}
    }
}

/// Writes bytes, varints and bit-packed blocks.
struct Writer {
    buf: Vec<u8>,
    block: [u64; BLOCK_SIZE as usize],
    block_length: usize,
}

impl Writer {
    fn new(size: usize) -> Writer {
        Writer {
            buf: Vec::with_capacity(size),
            block: [0; BLOCK_SIZE as usize],
            block_length: 0,
        }
    }

    fn put_varint(&mut self, mut value: u64) {
        while value & !0x7F != 0 {
            self.buf.push((value as u8) | 0x80);
            value >>= 7;
        }
        self.buf.push(value as u8);
    }

    /// Appends a value to the open block, writing the block out when it reaches 16 values.
    fn put(&mut self, value: u64) {
        self.block[self.block_length] = value;
        self.block_length += 1;
        if self.block_length == BLOCK_SIZE as usize {
            self.end_blocks();
        }
    }

    /// Writes the open block, if it holds anything, so the next sequence starts a fresh one.
    fn end_blocks(&mut self) {
        if self.block_length == 0 {
            return;
        }
        let values = &self.block[..self.block_length];
        let w = width(values.iter().fold(0, |or, &v| or | v));
        debug_assert!(w <= MAX_WIDTH, "a value of 2^56 or more cannot be written");
        self.buf.push(w as u8);
        // At most 7 bits wait in acc between values, so acc never needs more than 63 bits.
        let mut acc: u64 = 0;
        let mut bits: u32 = 0;
        for &value in values {
            acc |= value << bits;
            bits += w;
            while bits >= 8 {
                self.buf.push(acc as u8);
                acc >>= 8;
                bits -= 8;
            }
        }
        if bits > 0 {
            self.buf.push(acc as u8);
        }
        self.block_length = 0;
    }
}

// ---------------------------------------------------------------- decoding

pub(crate) fn decode(bytes: &[u8]) -> Result<EulerSketch, Error> {
    let mut input = Reader { buf: bytes, pos: 0 };
    let version = input.read_byte()?;
    if version != VERSION {
        return Err(malformed(Reason::Version));
    }
    let flags = input.read_byte()?;
    if flags & (FLAG_DOUBLE_COUNTS | FLAGS_RESERVED) != 0 {
        return Err(malformed(Reason::ReservedFlag));
    }
    let pos_code = (flags >> 1) & 3;
    let neg_code = (flags >> 3) & 3;
    if pos_code == 3 || neg_code == 3 {
        return Err(malformed(Reason::StoreCode));
    }
    let m = input.read_varint()?;
    if m == 0 || m > EulerSketch::MAX_SCALING_FACTOR as u64 {
        return Err(malformed(Reason::FactorRange));
    }

    let mut sketch = EulerSketch::new(m as u32)?;
    if flags & FLAG_ZERO_COUNT != 0 {
        let zero = input.read_varint()?;
        if zero == 0 {
            return Err(malformed(Reason::EmptyPart));
        }
        if zero > MAX_BUCKET_COUNT {
            return Err(malformed(Reason::CountLimit));
        }
        sketch.zero_count = zero;
        sketch.total = zero;
    }
    let lo = sketch.min_index() as i64;
    let hi = sketch.max_index() as i64;
    let mut total = sketch.total;
    read_store(
        &mut input,
        pos_code,
        lo,
        hi,
        &mut sketch.positive,
        &mut total,
    )?;
    read_store(
        &mut input,
        neg_code,
        lo,
        hi,
        &mut sketch.negative,
        &mut total,
    )?;
    sketch.total = total;
    if input.pos != bytes.len() {
        return Err(malformed(Reason::TrailingBytes));
    }
    Ok(sketch)
}

fn read_store(
    input: &mut Reader,
    code: u8,
    lo: i64,
    hi: i64,
    store: &mut Store,
    total: &mut u64,
) -> Result<(), Error> {
    if code == CODE_NONE {
        return Ok(());
    }
    let length = input.read_varint()?; // n for dense, k for sparse
    if length == 0 {
        return Err(malformed(Reason::EmptyPart));
    }
    // Every block of 16 values takes at least its width byte, so a larger store can never be
    // complete. Checked before anything is sized or looped by `length`.
    if length > 16 * (input.buf.len() - input.pos) as u64 {
        return Err(malformed(Reason::Truncated));
    }
    let first = unzigzag(input.read_varint()?);
    if first < lo || first > hi {
        return Err(malformed(Reason::IndexRange));
    }

    if code == CODE_DENSE {
        if length - 1 > (hi - first) as u64 {
            return Err(malformed(Reason::IndexRange));
        }
        let mut counts = BlockReader::new(input.buf, input.pos, length);
        let mut any = false;
        for j in 0..length {
            let count = counts.next()?;
            if count != 0 {
                any = true;
                add_bucket(store, total, first + j as i64, count)?;
            }
        }
        if !any {
            return Err(malformed(Reason::DenseAllZero));
        }
        input.pos = counts.pos;
    } else {
        // The gaps are all packed before the counts. Find where the counts start, then read the
        // two sequences side by side so nothing has to be buffered.
        let counts_start = BlockReader::skip(input.buf, input.pos, length - 1)?;
        let mut gaps = BlockReader::new(input.buf, input.pos, length - 1);
        let mut counts = BlockReader::new(input.buf, counts_start, length);
        let mut index = first;
        for j in 0..length {
            if j > 0 {
                // A gap is below 2^56 and index is at most hi, so this cannot overflow.
                index += gaps.next()? as i64 + 1;
                if index > hi {
                    return Err(malformed(Reason::IndexRange));
                }
            }
            let count = counts.next()? + 1;
            if count > MAX_BUCKET_COUNT {
                return Err(malformed(Reason::CountLimit));
            }
            add_bucket(store, total, index, count)?;
        }
        input.pos = counts.pos;
    }
    Ok(())
}

fn add_bucket(store: &mut Store, total: &mut u64, index: i64, count: u64) -> Result<(), Error> {
    if count > MAX_TOTAL_COUNT - *total {
        return Err(malformed(Reason::TotalOverflow));
    }
    // Each index arrives once per store with a count below 2^56, so this add cannot fail.
    store
        .add(index as i32, count)
        .map_err(|_| malformed(Reason::CountLimit))?;
    *total += count;
    Ok(())
}

struct Reader<'a> {
    buf: &'a [u8],
    pos: usize,
}

impl Reader<'_> {
    fn read_byte(&mut self) -> Result<u8, Error> {
        let b = *self.buf.get(self.pos).ok_or(malformed(Reason::Truncated))?;
        self.pos += 1;
        Ok(b)
    }

    /// Reads an unsigned LEB128 varint of at most 10 bytes; longer-than-needed forms are fine.
    fn read_varint(&mut self) -> Result<u64, Error> {
        let mut result: u64 = 0;
        for j in 0..10 {
            let b = self.read_byte()?;
            if j == 9 && (b & 0x7F) > 1 {
                return Err(malformed(Reason::Varint)); // overflows 64 bits
            }
            result |= ((b & 0x7F) as u64) << (7 * j);
            if b & 0x80 == 0 {
                return Ok(result);
            }
        }
        Err(malformed(Reason::Varint)) // runs past 10 bytes
    }
}

/// Reads a sequence of values bit-packed in blocks of 16.
struct BlockReader<'a> {
    buf: &'a [u8],
    pos: usize,
    remaining: u64, // values left in the whole sequence
    in_block: u64,  // values left in the open block
    block_end: usize,
    w: u32,
    acc: u64,
    bits: u32,
}

impl<'a> BlockReader<'a> {
    fn new(buf: &'a [u8], pos: usize, count: u64) -> BlockReader<'a> {
        BlockReader {
            buf,
            pos,
            remaining: count,
            in_block: 0,
            block_end: 0,
            w: 0,
            acc: 0,
            bits: 0,
        }
    }

    /// Reads a block's width byte at `pos` and returns the position just past its data.
    fn block_end(buf: &[u8], pos: usize, length: u64) -> Result<usize, Error> {
        let w = *buf.get(pos).ok_or(malformed(Reason::Truncated))? as u32;
        if w > MAX_WIDTH {
            return Err(malformed(Reason::Width));
        }
        let data_bytes = (length * w as u64).div_ceil(8) as usize;
        if data_bytes > buf.len() - pos - 1 {
            return Err(malformed(Reason::Truncated));
        }
        Ok(pos + 1 + data_bytes)
    }

    /// The position just past a sequence of `count` values, checking each block header.
    fn skip(buf: &[u8], mut pos: usize, mut count: u64) -> Result<usize, Error> {
        while count > 0 {
            let length = count.min(BLOCK_SIZE);
            pos = Self::block_end(buf, pos, length)?;
            count -= length;
        }
        Ok(pos)
    }

    fn next(&mut self) -> Result<u64, Error> {
        if self.in_block == 0 {
            self.in_block = self.remaining.min(BLOCK_SIZE);
            self.block_end = Self::block_end(self.buf, self.pos, self.in_block)?;
            self.w = self.buf[self.pos] as u32;
            self.pos += 1;
            self.acc = 0;
            self.bits = 0;
        }
        // bits < w <= 56 on entry to the loop body, so the shift stays below 56.
        while self.bits < self.w {
            self.acc |= (self.buf[self.pos] as u64) << self.bits;
            self.pos += 1;
            self.bits += 8;
        }
        let value = self.acc & ((1u64 << self.w) - 1);
        self.acc >>= self.w;
        self.bits -= self.w;
        self.remaining -= 1;
        self.in_block -= 1;
        if self.in_block == 0 {
            self.pos = self.block_end; // any bits left in acc are padding, which readers ignore
        }
        Ok(value)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn zigzag_round_trips() {
        for n in [
            0i64,
            -1,
            1,
            -2,
            2,
            i32::MIN as i64,
            i32::MAX as i64,
            i64::MIN,
            i64::MAX,
        ] {
            assert_eq!(unzigzag(zigzag(n)), n);
        }
        assert_eq!(zigzag(0), 0);
        assert_eq!(zigzag(-1), 1);
        assert_eq!(zigzag(20), 40);
    }

    #[test]
    fn varint_lengths() {
        assert_eq!(varint_length(0), 1);
        assert_eq!(varint_length(127), 1);
        assert_eq!(varint_length(128), 2);
        assert_eq!(varint_length(16_383), 2);
        assert_eq!(varint_length(16_384), 3);
        assert_eq!(varint_length(u64::MAX), 10);
    }

    #[test]
    fn spec_block_example() {
        // docs/SPEC.md, Block bit-packing: 4, 2, 1 and thirteen zeros pack to 03 54 00 00 00 00 00.
        let mut out = Writer::new(7);
        for value in [4u64, 2, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0] {
            out.put(value);
        }
        out.end_blocks();
        assert_eq!(out.buf, [0x03, 0x54, 0, 0, 0, 0, 0]);
        let mut reader = BlockReader::new(&out.buf, 0, 16);
        assert_eq!(reader.next().unwrap(), 4);
        assert_eq!(reader.next().unwrap(), 2);
        assert_eq!(reader.next().unwrap(), 1);
    }
}
