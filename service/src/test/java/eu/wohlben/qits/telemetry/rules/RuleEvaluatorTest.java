package eu.wohlben.qits.telemetry.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@link RuleEvaluator}: every aggregation, the merge, resets, coverage and the thresholds. */
class RuleEvaluatorTest {

  static final Instant NOW = Instant.parse("2026-01-01T01:00:00Z");
  static final String SOURCE = "_service/qits-example";

  static RuleDefinition rule(String metric, String aggregation, Double warn, Double crit) {
    return rule(metric, Map.of(), aggregation, "5m", warn, crit, null);
  }

  static RuleDefinition rule(
      String metric,
      Map<String, String> where,
      String aggregation,
      String window,
      Double warn,
      Double crit,
      String direction) {
    return new RuleDefinition(
        "r", "a rule", metric, where, aggregation, window, warn, crit, direction);
  }

  static RulePoint gauge(String series, int secondsAgo, double value) {
    return number(series, "GAUGE", null, secondsAgo, value);
  }

  static RulePoint number(
      String series, String type, String temporality, int secondsAgo, double value) {
    return new RulePoint(
        SOURCE,
        "m|s=" + series,
        NOW.minusSeconds(secondsAgo),
        "m",
        Map.of("s", series),
        type,
        temporality,
        value,
        null);
  }

  static RulePoint explicit(
      String series, String temporality, int secondsAgo, double sum, long... counts) {
    long count = 0;
    for (long c : counts) {
      count += c;
    }
    List<Long> list = new ArrayList<>();
    for (long c : counts) {
      list.add(c);
    }
    return new RulePoint(
        SOURCE,
        "m|s=" + series,
        NOW.minusSeconds(secondsAgo),
        "m",
        Map.of("s", series),
        "HISTOGRAM",
        temporality,
        count == 0 ? 0 : sum / count,
        Distribution.explicit(count, sum, null, null, List.of(0.1, 0.5, 1.0), list));
  }

  // --- gauges ----------------------------------------------------------------------------------

  @Test
  void gaugesAggregateOverEveryPointOfEveryMatchingSeries() {
    List<RulePoint> points =
        List.of(
            gauge("a", 400, 100), // before the window: ignored
            gauge("a", 200, 4),
            gauge("b", 100, 8),
            gauge("a", 10, 6));
    assertEquals(6.0, value(rule("m", "avg", null, 10.0), points));
    assertEquals(4.0, value(rule("m", "min", null, 10.0), points));
    assertEquals(8.0, value(rule("m", "max", null, 10.0), points));
    assertEquals(6.0, value(rule("m", "last", null, 10.0), points));
  }

  @Test
  void whereNarrowsToTheMatchingSeries() {
    List<RulePoint> points = List.of(gauge("a", 200, 4), gauge("b", 100, 8));
    RuleDefinition onlyB = rule("m", Map.of("s", "b"), "avg", "5m", null, 10.0, null);
    assertEquals(8.0, value(onlyB, points));
  }

  @Test
  void upDownCountersReadLikeGauges() {
    List<RulePoint> points =
        List.of(
            number("a", "UP_DOWN_COUNTER", "CUMULATIVE", 100, 5),
            number("a", "UP_DOWN_COUNTER", "CUMULATIVE", 50, 3));
    assertEquals(3.0, value(rule("m", "last", null, 10.0), points));
    assertEquals(5.0, value(rule("m", "max", null, 10.0), points));
  }

  // --- counters --------------------------------------------------------------------------------

  @Test
  void aCumulativeCounterIncreasesByItsStepsFromTheBaselineBeforeTheWindow() {
    List<RulePoint> points =
        List.of(
            number("a", "COUNTER", "CUMULATIVE", 330, 10), // the baseline
            number("a", "COUNTER", "CUMULATIVE", 200, 40),
            number("a", "COUNTER", "CUMULATIVE", 10, 70));
    assertEquals(60.0, value(rule("m", "increase", null, 1000.0), points));
    // covered: the baseline reaches before the window, so the rate is over the five minutes
    assertEquals(60.0 / 300, value(rule("m", "rate", null, 1000.0), points), 1e-9);
  }

