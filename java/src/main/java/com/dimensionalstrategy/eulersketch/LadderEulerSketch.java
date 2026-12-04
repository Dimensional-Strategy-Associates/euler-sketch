package com.dimensionalstrategy.eulersketch;

/**
 * An {@link EulerSketch} on the ladder of accuracy levels, the class most users want. It is
 * created from an <em>accuracy level</em>, a whole number from 1 to 16, never from a scaling
 * factor. Each level is twice as accurate as the one before:
 *
 * <pre>
 *   level  1  about 16%        level  9  about 0.0625%
 *   level  2  about 8%         level 10  about 0.031%
 *   level  3  about 4%         level 11  about 0.016%
 *   level  4  about 2%         level 12  about 0.0078%
 *   level  5  about 1%         level 13  about 0.0039%
 *   level  6  about 0.5%       level 14  about 0.002%
 *   level  7  about 0.25%      level 15  about 0.001%
 *   level  8  about 0.125%     level 16  about 0.0005%
 * </pre>
 *
 * <p>The level is not the scaling factor m that the bytes store: level L means m = 2^(L − 1), so
 * the default level 5 is m = 16. Every level's factor divides the next one's, so any two ladder
 * sketches merge, and the result takes the coarser (lower) level.
 */
public class LadderEulerSketch extends EulerSketch {
  public static final int MIN_ACCURACY_LEVEL = 1;
  public static final int MAX_ACCURACY_LEVEL = 16;
  /** Level 5: m = 16, about 1% relative accuracy. */
  public static final int DEFAULT_ACCURACY_LEVEL = 5;

  /** Creates an empty sketch at the default accuracy level, 5 (about 1%). */
  public LadderEulerSketch() {
    this(DEFAULT_SCALING_FACTOR);
  }

  /** Takes a scaling factor, so it stays private: callers name an accuracy level instead. */
  private LadderEulerSketch(int scalingFactor) {
    super(requireLadder(scalingFactor));
  }

  /**
   * Creates an empty sketch at an accuracy level.
   *
   * @param accuracyLevel a whole number from 1 (about 16%) to 16 (about 0.0005%); 5 is about 1%
   * @throws IllegalArgumentException if the level is outside 1 to 16
   */
  public static LadderEulerSketch ofAccuracyLevel(int accuracyLevel) {
    return new LadderEulerSketch(scalingFactorOfLevel(accuracyLevel));
  }

  /**
   * The scaling factor m of an accuracy level: 2^(level − 1).
   *
   * @throws IllegalArgumentException if the level is outside 1 to 16
   */
  public static int scalingFactorOfLevel(int accuracyLevel) {
    if (accuracyLevel < MIN_ACCURACY_LEVEL || accuracyLevel > MAX_ACCURACY_LEVEL) {
      throw new IllegalArgumentException(
          "accuracy level must be a whole number from 1 to 16, got " + accuracyLevel);
    }
    return 1 << (accuracyLevel - 1);
  }

  /** The relative accuracy α of an accuracy level, by the spec's exact steps. */
  public static double accuracyOfLevel(int accuracyLevel) {
    return accuracyOf(scalingFactorOfLevel(accuracyLevel));
  }

  /**
   * The lowest (coarsest) accuracy level that is at least as accurate as
   * {@code relativeAccuracy}.
   *
   * @throws IllegalArgumentException if α is NaN, 0 or less, or 1 or more, or finer than level 16
   */
  public static int accuracyLevelFor(double relativeAccuracy) {
    // The smallest allowed m is at most 32,768, so the next power of two up is too.
    int m = scalingFactorFor(relativeAccuracy);
    int below = Integer.highestOneBit(m);
    int ladder = below == m ? m : below << 1;
    return Integer.numberOfTrailingZeros(ladder) + 1;
  }

  /**
   * Creates an empty sketch at the lowest accuracy level that is at least as accurate as
   * {@code relativeAccuracy}.
   */
  public static LadderEulerSketch forAccuracy(double relativeAccuracy) {
    return ofAccuracyLevel(accuracyLevelFor(relativeAccuracy));
  }

  /**
   * Decodes a sketch whose scaling factor is on the ladder.
   *
   * @throws MalformedSketchException if the bytes are not a well-formed sketch
   * @throws IllegalArgumentException if the sketch is well-formed but its factor is off the ladder
   */
  public static LadderEulerSketch decode(byte[] bytes) {
    return Codec.decode(bytes, LadderEulerSketch::new);
  }

  /**
   * Reads a ladder sketch from its text form; see {@link EulerSketch#fromText}.
   *
   * @throws MalformedSketchException if the text is not Base64 or its bytes are not a well-formed
   *     sketch
   * @throws IllegalArgumentException if the sketch is well-formed but its factor is off the ladder
   */
  public static LadderEulerSketch fromText(CharSequence text) {
    return decode(SketchText.decode(text));
  }

  @Override
  public LadderEulerSketch copy() {
    LadderEulerSketch out = new LadderEulerSketch(scalingFactor());
    copyInto(out);
    return out;
  }

  private static int requireLadder(int m) {
    if (m < MIN_SCALING_FACTOR || m > MAX_SCALING_FACTOR || Integer.bitCount(m) != 1) {
      throw new IllegalArgumentException(
          "a ladder sketch needs a scaling factor that is a power of two from 1 to 32768, got " + m);
    }
    return m;
  }
}
