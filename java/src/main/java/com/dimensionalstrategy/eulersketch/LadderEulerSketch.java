package com.dimensionalstrategy.eulersketch;

/**
 * An {@link EulerSketch} restricted to the recommended ladder of accuracy levels: scaling
 * factors that are powers of two, m = 1, 2, 4 … 32,768. Every level divides the next, so any
 * two ladder sketches merge.
 */
public class LadderEulerSketch extends EulerSketch {

  /** Creates an empty sketch at the default level, m = 16 (about 1%). */
  public LadderEulerSketch() {
    this(DEFAULT_SCALING_FACTOR);
  }

  /**
   * Creates an empty sketch.
   *
   * @throws IllegalArgumentException if m is not a power of two from 1 to 32,768
   */
  public LadderEulerSketch(int scalingFactor) {
    super(requireLadder(scalingFactor));
  }

  /**
   * Creates an empty sketch at the coarsest ladder level that is at least as accurate as
   * {@code relativeAccuracy}.
   */
  public static LadderEulerSketch forAccuracy(double relativeAccuracy) {
    int m = scalingFactorFor(relativeAccuracy);
    int ladder = Integer.highestOneBit(m);
    return new LadderEulerSketch(ladder == m ? m : ladder << 1);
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

  @Override
  public LadderEulerSketch copy() {
    LadderEulerSketch out = new LadderEulerSketch(scalingFactor());
    copyInto(out);
    return out;
  }

  private static int requireLadder(int m) {
    if (m < MIN_SCALING_FACTOR || m > MAX_SCALING_FACTOR || Integer.bitCount(m) != 1) {
      throw new IllegalArgumentException(
          "ladder scaling factor must be a power of two from 1 to 32768, got " + m);
    }
    return m;
  }
}
