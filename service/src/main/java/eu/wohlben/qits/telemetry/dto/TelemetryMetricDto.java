package eu.wohlben.qits.telemetry.dto;

import java.util.List;
import java.util.Map;

/**
 * One point of one metric series, as returned by the telemetry query surface — the latest one on
 * {@code GET /telemetry/metrics}, and the shape the live stream's metric frames carry.
 *
 * <p>{@code type} is {@code GAUGE}, {@code COUNTER} (monotonic Sum), {@code UP_DOWN_COUNTER}
 * (non-monotonic Sum), {@code HISTOGRAM} or {@code EXPONENTIAL_HISTOGRAM}; {@code temporality} is
 * {@code DELTA} or {@code CUMULATIVE} for Sums and histograms and null for gauges. See {@link
 * MetricPoint}.
 *
 * <p>The histogram fields are null on a number point. On a histogram point, {@code count}, {@code
 * sum}, {@code min} and {@code max} are the point's own ({@code sum}/{@code min}/{@code max} null
 * when the producer omitted them) and {@code value} is the mean; an explicit histogram carries
 * {@code bounds} and {@code counts} ({@code counts} one longer than {@code bounds}), an exponential
 * one {@code scale}, {@code zeroCount} and the {@code positive} / {@code negative} ranges. The
 * buckets are the producer's, never re-bucketed.
 *
 * <p>{@code resourceAttributes} carries the emitting resource whole, for the reason and with the
 * caveats written on {@link TelemetryLogDto}: a number is only comparable across a deploy if the
 * reader can see which build produced it.
 */
public record TelemetryMetricDto(
    String name,
    String description,
    String unit,
    String type,
    String temporality,
    double value,
    long epochNanos,
    String serviceName,
    Map<String, String> attributes,
    Map<String, String> resourceAttributes,
    Long count,
    Double sum,
    Double min,
    Double max,
    List<Double> bounds,
    List<Long> counts,
    Integer scale,
    Long zeroCount,
    HistogramData.Buckets positive,
    HistogramData.Buckets negative) {

  public static TelemetryMetricDto of(MetricPoint point) {
    HistogramData h = point.histogram();
    return new TelemetryMetricDto(
        point.name(),
        point.description(),
        point.unit(),
        point.type(),
        point.temporality(),
        point.value(),
        point.epochNanos(),
        point.serviceName(),
        point.attributes(),
        point.resourceAttributes(),
        h == null ? null : h.count(),
        h == null ? null : h.sum(),
        h == null ? null : h.min(),
        h == null ? null : h.max(),
        h == null ? null : h.bounds(),
        h == null ? null : h.counts(),
        h == null ? null : h.scale(),
        h == null ? null : h.zeroCount(),
        h == null ? null : h.positive(),
        h == null ? null : h.negative());
  }
}
