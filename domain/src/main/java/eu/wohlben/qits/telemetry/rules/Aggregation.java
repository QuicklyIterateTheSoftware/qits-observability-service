package eu.wohlben.qits.telemetry.rules;

import java.util.Locale;
import java.util.Set;

/**
 * How a rule turns the window's points into one value, and which metric types it fits:
 *
 * <ul>
 *   <li>{@code GAUGE}, {@code UP_DOWN_COUNTER}: {@code avg | min | max | last}, over every point of
 *       every matching series.
 *   <li>{@code COUNTER}: {@code rate} (per second) and {@code increase}, from cumulative
 *       differences with a reset read as a restart, or from summed deltas.
 *   <li>{@code HISTOGRAM}, {@code EXPONENTIAL_HISTOGRAM}: {@code p50 | p90 | p95 | p99} (linear
 *       interpolation within the bucket), {@code avg} (sum increase / count increase) and {@code
 *       count} (count increase).
 * </ul>
 */
public enum Aggregation {
  AVG(Set.of(Types.GAUGE, Types.UP_DOWN_COUNTER, Types.HISTOGRAM, Types.EXPONENTIAL_HISTOGRAM)),
  MIN(Set.of(Types.GAUGE, Types.UP_DOWN_COUNTER)),
  MAX(Set.of(Types.GAUGE, Types.UP_DOWN_COUNTER)),
  LAST(Set.of(Types.GAUGE, Types.UP_DOWN_COUNTER)),
  RATE(Set.of(Types.COUNTER)),
  INCREASE(Set.of(Types.COUNTER)),
  COUNT(Set.of(Types.HISTOGRAM, Types.EXPONENTIAL_HISTOGRAM)),
  P50(Set.of(Types.HISTOGRAM, Types.EXPONENTIAL_HISTOGRAM)),
  P90(Set.of(Types.HISTOGRAM, Types.EXPONENTIAL_HISTOGRAM)),
  P95(Set.of(Types.HISTOGRAM, Types.EXPONENTIAL_HISTOGRAM)),
  P99(Set.of(Types.HISTOGRAM, Types.EXPONENTIAL_HISTOGRAM));

  private final Set<String> types;

  Aggregation(Set<String> types) {
    this.types = types;
  }

  /** Whether this aggregation can be computed over a series of {@code metricType}. */
  public boolean fits(String metricType) {
    return types.contains(metricType);
  }

  /** The spelling the rule file and the API use. */
  public String wire() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** The quantile of a percentile aggregation, or NaN for the others. */
  public double quantile() {
    return switch (this) {
      case P50 -> 0.50;
      case P90 -> 0.90;
      case P95 -> 0.95;
      case P99 -> 0.99;
      default -> Double.NaN;
    };
  }

  /** The aggregation a file names, or null for anything else. */
  public static Aggregation parse(String value) {
    if (value == null) {
      return null;
    }
    for (Aggregation aggregation : values()) {
      if (aggregation.wire().equals(value.strip().toLowerCase(Locale.ROOT))) {
        return aggregation;
      }
    }
    return null;
  }

  /** The metric type names as the buffer writes them ({@code MetricPoint.type}). */
  public static final class Types {
    public static final String GAUGE = "GAUGE";
    public static final String COUNTER = "COUNTER";
    public static final String UP_DOWN_COUNTER = "UP_DOWN_COUNTER";
    public static final String HISTOGRAM = "HISTOGRAM";
    public static final String EXPONENTIAL_HISTOGRAM = "EXPONENTIAL_HISTOGRAM";
    public static final String DELTA = "DELTA";
    public static final String CUMULATIVE = "CUMULATIVE";

    private Types() {}
  }
}
