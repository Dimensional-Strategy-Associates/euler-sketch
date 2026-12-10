package bench;

import com.datadoghq.sketch.ddsketch.DDSketch;
import com.datadoghq.sketch.ddsketch.DDSketchProtoBinding;
import com.datadoghq.sketch.ddsketch.DDSketches;
import com.datadoghq.sketch.ddsketch.encoding.GrowingByteArrayOutput;
import com.dimensionalstrategy.eulersketch.LadderEulerSketch;
import com.github.luben.zstd.Zstd;
import com.tdunning.math.stats.MergingDigest;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.apache.datasketches.kll.KllDoublesSketch;

/**
 * The comparison half of the EulerSketch benchmark: DDSketch's own encodings, zstd, KLL and
 * t-digest, measured on the same doubles the Rust half generated.
 *
 * <pre>
 * Compare sizes NAME DATA SKETCHES OUT        sizes of EulerSketch and DDSketch, with and without zstd
 * Compare rank  NAME DATA SKETCHES TRUTH OUT SIZES LEVELS  value and rank error of KLL, t-digest and DDSketch
 * </pre>
 */
public final class Compare {
  static final double[] QS = {0.01, 0.1, 0.5, 0.9, 0.99, 0.999};
  static final String[] Q_COLUMNS = {"p1", "p10", "p50", "p90", "p99", "p99.9"};

  public static void main(String[] args) throws Exception {
    switch (args[0]) {
      case "sizes" -> sizes(args[1], args[2], args[3], args[4]);
      case "rank" -> rank(args[1], args[2], args[3], args[4], args[5], args[6], args[7]);
      case "versions" -> versions();
      default -> throw new IllegalArgumentException("unknown command " + args[0]);
    }
  }

  static void versions() {
    System.out.println("java," + System.getProperty("java.version"));
    System.out.println("sketches-java," + version(DDSketch.class));
    System.out.println("datasketches-java," + version(KllDoublesSketch.class));
    System.out.println("t-digest," + version(MergingDigest.class));
    System.out.println("zstd-jni," + version(Zstd.class));
  }

  static String version(Class<?> c) {
    String path = c.getProtectionDomain().getCodeSource().getLocation().getPath();
    String jar = path.substring(path.lastIndexOf('/') + 1).replace(".jar", "");
    return jar.replaceAll("^.*?-(\\d.*)$", "$1");
  }

  /** The first values of a file of little-endian doubles. */
  static double[] read(String path, long limit) throws IOException {
    try (FileChannel ch = FileChannel.open(Paths.get(path), StandardOpenOption.READ)) {
      int n = (int) Math.min(ch.size() / 8, limit);
      double[] out = new double[n];
      ByteBuffer buf = ByteBuffer.allocateDirect(1 << 20).order(ByteOrder.LITTLE_ENDIAN);
      int i = 0;
      while (i < n) {
        buf.clear();
        if (ch.read(buf) < 0) {
          break;
        }
        buf.flip();
        while (buf.remaining() >= 8 && i < n) {
          out[i++] = buf.getDouble();
        }
      }
      return out;
    }
  }

  /** size, level and Base64 text of each sketch the Rust half wrote. */
  record Stored(long size, int level, byte[] bytes) {}

  static List<Stored> sketches(String path) throws IOException {
    List<Stored> out = new ArrayList<>();
    for (String line : Files.readAllLines(Paths.get(path), StandardCharsets.US_ASCII)) {
      String[] cells = line.split("\t");
      out.add(new Stored(Long.parseLong(cells[0]), Integer.parseInt(cells[1]), Base64.getDecoder().decode(cells[2])));
    }
    return out;
  }

  static int zstd(byte[] bytes) {
    return Zstd.compress(bytes).length;
  }

  // ---- Sizes ----

