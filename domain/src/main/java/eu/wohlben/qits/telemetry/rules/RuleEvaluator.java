package eu.wohlben.qits.telemetry.rules;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The rules' arithmetic (ticket qits-3215): plain functions from a definition, the points of the
 * series it reads and "now" to a {@link RuleEvaluation}. No clock, no store, no framework, so {@code
 * RuleEvaluatorTest} pins every aggregation with hand-built points.
 *
 * <h2>Which points count</h2>
 *
 * <p>The points of {@code metric} whose attributes hold every {@code where} entry, observed in the
 * window {@code (now - window, now]}. Several matching series are <b>merged</b>: a gauge aggregates
 * over all their points, a counter sums their increases, a histogram merges their buckets. No point
 * in the window is {@code NO_DATA} — never OK. Points before the window serve two purposes only: a
 * cumulative series' last point before the window is the baseline its first in-window point is
 * diffed against, and the earliest point overall says whether the data reaches back to the window's
 * start; when it does not, the evaluation is {@code warmingUp} and {@code coveredFrom} is that
 * earliest point.
 *
 * <h2>The aggregations</h2>
 *
 * <ul>
 *   <li>Gauge and up-down counter: {@code avg}, {@code min}, {@code max} over every point; {@code
 *       last} is the most recent point of any matching series.
 *   <li>Counter, {@code increase}: a cumulative series adds each step between consecutive points,
 *       and a step down is a restart, so it adds the new value whole; a delta series adds its
 *       values. {@code rate} is the increase per second over the window, or over the covered span
 *       while warming up.
 *   <li>Histogram (explicit or exponential): the window's bucket increase, built the same way per
 *       series (a cumulative step where any bucket or the count went down is a restart). {@code
 *       count} is the observations, {@code avg} sum over count, and {@code pNN} walks the merged
 *       buckets and interpolates linearly within the bucket the quantile falls in. The open first
 *       and last buckets are closed by the window's {@code min} / {@code max} when the producer
 *       sent them (else by 0 and the last bound). A window with no observation is {@code NO_DATA}.
 * </ul>
 *
 * <p>An aggregation that does not fit the series' type is {@code INVALID}. A value strictly beyond
 * {@code crit} is {@code CRIT}, else strictly beyond {@code warn} {@code WARN}, else {@code OK};
 * "beyond" is above for {@code direction: above}, below for {@code below}.
 */
public final class RuleEvaluator {

  /** What the retention keeps beyond a window: 10 %, and at least five minutes. */
  public static final Duration MIN_MARGIN = Duration.ofMinutes(5);

  private RuleEvaluator() {}

  /** The margin kept beyond {@code window}: {@code max(window / 10, 5m)}. */
  public static Duration margin(Duration window) {
    Duration tenth = window.dividedBy(10);
    return tenth.compareTo(MIN_MARGIN) > 0 ? tenth : MIN_MARGIN;
  }

