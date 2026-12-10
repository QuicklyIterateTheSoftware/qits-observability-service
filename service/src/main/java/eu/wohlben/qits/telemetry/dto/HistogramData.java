package eu.wohlben.qits.telemetry.dto;

import java.util.List;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

/**
 * The distribution half of a histogram point, kept as the producer sent it — the server never
 * re-buckets. One record for both OTLP shapes, with the other shape's parts null:
 *
 * <ul>
 *   <li><b>Explicit</b> ({@code HISTOGRAM}): {@code bounds} (OTLP {@code explicit_bounds}) and
 *       {@code counts} (OTLP {@code bucket_counts}, one longer than {@code bounds}: bucket {@code
 *       i} holds values in {@code (bounds[i-1], bounds[i]]}, the last one everything above).
 *   <li><b>Exponential</b> ({@code EXPONENTIAL_HISTOGRAM}): {@code scale}, {@code zeroCount} and
 *       the {@code positive} / {@code negative} ranges, each an {@code offset} plus its {@code
 *       counts}, exactly as OTLP defines them.
 * </ul>
 *
 * <p>{@code sum}, {@code min} and {@code max} are null when the producer did not set them (OTLP
 * marks all three optional; a histogram of negative-capable values may omit {@code sum}).
 */
public record HistogramData(
    long count,
    Double sum,
    Double min,
    Double max,
    List<Double> bounds,
    List<Long> counts,
    Integer scale,
    Long zeroCount,
    Buckets positive,
    Buckets negative) {

  /** An explicit-bounds histogram's payload. */
  public static HistogramData explicit(
      long count, Double sum, Double min, Double max, List<Double> bounds, List<Long> counts) {
    return new HistogramData(
        count, sum, min, max, List.copyOf(bounds), List.copyOf(counts), null, null, null, null);
  }

  /** An exponential histogram's payload. */
  public static HistogramData exponential(
      long count,
      Double sum,
      Double min,
      Double max,
      int scale,
      long zeroCount,
      Buckets positive,
      Buckets negative) {
    return new HistogramData(
        count, sum, min, max, null, null, scale, zeroCount, positive, negative);
  }

  /** {@code sum / count}, or 0 when there is no sum or nothing was counted. */
  public double mean() {
    return sum == null || count == 0 ? 0d : sum / count;
  }

  /** One side of an exponential histogram: bucket {@code offset + i} holds {@code counts[i]}. */
  @Schema(name = "TelemetryExponentialBuckets")
  public record Buckets(int offset, List<Long> counts) {
    public Buckets {
      counts = List.copyOf(counts);
    }
  }
}