  static void sizes(String name, String dataPath, String sketchPath, String outPath) throws Exception {
    List<Stored> stored = sketches(sketchPath);
    long max = stored.stream().mapToLong(Stored::size).max().orElse(0);
    double[] values = read(dataPath, max);
    long[] sizes = stored.stream().mapToLong(Stored::size).distinct().sorted().toArray();
    int[] levels = stored.stream().mapToInt(Stored::level).distinct().sorted().toArray();
    Map<String, Stored> byKey = new HashMap<>();
    for (Stored s : stored) {
      byKey.put(s.size() + "/" + s.level(), s);
    }
    // DDSketch's dense store allocates the whole index span, so the full double range is
    // measured only up to level 10.
    int ddMaxLevel = name.equals("full_double_range") ? 10 : 16;
    ExecutorService pool = Executors.newFixedThreadPool(Math.min(4, Runtime.getRuntime().availableProcessors()));
    List<Future<String>> parts = new ArrayList<>();
    for (int level : levels) {
      parts.add(pool.submit(() -> {
        StringBuilder sb = new StringBuilder();
        double alpha = LadderEulerSketch.accuracyOfLevel(level);
        DDSketch dd = level <= ddMaxLevel ? DDSketches.unboundedDense(alpha) : null;
        int done = 0;
        for (long size : sizes) {
          if (dd != null) {
            try {
              for (int i = done; i < size; i++) {
                dd.accept(values[i]);
              }
            } catch (IllegalArgumentException e) {
              // DDSketch rejects values beyond the range its mapping can index.
              dd = null;
            }
          }
          done = (int) size;
          Stored s = byKey.get(size + "/" + level);
          // The Java core must read the Rust port's bytes and write the same bytes back.
          LadderEulerSketch euler = LadderEulerSketch.decode(s.bytes());
          boolean identical = Arrays.equals(euler.encode(), s.bytes()) && euler.count() == size;
          sb.append(name).append(',').append(size).append(',').append(level).append(',').append(alpha).append(',')
              .append(s.bytes().length).append(',').append(zstd(s.bytes())).append(',').append(identical);
          if (dd != null) {
            byte[] proto = DDSketchProtoBinding.toProto(dd).toByteArray();
            GrowingByteArrayOutput out = GrowingByteArrayOutput.withDefaultInitialCapacity();
            dd.encode(out, false);
            byte[] compact = Arrays.copyOf(out.backingArray(), out.numWrittenBytes());
            sb.append(',').append(proto.length).append(',').append(zstd(proto)).append(',').append(compact.length)
                .append(',').append(zstd(compact));
          } else {
            sb.append(",,,,");
          }
          sb.append('\n');
        }
        return sb.toString();
      }));
    }
    pool.shutdown();
    try (PrintWriter w = new PrintWriter(outPath, StandardCharsets.US_ASCII)) {
      w.println("dataset,size,level,alpha,eulersketch_bytes,eulersketch_zstd_bytes,java_core_rewrites_identical_bytes,"
          + "ddsketch_protobuf_bytes,ddsketch_protobuf_zstd_bytes,ddsketch_compact_bytes,ddsketch_compact_zstd_bytes");
      for (Future<String> part : parts) {
        w.print(part.get());
      }
    }
  }

  // ---- KLL and t-digest ----

  static byte[] kllBytes(double[] values, int n, int k) {
    return kll(values, n, k).toByteArray();
  }

  static KllDoublesSketch kll(double[] values, int n, int k) {
    KllDoublesSketch sk = KllDoublesSketch.newHeapInstance(k);
    for (int i = 0; i < n; i++) {
      sk.update(values[i]);
    }
    return sk;
  }

  static MergingDigest tdigest(double[] values, int n, double compression) {
    MergingDigest d = new MergingDigest(compression);
    for (int i = 0; i < n; i++) {
      d.add(values[i]);
    }
    d.compress();
    return d;
  }

  static int shareAtOrBelow(double[] sorted, double v) {
    int lo = 0;
    int hi = sorted.length;
    while (lo < hi) {
      int mid = (lo + hi) >>> 1;
      if (sorted[mid] <= v) {
        lo = mid + 1;
      } else {
        hi = mid;
      }
    }
    return lo;
  }