  /** Evaluates {@code definition} over {@code points} at {@code now}. */
  public static RuleEvaluation evaluate(
      RuleDefinition definition, List<RulePoint> points, Instant now) {
    String invalid = definition.validate();
    if (invalid != null) {
      return RuleEvaluation.invalid(invalid);
    }
    Aggregation aggregation = definition.aggregationKind();
    Instant windowStart = now.minus(definition.windowDuration());

    List<RulePoint> matching = new ArrayList<>();
    for (RulePoint point : points) {
      if (point.metric().equals(definition.metric())
          && point.matches(definition.where())
          && !point.observedAt().isAfter(now)) {
        matching.add(point);
      }
    }
    matching.sort(Comparator.comparing(RulePoint::observedAt));
    List<RulePoint> inWindow =
        matching.stream().filter(p -> p.observedAt().isAfter(windowStart)).toList();
    if (inWindow.isEmpty()) {
      return RuleEvaluation.noData("no point of " + definition.metric() + " in the window");
    }
    Set<String> types = new TreeSet<>();
    inWindow.forEach(p -> types.add(p.type()));
    if (types.size() > 1) {
      return RuleEvaluation.invalid(
          "the series of " + definition.metric() + " carry several types " + types);
    }
    String type = types.iterator().next();
    if (!aggregation.fits(type)) {
      return RuleEvaluation.invalid(
          "aggregation " + aggregation.wire() + " does not fit a " + type + " metric");
    }

    Instant earliest = matching.getFirst().observedAt();
    boolean warmingUp = earliest.isAfter(windowStart);
    Instant coveredFrom = warmingUp ? earliest : windowStart;

    Computed computed =
        switch (type) {
          case Aggregation.Types.COUNTER ->
              counter(aggregation, matching, windowStart, now, coveredFrom);
          case Aggregation.Types.HISTOGRAM, Aggregation.Types.EXPONENTIAL_HISTOGRAM ->
              histogram(aggregation, matching, windowStart);
          default -> gauge(aggregation, inWindow);
        };
    if (computed.value() == null) {
      return new RuleEvaluation(RuleState.NO_DATA, null, warmingUp, coveredFrom, computed.note());
    }
    double value = computed.value();
    return new RuleEvaluation(judge(definition, value), value, warmingUp, coveredFrom, null);
  }

  /** One aggregated value per step over {@code (from, to]}, each evaluated as if "now" were then. */
  public static List<Step> steps(
      RuleDefinition definition, List<RulePoint> points, Instant from, Instant to, int count) {
    List<Step> steps = new ArrayList<>();
    if (count < 1 || !to.isAfter(from)) {
      return steps;
    }
    long spanMillis = Duration.between(from, to).toMillis();
    for (int i = 1; i <= count; i++) {
      Instant at = from.plusMillis(spanMillis * i / count);
      RuleEvaluation evaluation = evaluate(definition, points, at);
      steps.add(new Step(at, evaluation.value(), evaluation.state()));
    }
    return steps;
  }

  /** One graph step: the aggregated value at {@code at} (null without one) and its state. */
  public record Step(Instant at, Double value, RuleState state) {}

  /** CRIT / WARN / OK for a value; see the class comment for "beyond". */
  public static RuleState judge(RuleDefinition definition, double value) {
    boolean above = definition.directionKind() != Direction.BELOW;
    if (definition.crit() != null && beyond(value, definition.crit(), above)) {
      return RuleState.CRIT;
    }
    if (definition.warn() != null && beyond(value, definition.warn(), above)) {
      return RuleState.WARN;
    }
    return RuleState.OK;
  }

  private static boolean beyond(double value, double threshold, boolean above) {
    return above ? value > threshold : value < threshold;
  }

  private record Computed(Double value, String note) {
    static Computed of(double value) {
      return new Computed(value, null);
    }

    static Computed none(String note) {
      return new Computed(null, note);
    }
  }

  // --- gauges ----------------------------------------------------------------------------------

  private static Computed gauge(Aggregation aggregation, List<RulePoint> inWindow) {
    return switch (aggregation) {
      case MIN -> Computed.of(inWindow.stream().mapToDouble(RulePoint::value).min().orElseThrow());
      case MAX -> Computed.of(inWindow.stream().mapToDouble(RulePoint::value).max().orElseThrow());
      case LAST -> Computed.of(inWindow.getLast().value());
      default ->
          Computed.of(inWindow.stream().mapToDouble(RulePoint::value).average().orElseThrow());
    };
  }

  // --- counters --------------------------------------------------------------------------------

