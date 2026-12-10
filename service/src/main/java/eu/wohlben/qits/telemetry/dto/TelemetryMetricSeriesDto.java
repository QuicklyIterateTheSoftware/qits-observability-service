package eu.wohlben.qits.telemetry.dto;

import java.util.List;
import java.util.Map;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

/**
 * One metric series with the points the buffer still holds for it, oldest first, as {@code GET
 * /telemetry/metrics/series} returns it. The series-level fields are its latest point's; see {@link
 * TelemetryMetricDto} for what {@code type}, {@code temporality} and the histogram fields mean.
 */
@Schema(name = "TelemetryMetricSeries")
public record TelemetryMetricSeriesDto(
    String name,
    String description,
    String unit,
    String type,
    String temporality,
    String serviceName,
    Map<String, String> attributes,
    List<Point> points) {

  /** {@code points} must be non-empty and oldest first; the series fields come from the last. */
  public static TelemetryMetricSeriesDto of(List<MetricPoint> points) {
    MetricPoint latest = points.getLast();
    return new TelemetryMetricSeriesDto(
        latest.name(),
        latest.description(),
        latest.unit(),
        latest.type(),
        latest.temporality(),
        latest.serviceName(),
        latest.attributes(),
        points.stream().map(Point::of).toList());
  }

  /** One point: its time, its number (the mean for a histogram) and, for a histogram, its shape. */
  @Schema(name = "TelemetryMetricSeriesPoint")
  public record Point(
      long epochNanos,
      double value,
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

    public static Point of(MetricPoint point) {
      HistogramData h = point.histogram();
      return new Point(
          point.epochNanos(),
          point.value(),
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
}