  static void row(StringBuilder sb, String name, int n, int level, String match, String sketch, String param,
      int bytes, int trial, double q, double exact, double estimate, double[] sorted) {
    double rel = estimate == exact ? 0.0 : Math.abs(estimate - exact) / Math.abs(exact);
    double rank = shareAtOrBelow(sorted, estimate) / (double) sorted.length;
    sb.append(name).append(',').append(n).append(',').append(level).append(',').append(match).append(',')
        .append(sketch).append(',').append(param).append(',').append(bytes).append(',').append(trial).append(',')
        .append(q).append(',').append(exact).append(',').append(estimate).append(',').append(rel).append(',')
        .append(rank).append(',').append(rank - q).append('\n');
  }

  static void rank(String name, String dataPath, String sketchPath, String truthPath, String outPath,
      String sizeList, String levelList) throws Exception {
    Map<Long, double[]> truth = new HashMap<>();
    List<String> lines = Files.readAllLines(Paths.get(truthPath));
    List<String> header = Arrays.asList(lines.get(0).split(","));
    for (String line : lines.subList(1, lines.size())) {
      String[] cells = line.split(",");
      double[] exact = new double[QS.length];
      for (int i = 0; i < QS.length; i++) {
        exact[i] = Double.parseDouble(cells[header.indexOf(Q_COLUMNS[i])]);
      }
      truth.put(Long.parseLong(cells[header.indexOf("size")]), exact);
    }
    Map<String, Stored> byKey = new HashMap<>();
    for (Stored s : sketches(sketchPath)) {
      byKey.put(s.size() + "/" + s.level(), s);
    }
    StringBuilder sb = new StringBuilder(
        "dataset,size,eulersketch_level,match,sketch,setting,bytes,trial,q,exact,estimate,value_rel_err,true_rank_at_or_below,rank_err\n");
    final int trials = 5;
    for (String sizeText : sizeList.split(",")) {
      int n = Integer.parseInt(sizeText);
      double[] exact = truth.get((long) n);
      if (exact == null) {
        continue;
      }
      double[] values = read(dataPath, n);
      double[] sorted = values.clone();
      Arrays.parallelSort(sorted);
      // Each library at its default setting, whatever size that gives.
      for (int trial = 0; trial < trials; trial++) {
        KllDoublesSketch k = kll(values, n, 200);
        for (int i = 0; i < QS.length; i++) {
          row(sb, name, n, 0, "default", "kll", "k=200", k.toByteArray().length, trial, QS[i], exact[i], k.getQuantile(QS[i]), sorted);
        }
      }
      MergingDigest td = tdigest(values, n, 100);
      for (int i = 0; i < QS.length; i++) {
        row(sb, name, n, 0, "default", "tdigest", "compression=100", td.smallByteSize(), 0, QS[i], exact[i], td.quantile(QS[i]), sorted);
      }
      // Each library at the largest setting whose serialized size is at most the EulerSketch's.
      for (String levelText : levelList.split(",")) {
        int level = Integer.parseInt(levelText);
        int target = byKey.get(n + "/" + level).bytes().length;
        int lo = 8;
        int hi = 65535;
        while (lo < hi) {
          int mid = (lo + hi + 1) >>> 1;
          if (kllBytes(values, n, mid).length <= target) {
            lo = mid;
          } else {
            hi = mid - 1;
          }
        }
        for (int trial = 0; trial < trials; trial++) {
          KllDoublesSketch k = kll(values, n, lo);
          int bytes = k.toByteArray().length;
          for (int i = 0; i < QS.length; i++) {
            row(sb, name, n, level, bytes <= target ? "equal_size" : "smallest_possible", "kll", "k=" + lo, bytes, trial, QS[i], exact[i], k.getQuantile(QS[i]), sorted);
          }
        }
        int clo = 5;
        int chi = 20000;
        while (clo < chi) {
          int mid = (clo + chi + 1) >>> 1;
          if (tdigest(values, n, mid).smallByteSize() <= target) {
            clo = mid;
          } else {
            chi = mid - 1;
          }
        }
        MergingDigest d = tdigest(values, n, clo);
        for (int i = 0; i < QS.length; i++) {
          row(sb, name, n, level, d.smallByteSize() <= target ? "equal_size" : "smallest_possible", "tdigest", "compression=" + clo, d.smallByteSize(), 0, QS[i], exact[i], d.quantile(QS[i]), sorted);
        }
        equalAccuracy(sb, name, n, level, values, exact, sorted, trials);
        ddsketch(sb, name, n, level, values, exact, sorted);
      }
    }
    Files.writeString(Paths.get(outPath), sb.toString());
  }

