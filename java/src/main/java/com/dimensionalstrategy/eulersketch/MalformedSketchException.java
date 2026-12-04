package com.dimensionalstrategy.eulersketch;

import java.util.Locale;

/** Thrown when bytes, or a sketch's text form, are not a well-formed EulerSketch v1 sketch. */
public class MalformedSketchException extends IllegalArgumentException {
  private static final long serialVersionUID = 1L;

  /**
   * Which rule of the spec's reader reject list a sketch broke. A sketch can break several rules
   * at once, and readers may check them in different orders, so the reason is a diagnostic aid,
   * not part of the format.
   */
  public enum Reason {
    /** The version byte is not 1. */
    VERSION,
    /** Flag bit 0, 6 or 7 is set. */
    RESERVED_FLAG,
    /** A store code is 3. */
    STORE_CODE,
    /** The scaling factor is 0 or above 32,768. */
    FACTOR_RANGE,
    /** A varint runs past 10 bytes or overflows 64 bits. */
    VARINT,
    /** A block's width is above 56. */
    WIDTH,
    /** The bytes end early, or a store claims more buckets than the bytes left could hold. */
    TRUNCATED,
    /** Bytes continue after the last part. */
    TRAILING_BYTES,
    /** A present part is empty: zero count 0, n = 0 or k = 0. */
    EMPTY_PART,
    /** A dense store's counts are all 0. */
    DENSE_ALL_ZERO,
    /** A count, or the zero count, is 2^56 or more. */
    COUNT_LIMIT,
    /** A bucket index falls outside lo to hi for the sketch's scaling factor. */
    INDEX_RANGE,
    /** The total count exceeds 2^63 − 1. */
    TOTAL_OVERFLOW,
    /** A sketch's text form is not padded standard Base64. */
    TEXT;

    /** The lowercase code used by the conformance suite, such as {@code index_range}. */
    public String code() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  private final Reason reason;

  public MalformedSketchException(Reason reason, String message) {
    super(message);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
