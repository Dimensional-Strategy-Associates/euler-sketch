package com.dimensionalstrategy.eulersketch.trino;

import static io.trino.spi.type.DoubleType.DOUBLE;

import com.dimensionalstrategy.eulersketch.EulerSketch;
import io.airlift.slice.Slice;
import io.airlift.slice.Slices;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.function.Description;
import io.trino.spi.function.ScalarFunction;
import io.trino.spi.function.SqlNullable;
import io.trino.spi.function.SqlType;
import io.trino.spi.type.StandardTypes;
import java.util.OptionalDouble;
import java.util.OptionalInt;

/**
 * The eight scalar functions. Trino returns NULL without calling a method when any argument is
 * NULL, which is the rule in docs/SPEC.md: a NULL argument gives NULL before anything else is
 * checked.
 */
public final class EulerSketchScalarFunctions {
  private EulerSketchScalarFunctions() {}

  @ScalarFunction("euler_sketch_merge")
  @Description("Merges two EulerSketch sketches; the result has the coarser accuracy level")
  @SqlType(StandardTypes.VARBINARY)
  public static Slice merge(
      @SqlType(StandardTypes.VARBINARY) Slice a, @SqlType(StandardTypes.VARBINARY) Slice b) {
    EulerSketch left = SketchOps.decode("euler_sketch_merge", a);
    EulerSketch right = SketchOps.decode("euler_sketch_merge", b);
    SketchOps.merge("euler_sketch_merge", left, right);
    return Slices.wrappedBuffer(left.encode());
  }

  @ScalarFunction("euler_sketch_quantile")
  @Description("The value at quantile q, from 0 to 1, of an EulerSketch sketch; NULL if it is empty")
  @SqlNullable
  @SqlType(StandardTypes.DOUBLE)
  public static Double quantile(
      @SqlType(StandardTypes.VARBINARY) Slice sketch, @SqlType(StandardTypes.DOUBLE) double q) {
    SketchOps.checkQuantile("euler_sketch_quantile", q);
    OptionalDouble value = SketchOps.decode("euler_sketch_quantile", sketch).quantile(q);
    return value.isPresent() ? Double.valueOf(value.getAsDouble()) : null;
  }

  @ScalarFunction("euler_sketch_quantiles")
  @Description("Several quantiles of an EulerSketch sketch in one decode, in the order asked")
  @SqlType("array(double)")
  public static Block quantiles(
      @SqlType(StandardTypes.VARBINARY) Slice sketch, @SqlType("array(double)") Block qs) {
    int n = qs.getPositionCount();
    // Every q is checked before the sketch is read, so one bad element fails the whole call.
    for (int i = 0; i < n; i++) {
      if (!qs.isNull(i)) {
        SketchOps.checkQuantile("euler_sketch_quantiles", DOUBLE.getDouble(qs, i));
      }
    }
    EulerSketch decoded = SketchOps.decode("euler_sketch_quantiles", sketch);
    BlockBuilder out = DOUBLE.createBlockBuilder(null, n);
    for (int i = 0; i < n; i++) {
      OptionalDouble value =
          qs.isNull(i) ? OptionalDouble.empty() : decoded.quantile(DOUBLE.getDouble(qs, i));
      if (value.isPresent()) {
        DOUBLE.writeDouble(out, value.getAsDouble());
      } else {
        out.appendNull();
      }
    }
    return out.build();
  }

  @ScalarFunction("euler_sketch_count")
  @Description("The total number of values counted by an EulerSketch sketch")
  @SqlType(StandardTypes.BIGINT)
  public static long count(@SqlType(StandardTypes.VARBINARY) Slice sketch) {
    return SketchOps.decode("euler_sketch_count", sketch).count();
  }

  @ScalarFunction("euler_sketch_accuracy")
  @Description("The relative accuracy of an EulerSketch sketch, such as 0.0099997 at level 5")
  @SqlType(StandardTypes.DOUBLE)
  public static double accuracy(@SqlType(StandardTypes.VARBINARY) Slice sketch) {
    return SketchOps.decode("euler_sketch_accuracy", sketch).relativeAccuracy();
  }

  @ScalarFunction("euler_sketch_accuracy_level")
  @Description("The accuracy level, 1 to 16, of an EulerSketch sketch; NULL if it has none")
  @SqlNullable
  @SqlType(StandardTypes.INTEGER)
  public static Long accuracyLevel(@SqlType(StandardTypes.VARBINARY) Slice sketch) {
    OptionalInt level = SketchOps.decode("euler_sketch_accuracy_level", sketch).accuracyLevel();
    return level.isPresent() ? Long.valueOf(level.getAsInt()) : null;
  }

  @ScalarFunction("euler_sketch_to_text")
  @Description("An EulerSketch sketch as text: Base64 on one line")
  @SqlType(StandardTypes.VARCHAR)
  public static Slice toText(@SqlType(StandardTypes.VARBINARY) Slice sketch) {
    return Slices.utf8Slice(SketchOps.decode("euler_sketch_to_text", sketch).toText());
  }

  @ScalarFunction("euler_sketch_from_text")
  @Description("Reads an EulerSketch sketch back from its text form")
  @SqlType(StandardTypes.VARBINARY)
  public static Slice fromText(@SqlType(StandardTypes.VARCHAR) Slice text) {
    return Slices.wrappedBuffer(SketchOps.fromText("euler_sketch_from_text", text).encode());
  }
}