  @Test
  void aCounterResetIsARestartNotANegativeStep() {
    List<RulePoint> points =
        List.of(
            number("a", "COUNTER", "CUMULATIVE", 330, 100),
            number("a", "COUNTER", "CUMULATIVE", 200, 150),
            number("a", "COUNTER", "CUMULATIVE", 100, 20), // restarted: 20 since the restart
            number("a", "COUNTER", "CUMULATIVE", 10, 50));
    assertEquals(50 + 20 + 30, value(rule("m", "increase", null, 1000.0), points));
  }

  @Test
  void deltaCountersSumTheirValuesAndSeriesAreSummed() {
    List<RulePoint> points =
        List.of(
            number("a", "COUNTER", "DELTA", 400, 99), // before the window
            number("a", "COUNTER", "DELTA", 200, 3),
            number("a", "COUNTER", "DELTA", 100, 4),
            number("b", "COUNTER", "DELTA", 50, 5));
    assertEquals(12.0, value(rule("m", "increase", null, 1000.0), points));
  }

  @Test
  void aRateWhileWarmingUpIsOverTheCoveredSpan() {
    List<RulePoint> points =
        List.of(
            number("a", "COUNTER", "CUMULATIVE", 100, 10),
            number("a", "COUNTER", "CUMULATIVE", 0, 30));
    RuleEvaluation evaluation =
        RuleEvaluator.evaluate(rule("m", "rate", null, 1000.0), points, NOW);
    assertTrue(evaluation.warmingUp());
    assertEquals(NOW.minusSeconds(100), evaluation.coveredFrom());
    assertEquals(20.0 / 100, evaluation.value(), 1e-9);
  }

  // --- histograms ------------------------------------------------------------------------------

  @Test
  void aCumulativeHistogramReadsTheWindowsBucketIncrease() {
    // Before the window 10 observations, all under 0.1; in it 100 more: 50 / 40 / 10 / 0.
    List<RulePoint> points =
        List.of(
            explicit("a", "CUMULATIVE", 330, 0.5, 10, 0, 0, 0),
            explicit("a", "CUMULATIVE", 100, 20.5, 40, 30, 0, 0),
            explicit("a", "CUMULATIVE", 10, 30.5, 60, 40, 10, 0));
    assertEquals(100.0, value(rule("m", "count", null, 1000.0), points));
    assertEquals(0.30, value(rule("m", "avg", null, 1000.0), points), 1e-9);
    // p50: the 50th observation is the last of the first bucket (0, 0.1]
    assertEquals(0.1, value(rule("m", "p50", null, 1000.0), points), 1e-9);
    // p90: 90th observation, 40 into the 40 of (0.1, 0.5] → its upper end
    assertEquals(0.5, value(rule("m", "p90", null, 1000.0), points), 1e-9);
    // p95: 95th, 5 into the 10 of (0.5, 1.0] → halfway
    assertEquals(0.75, value(rule("m", "p95", null, 1000.0), points), 1e-9);
    // p99: 9 of 10 into (0.5, 1.0]
    assertEquals(0.95, value(rule("m", "p99", null, 1000.0), points), 1e-9);
  }

  @Test
  void aHistogramResetIsARestart() {
    List<RulePoint> points =
        List.of(
            explicit("a", "CUMULATIVE", 330, 10, 100, 100, 0, 0),
            explicit("a", "CUMULATIVE", 10, 1.0, 0, 0, 2, 0)); // restarted: 2 observations since
    assertEquals(2.0, value(rule("m", "count", null, 1000.0), points));
    assertEquals(1.0, value(rule("m", "p99", null, 1000.0), points), 0.02);
  }

