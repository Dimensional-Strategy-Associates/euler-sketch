package com.dimensionalstrategy.eulersketch;

/** Thrown when bytes are not a well-formed EulerSketch v1 sketch. */
public class MalformedSketchException extends IllegalArgumentException {
  private static final long serialVersionUID = 1L;

  public MalformedSketchException(String message) {
    super(message);
  }
}
