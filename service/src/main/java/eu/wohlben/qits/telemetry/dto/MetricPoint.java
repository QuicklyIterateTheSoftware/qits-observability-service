package eu.wohlben.qits.telemetry.dto;

import java.util.Map;

/**
 * One point of one metric series (name + attribute set) in the in-memory telemetry store. The store
 * keeps a bounded history of these per series ({@code qits.telemetry.max-points-per-series}).
 *
 * <p>{@code type} is the OTLP shape as the producer sent it: {@code GAUGE}; a Sum is {@code COUNTER}
 * when monotonic and {@code UP_DOWN_COUNTER} when not; {@code HISTOGRAM} and {@code
 * EXPONENTIAL_HISTOGRAM}. Summaries are dropped at decode time. {@code temporality} is {@code
 * DELTA} or {@code CUMULATIVE} for a Sum or a histogram and null for a gauge; a COUNTER value is
 * whatever the producer sent under that temporality — no rate math here.
 *
 * <p>{@code histogram} is non-null exactly for the two histogram types and carries the
 * distribution. For those, {@code value} is the point's mean ({@code sum / count}, 0 when there is
 * no sum or no count), so a reader that only knows numbers still sees something meaningful.
 */
public record MetricPoint(
    String name,
    String description,
    String unit,
    String type,
    double value,
    long epochNanos,
    Map<String, String> attributes,
    String serviceName,
    Map<String, String> resourceAttributes,
    long receivedAtMillis,
    String temporality,
    HistogramData histogram) {

  /** A number point with no temporality: a gauge, or a test's hand-built point. */
  public MetricPoint(
      String name,
      String description,
      String unit,
      String type,
      double value,
      long epochNanos,
      Map<String, String> attributes,
      String serviceName,
      Map<String, String> resourceAttributes,
      long receivedAtMillis) {
    this(
        name,
        description,
        unit,
        type,
        value,
        epochNanos,
        attributes,
        serviceName,
        resourceAttributes,
        receivedAtMillis,
        null,
        null);
  }

  /** The series identity: metric name plus its sorted attribute set. */
  public String seriesKey() {
    StringBuilder key = new StringBuilder(name);
    attributes.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(e -> key.append('|').append(e.getKey()).append('=').append(e.getValue()));
    return key.toString();
  }
}