  @Test
  void deltaHistogramsOfTwoSeriesMergeTheirBuckets() {
    List<RulePoint> points =
        List.of(
            explicit("a", "DELTA", 100, 1, 10, 0, 0, 0),
            explicit("b", "DELTA", 50, 1, 0, 10, 0, 0));
    assertEquals(20.0, value(rule("m", "count", null, 1000.0), points));
    // the 10th of 20 is the last of (−∞, 0.1], closed at 0 on the left
    assertEquals(0.1, value(rule("m", "p50", null, 1000.0), points), 1e-9);
    // the 18th: 8 of the 10 in (0.1, 0.5]
    assertEquals(0.42, value(rule("m", "p90", null, 1000.0), points), 1e-9);
  }

  @Test
  void theOpenLastBucketIsClosedByTheMax() {
    RulePoint over =
        new RulePoint(
            SOURCE, "m|s=a", NOW.minusSeconds(10), "m", Map.of("s", "a"), "HISTOGRAM", "DELTA",
            2, Distribution.explicit(2, 4.0, 1.5, 3.0, List.of(1.0), List.of(0L, 2L)));
    assertEquals(2.0, value(rule("m", "p50", null, 1000.0), List.of(over)), 1e-9);
    assertEquals(3.0, value(rule("m", "p99", null, 1000.0), List.of(over)), 0.03);
  }

  @Test
  void anExponentialHistogramInterpolatesWithinItsBuckets() {
    // scale 0: bucket i is (2^i, 2^(i+1)]. Offset 1: (2,4] holds 2, (4,8] holds 2.
    RulePoint exp =
        new RulePoint(
            SOURCE, "m|s=a", NOW.minusSeconds(10), "m", Map.of("s", "a"),
            "EXPONENTIAL_HISTOGRAM", "DELTA", 5,
            Distribution.exponential(4, 20.0, 3.0, 7.0, 0, 0, 1, List.of(2L, 2L), 0, List.of()));
    assertEquals(4.0, value(rule("m", "p50", null, 1000.0), List.of(exp)), 1e-9);
    // the 3.6th: 1.6 of the 2 in (4, 8]
    assertEquals(7.2, value(rule("m", "p90", null, 1000.0), List.of(exp)), 1e-9);
    assertEquals(5.0, value(rule("m", "avg", null, 1000.0), List.of(exp)), 1e-9);
    assertEquals(4.0, value(rule("m", "count", null, 1000.0), List.of(exp)), 1e-9);
  }

  @Test
  void aCumulativeExponentialHistogramDiffsByBucketIndex() {
    RulePoint before =
        new RulePoint(
            SOURCE, "m|s=a", NOW.minusSeconds(200), "m", Map.of("s", "a"),
            "EXPONENTIAL_HISTOGRAM", "CUMULATIVE", 3,
            Distribution.exponential(2, 6.0, null, null, 0, 0, 1, List.of(2L), 0, List.of()));
    RulePoint after =
        new RulePoint(
            SOURCE, "m|s=a", NOW.minusSeconds(10), "m", Map.of("s", "a"),
            "EXPONENTIAL_HISTOGRAM", "CUMULATIVE", 5,
            Distribution.exponential(
                4, 20.0, null, null, 0, 0, 1, List.of(2L, 2L), 0, List.of()));
    // the window added two observations, both in (4, 8]
    assertEquals(2.0, value(rule("m", "count", null, 1000.0), List.of(before, after)));
    assertEquals(7.0, value(rule("m", "avg", null, 1000.0), List.of(before, after)), 1e-9);
    assertEquals(6.0, value(rule("m", "p50", null, 1000.0), List.of(before, after)), 1e-9);
  }

  @Test
  void aWindowWithNoObservationHasNoPercentile() {
    List<RulePoint> points =
        List.of(
            explicit("a", "CUMULATIVE", 100, 1, 2, 0, 0, 0),
            explicit("a", "CUMULATIVE", 10, 1, 2, 0, 0, 0));
    RuleEvaluation evaluation =
        RuleEvaluator.evaluate(rule("m", "p95", null, 1.0), points, NOW);
    assertEquals(RuleState.NO_DATA, evaluation.state());
    assertEquals(0.0, value(rule("m", "count", null, 1000.0), points));
  }

  // --- states ----------------------------------------------------------------------------------