  private static Computed counter(
      Aggregation aggregation,
      List<RulePoint> matching,
      Instant windowStart,
      Instant now,
      Instant coveredFrom) {
    double increase = 0;
    for (List<RulePoint> series : bySeries(matching).values()) {
      List<RulePoint> used = window(series, windowStart);
      if (used.isEmpty()) {
        continue;
      }
      if (used.getFirst().cumulative()) {
        for (int i = 1; i < used.size(); i++) {
          double before = used.get(i - 1).value();
          double after = used.get(i).value();
          increase += after >= before ? after - before : after;
        }
      } else {
        for (RulePoint point : used) {
          if (point.observedAt().isAfter(windowStart)) {
            increase += point.value();
          }
        }
      }
    }
    if (aggregation == Aggregation.INCREASE) {
      return Computed.of(increase);
    }
    double seconds = Math.max(1d, Duration.between(coveredFrom, now).toMillis() / 1000d);
    return Computed.of(increase / seconds);
  }

  /**
   * A series' points that count for the window: those inside it, preceded — for a cumulative
   * series — by its last point before the window, the baseline the first is diffed against.
   */
  private static List<RulePoint> window(List<RulePoint> series, Instant windowStart) {
    List<RulePoint> used = new ArrayList<>();
    RulePoint baseline = null;
    for (RulePoint point : series) {
      if (point.observedAt().isAfter(windowStart)) {
        used.add(point);
      } else {
        baseline = point;
      }
    }
    if (baseline != null && baseline.cumulative() && !used.isEmpty()) {
      used.addFirst(baseline);
    }
    return used;
  }

  private static Map<String, List<RulePoint>> bySeries(List<RulePoint> sorted) {
    Map<String, List<RulePoint>> series = new LinkedHashMap<>();
    for (RulePoint point : sorted) {
      series.computeIfAbsent(point.seriesKey(), k -> new ArrayList<>()).add(point);
    }
    return series;
  }

  // --- histograms ------------------------------------------------------------------------------

  private static Computed histogram(
      Aggregation aggregation, List<RulePoint> matching, Instant windowStart) {
    Map<Range, Double> buckets = new HashMap<>();
    double count = 0;
    double sum = 0;
    boolean sumKnown = true;
    Double min = null;
    Double max = null;
    for (List<RulePoint> series : bySeries(matching).values()) {
      List<RulePoint> used = window(series, windowStart);
      if (used.isEmpty() || used.getFirst().histogram() == null) {
        continue;
      }
      boolean cumulative = used.getFirst().cumulative();
      for (int i = 0; i < used.size(); i++) {
        RulePoint point = used.get(i);
        Distribution after = point.histogram();
        if (after == null || !point.observedAt().isAfter(windowStart)) {
          continue; // the baseline only serves as the first step's "before"
        }
        if (after.min() != null) {
          min = min == null ? after.min() : Math.min(min, after.min());
        }
        if (after.max() != null) {
          max = max == null ? after.max() : Math.max(max, after.max());
        }
        Distribution before = cumulative && i > 0 ? used.get(i - 1).histogram() : null;
        if (cumulative && i == 0) {
          continue; // no "before": the first cumulative point is only a baseline
        }
        Map<Range, Double> step = ranges(after);
        double stepCount = after.count();
        Double stepSum = after.sum();
        if (before != null) {
          Map<Range, Double> diff = diff(step, ranges(before));
          if (diff != null && after.count() >= before.count()) {
            step = diff;
            stepCount = after.count() - before.count();
            stepSum =
                after.sum() == null || before.sum() == null ? null : after.sum() - before.sum();
          }
        }
        step.forEach((range, n) -> buckets.merge(range, n, Double::sum));
        count += stepCount;
        if (stepSum == null) {
          sumKnown = false;
        } else {
          sum += stepSum;
        }
      }
    }
    if (aggregation == Aggregation.COUNT) {
      return Computed.of(count);
    }
    if (count <= 0) {
      return Computed.none("no observation in the window");
    }
    if (aggregation == Aggregation.AVG) {
      return sumKnown ? Computed.of(sum / count) : Computed.none("the histogram carries no sum");
    }
    return Computed.of(quantile(buckets, aggregation.quantile(), min, max));
  }

  /** One bucket's value range: {@code (lower, upper]}, either end possibly infinite. */
  record Range(double lower, double upper) {}

