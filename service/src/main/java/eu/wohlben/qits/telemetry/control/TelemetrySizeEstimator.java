package eu.wohlben.qits.telemetry.control;

import eu.wohlben.qits.telemetry.dto.HistogramData;
import eu.wohlben.qits.telemetry.dto.MetricPoint;
import eu.wohlben.qits.telemetry.dto.SpanEvent;
import eu.wohlben.qits.telemetry.dto.StoredLog;
import eu.wohlben.qits.telemetry.dto.StoredSpan;
import java.util.List;
import java.util.Map;

/**
 * Approximate retained heap size of stored telemetry records, in the same spirit as the command
 * ring buffer's byte cap: cheap and deterministic, not JOL-exact. 2 bytes per string char, a flat
 * overhead per object/map entry. Deterministic matters — the store adds the estimate on append and
 * subtracts the identical value on evict, so the running totals never drift.
 */
final class TelemetrySizeEstimator {

  /** Rough per-object / per-map-entry overhead (headers, references, boxing). */
  private static final int ENTRY_OVERHEAD = 48;

  /** A boxed {@code Long}/{@code Double} in a list: the reference plus the box. */
  private static final int BOXED_NUMBER = 24;

  private TelemetrySizeEstimator() {}

  static int bytesOf(StoredSpan span) {
    int size = ENTRY_OVERHEAD;
    size += chars(span.traceId()) + chars(span.spanId()) + chars(span.parentSpanId());
    size += chars(span.serviceName()) + chars(span.scopeName()) + chars(span.name());
    size += chars(span.kind()) + chars(span.status()) + chars(span.statusMessage());
    size += bytesOf(span.attributes()) + bytesOf(span.resourceAttributes());
    size += bytesOf(span.events());
    return size;
  }

  static int bytesOf(StoredLog log) {
    int size = ENTRY_OVERHEAD;
    size += chars(log.severityText()) + chars(log.body());
    size += chars(log.traceId()) + chars(log.spanId()) + chars(log.serviceName());
    size += bytesOf(log.attributes()) + bytesOf(log.resourceAttributes());
    return size;
  }

  static int bytesOf(MetricPoint point) {
    int size = ENTRY_OVERHEAD;
    size += chars(point.name()) + chars(point.description()) + chars(point.unit());
    size += chars(point.type()) + chars(point.serviceName()) + chars(point.temporality());
    size += bytesOf(point.attributes()) + bytesOf(point.resourceAttributes());
    size += bytesOf(point.histogram());
    return size;
  }

  /**
   * A histogram payload: one object plus a boxed slot per bucket bound and bucket count — these
   * arrays are the bulk of a histogram point, and a 20-bucket latency histogram outweighs the rest
   * of its point.
   */
  static int bytesOf(HistogramData histogram) {
    if (histogram == null) {
      return 0;
    }
    int size = ENTRY_OVERHEAD;
    size += slots(histogram.bounds()) + slots(histogram.counts());
    size += bytesOf(histogram.positive()) + bytesOf(histogram.negative());
    return size;
  }

  private static int bytesOf(HistogramData.Buckets buckets) {
    return buckets == null ? 0 : ENTRY_OVERHEAD + slots(buckets.counts());
  }

  private static int slots(List<?> values) {
    return values == null ? 0 : values.size() * BOXED_NUMBER;
  }

  private static int bytesOf(List<SpanEvent> events) {
    int size = 0;
    for (SpanEvent event : events) {
      size += ENTRY_OVERHEAD + chars(event.name()) + bytesOf(event.attributes());
    }
    return size;
  }

  private static int bytesOf(Map<String, String> attributes) {
    int size = 0;
    for (Map.Entry<String, String> entry : attributes.entrySet()) {
      size += ENTRY_OVERHEAD + chars(entry.getKey()) + chars(entry.getValue());
    }
    return size;
  }

  private static int chars(String value) {
    return value == null ? 0 : value.length() * 2;
  }
}