  @Test
  void thresholdsAboveAndBelow() {
    List<RulePoint> points = List.of(gauge("a", 10, 5));
    assertEquals(RuleState.OK, state(rule("m", "last", 6.0, 8.0), points));
    assertEquals(RuleState.WARN, state(rule("m", "last", 4.0, 8.0), points));
    assertEquals(RuleState.CRIT, state(rule("m", "last", 2.0, 4.0), points));
    assertEquals(RuleState.OK, state(rule("m", "last", 5.0, null), points), "at is not beyond");
    RuleDefinition below = rule("m", Map.of(), "last", "5m", 6.0, 4.0, "below");
    assertEquals(RuleState.WARN, state(below, points));
    RuleDefinition belowCrit = rule("m", Map.of(), "last", "5m", 8.0, 6.0, "below");
    assertEquals(RuleState.CRIT, state(belowCrit, points));
  }

  @Test
  void noPointInTheWindowIsNoDataNeverOk() {
    RuleEvaluation evaluation =
        RuleEvaluator.evaluate(rule("m", "last", 6.0, 8.0), List.of(gauge("a", 400, 1)), NOW);
    assertEquals(RuleState.NO_DATA, evaluation.state());
    assertNull(evaluation.value());
    assertEquals(
        RuleState.NO_DATA,
        RuleEvaluator.evaluate(rule("m", "last", 6.0, 8.0), List.of(), NOW).state());
  }

  @Test
  void anAggregationThatDoesNotFitTheTypeIsInvalid() {
    RuleEvaluation evaluation =
        RuleEvaluator.evaluate(rule("m", "p95", null, 1.0), List.of(gauge("a", 10, 1)), NOW);
    assertEquals(RuleState.INVALID, evaluation.state());
    assertTrue(evaluation.note().contains("p95"), evaluation.note());
    assertEquals(
        RuleState.INVALID,
        RuleEvaluator.evaluate(
                rule("m", "rate", null, 1.0),
                List.of(number("a", "UP_DOWN_COUNTER", "CUMULATIVE", 10, 1)),
                NOW)
            .state());
  }

  @Test
  void coverageSaysWhetherTheDataReachesTheWindowsStart() {
    RuleEvaluation covered =
        RuleEvaluator.evaluate(
            rule("m", "avg", null, 10.0), List.of(gauge("a", 301, 1), gauge("a", 10, 1)), NOW);
    assertFalse(covered.warmingUp());
    assertEquals(NOW.minusSeconds(300), covered.coveredFrom());
    RuleEvaluation warming =
        RuleEvaluator.evaluate(rule("m", "avg", null, 10.0), List.of(gauge("a", 60, 1)), NOW);
    assertTrue(warming.warmingUp());
    assertEquals(NOW.minusSeconds(60), warming.coveredFrom());
  }

  @Test
  void stepsEvaluateAsOfEachStep() {
    List<RulePoint> points = List.of(gauge("a", 600, 1), gauge("a", 300, 2), gauge("a", 0, 3));
    List<RuleEvaluator.Step> steps =
        RuleEvaluator.steps(
            rule("m", Map.of(), "last", "1m", 1.5, null, null), points, NOW.minusSeconds(600),
            NOW, 2);
    assertEquals(2, steps.size());
    assertEquals(2.0, steps.get(0).value());
    assertEquals(RuleState.WARN, steps.get(0).state());
    assertEquals(3.0, steps.get(1).value());
  }

  @Test
  void theMarginIsATenthAndAtLeastFiveMinutes() {
    assertEquals(Duration.ofMinutes(5), RuleEvaluator.margin(Duration.ofMinutes(5)));
    assertEquals(Duration.ofMinutes(144), RuleEvaluator.margin(Duration.ofHours(24)));
  }

  private static Double value(RuleDefinition definition, List<RulePoint> points) {
    RuleEvaluation evaluation = RuleEvaluator.evaluate(definition, points, NOW);
    return evaluation.value();
  }

  private static RuleState state(RuleDefinition definition, List<RulePoint> points) {
    return RuleEvaluator.evaluate(definition, points, NOW).state();
  }
}