  /** A distribution as its buckets, each with its count. */
  static Map<Range, Double> ranges(Distribution d) {
    Map<Range, Double> out = new HashMap<>();
    if (!d.exponential()) {
      List<Double> bounds = d.bounds() == null ? List.of() : d.bounds();
      List<Long> counts = d.counts() == null ? List.of() : d.counts();
      for (int i = 0; i < counts.size(); i++) {
        double lower = i == 0 ? Double.NEGATIVE_INFINITY : bounds.get(i - 1);
        double upper = i < bounds.size() ? bounds.get(i) : Double.POSITIVE_INFINITY;
        out.merge(new Range(lower, upper), (double) counts.get(i), Double::sum);
      }
      return out;
    }
    double base = Math.pow(2, Math.pow(2, -d.scale()));
    if (d.zeroCount() != null && d.zeroCount() > 0) {
      out.merge(new Range(0, 0), (double) d.zeroCount(), Double::sum);
    }
    List<Long> positive = d.positiveCounts() == null ? List.of() : d.positiveCounts();
    for (int i = 0; i < positive.size(); i++) {
      int index = d.positiveOffset() + i;
      out.merge(
          new Range(Math.pow(base, index), Math.pow(base, index + 1)),
          (double) positive.get(i),
          Double::sum);
    }
    List<Long> negative = d.negativeCounts() == null ? List.of() : d.negativeCounts();
    for (int i = 0; i < negative.size(); i++) {
      int index = d.negativeOffset() + i;
      out.merge(
          new Range(-Math.pow(base, index + 1), -Math.pow(base, index)),
          (double) negative.get(i),
          Double::sum);
    }
    return out;
  }

  /** {@code after - before} per bucket, or null when any bucket went down (a restart). */
  static Map<Range, Double> diff(Map<Range, Double> after, Map<Range, Double> before) {
    Map<Range, Double> out = new HashMap<>();
    for (Map.Entry<Range, Double> e : after.entrySet()) {
      double d = e.getValue() - before.getOrDefault(e.getKey(), 0d);
      if (d < 0) {
        return null;
      }
      out.put(e.getKey(), d);
    }
    for (Map.Entry<Range, Double> e : before.entrySet()) {
      if (e.getValue() > 0 && !after.containsKey(e.getKey())) {
        return null;
      }
    }
    return out;
  }

  /**
   * The {@code q} quantile of the buckets: the bucket the {@code q * total}-th observation falls in,
   * interpolated linearly between its ends. An open end is closed by {@code min} / {@code max}.
   */
  static double quantile(Map<Range, Double> buckets, double q, Double min, Double max) {
    TreeMap<Range, Double> sorted =
        new TreeMap<>(Comparator.comparingDouble(Range::upper).thenComparingDouble(Range::lower));
    buckets.forEach((range, n) -> sorted.merge(range, n, Double::sum));
    double total = sorted.values().stream().mapToDouble(Double::doubleValue).sum();
    double target = q * total;
    double seen = 0;
    Map.Entry<Range, Double> last = null;
    for (Map.Entry<Range, Double> e : sorted.entrySet()) {
      double n = e.getValue();
      if (n <= 0) {
        continue;
      }
      last = e;
      if (seen + n >= target) {
        return interpolate(e.getKey(), (target - seen) / n, min, max);
      }
      seen += n;
    }
    return last == null ? Double.NaN : interpolate(last.getKey(), 1, min, max);
  }

  private static double interpolate(Range range, double fraction, Double min, Double max) {
    double upper = range.upper();
    double lower = range.lower();
    if (Double.isInfinite(lower)) {
      lower = min != null && min <= upper ? min : (upper > 0 ? 0 : upper);
    }
    if (Double.isInfinite(upper)) {
      upper = max != null && max >= lower ? max : lower;
    }
    return lower + (upper - lower) * Math.max(0, Math.min(1, fraction));
  }
}