  /** The quantiles the equal-accuracy search must get right: p50, p99 and p99.9. */
  static final int[] ACCURACY_QS = {2, 4, 5};
  static final int[] KLL_LADDER = {8, 16, 32, 64, 128, 256, 512, 1024, 2048, 4096, 8192, 16384, 32768, 65535};
  static final int[] TDIGEST_LADDER = {25, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 20000};

  static boolean within(double estimate, double exact, double alpha) {
    return estimate == exact || Math.abs(estimate - exact) <= alpha * Math.abs(exact);
  }

  /**
   * The smallest setting of each library, from a fixed ladder, whose value error at p50, p99 and
   * p99.9 is within the EulerSketch level's relative error: in every one of the runs for KLL,
   * which is randomized. If no setting on the ladder reaches it, the largest one is reported as
   * accuracy_not_reached.
   */
  static void equalAccuracy(StringBuilder sb, String name, int n, int level, double[] values, double[] exact,
      double[] sorted, int trials) {
    double alpha = LadderEulerSketch.accuracyOfLevel(level);
    for (int step = 0; step < KLL_LADDER.length; step++) {
      int k = KLL_LADDER[step];
      KllDoublesSketch[] runs = new KllDoublesSketch[trials];
      boolean ok = true;
      for (int trial = 0; trial < trials; trial++) {
        runs[trial] = kll(values, n, k);
        for (int i : ACCURACY_QS) {
          ok &= within(runs[trial].getQuantile(QS[i]), exact[i], alpha);
        }
      }
      if (ok || step == KLL_LADDER.length - 1) {
        for (int trial = 0; trial < trials; trial++) {
          for (int i = 0; i < QS.length; i++) {
            row(sb, name, n, level, ok ? "equal_accuracy" : "accuracy_not_reached", "kll", "k=" + k,
                runs[trial].toByteArray().length, trial, QS[i], exact[i], runs[trial].getQuantile(QS[i]), sorted);
          }
        }
        break;
      }
    }
    for (int step = 0; step < TDIGEST_LADDER.length; step++) {
      int compression = TDIGEST_LADDER[step];
      MergingDigest d = tdigest(values, n, compression);
      boolean ok = true;
      for (int i : ACCURACY_QS) {
        ok &= within(d.quantile(QS[i]), exact[i], alpha);
      }
      if (ok || step == TDIGEST_LADDER.length - 1) {
        for (int i = 0; i < QS.length; i++) {
          row(sb, name, n, level, ok ? "equal_accuracy" : "accuracy_not_reached", "tdigest",
              "compression=" + compression, d.smallByteSize(), 0, QS[i], exact[i], d.quantile(QS[i]), sorted);
        }
        break;
      }
    }
  }

  /** DDSketch at the EulerSketch level's relative error, in its compact encoding. */
  static void ddsketch(StringBuilder sb, String name, int n, int level, double[] values, double[] exact,
      double[] sorted) {
    double alpha = LadderEulerSketch.accuracyOfLevel(level);
    DDSketch dd = DDSketches.unboundedDense(alpha);
    try {
      for (int i = 0; i < n; i++) {
        dd.accept(values[i]);
      }
    } catch (IllegalArgumentException e) {
      return; // a value beyond the range DDSketch's mapping can index
    }
    GrowingByteArrayOutput out = GrowingByteArrayOutput.withDefaultInitialCapacity();
    try {
      dd.encode(out, false);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    for (int i = 0; i < QS.length; i++) {
      row(sb, name, n, level, "same_accuracy", "ddsketch", "relative_accuracy=" + alpha, out.numWrittenBytes(), 0,
          QS[i], exact[i], dd.getValueAtQuantile(QS[i]), sorted);
    }
  }
}
