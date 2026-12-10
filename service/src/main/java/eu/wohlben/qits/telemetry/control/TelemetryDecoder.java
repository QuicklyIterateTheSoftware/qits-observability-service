package eu.wohlben.qits.telemetry.control;

import com.google.protobuf.ByteString;
import eu.wohlben.qits.telemetry.dto.HistogramData;
import eu.wohlben.qits.telemetry.dto.MetricPoint;
import eu.wohlben.qits.telemetry.dto.SpanEvent;
import eu.wohlben.qits.telemetry.dto.StoredLog;
import eu.wohlben.qits.telemetry.dto.StoredSpan;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import io.opentelemetry.proto.metrics.v1.AggregationTemporality;
import io.opentelemetry.proto.metrics.v1.ExponentialHistogram;
import io.opentelemetry.proto.metrics.v1.ExponentialHistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.Histogram;
import io.opentelemetry.proto.metrics.v1.HistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import io.opentelemetry.proto.metrics.v1.ResourceMetrics;
import io.opentelemetry.proto.metrics.v1.ScopeMetrics;
import io.opentelemetry.proto.metrics.v1.Sum;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;
import io.opentelemetry.proto.trace.v1.Span;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Decodes OTLP protobuf export requests into the store's slim records — the only class in the
 * codebase that touches {@code io.opentelemetry.proto.*}. Deliberately lossy: span links, dropped
 * counts, flags, trace state, schema URLs, scope attributes/version, exemplars and Summary metrics
 * are discarded, keeping the retained footprint small and the records plain. Gauges, Sums (typed by
 * monotonicity, with their temporality) and both histogram shapes are kept as sent.
 */
@ApplicationScoped
public class TelemetryDecoder {

  /** The OTel resource attribute the store's per-service bucketing keys on, too. */
  static final String SERVICE_NAME_ATTRIBUTE = "service.name";
  private static final HexFormat HEX = HexFormat.of();

  /** Decodes a trace export; {@code receivedAtMillis} is the server-clock ingest stamp. */
  public List<StoredSpan> decodeSpans(ExportTraceServiceRequest request, long receivedAtMillis) {
    List<StoredSpan> decoded = new ArrayList<>();
    for (ResourceSpans resourceSpans : request.getResourceSpansList()) {
      Map<String, String> resourceAttributes =
          attributes(resourceSpans.getResource().getAttributesList());
      String serviceName = resourceAttributes.getOrDefault(SERVICE_NAME_ATTRIBUTE, "");
      for (ScopeSpans scopeSpans : resourceSpans.getScopeSpansList()) {
        String scopeName = scopeSpans.getScope().getName();
        for (Span span : scopeSpans.getSpansList()) {
          decoded.add(
              new StoredSpan(
                  hex(span.getTraceId()),
                  hex(span.getSpanId()),
                  hex(span.getParentSpanId()),
                  serviceName,
                  scopeName,
                  span.getName(),
                  stripPrefix(span.getKind().name(), "SPAN_KIND_"),
                  span.getStartTimeUnixNano(),
                  span.getEndTimeUnixNano(),
                  stripPrefix(span.getStatus().getCode().name(), "STATUS_CODE_"),
                  span.getStatus().getMessage(),
                  attributes(span.getAttributesList()),
                  events(span.getEventsList()),
                  resourceAttributes,
                  receivedAtMillis));
        }
      }
    }
    return decoded;
  }

  /** Decodes a logs export; {@code receivedAtMillis} is the server-clock ingest stamp. */
  public List<StoredLog> decodeLogs(ExportLogsServiceRequest request, long receivedAtMillis) {
    List<StoredLog> decoded = new ArrayList<>();
    for (ResourceLogs resourceLogs : request.getResourceLogsList()) {
      Map<String, String> resourceAttributes =
          attributes(resourceLogs.getResource().getAttributesList());
      String serviceName = resourceAttributes.getOrDefault(SERVICE_NAME_ATTRIBUTE, "");
      for (ScopeLogs scopeLogs : resourceLogs.getScopeLogsList()) {
        for (LogRecord log : scopeLogs.getLogRecordsList()) {
          long epochNanos =
              log.getTimeUnixNano() != 0 ? log.getTimeUnixNano() : log.getObservedTimeUnixNano();
          decoded.add(
              new StoredLog(
                  epochNanos,
                  log.getSeverityNumberValue(),
                  log.getSeverityText(),
                  flatten(log.getBody()),
                  hex(log.getTraceId()),
                  hex(log.getSpanId()),
                  serviceName,
                  attributes(log.getAttributesList()),
                  resourceAttributes,
                  receivedAtMillis));
        }
      }
    }
    return decoded;
  }

  /**
   * Decodes a metrics export, keeping each point in the shape the producer sent it — the server
   * never re-buckets. Gauge → {@code GAUGE}; Sum → {@code COUNTER} when monotonic, {@code
   * UP_DOWN_COUNTER} when not; Histogram → {@code HISTOGRAM}; ExponentialHistogram → {@code
   * EXPONENTIAL_HISTOGRAM}. Every Sum and histogram point carries its {@code temporality} ({@code
   * DELTA} / {@code CUMULATIVE}); a gauge's is null. A histogram point's {@code value} is its mean
   * (see {@link MetricPoint}). Summaries are dropped.
   */
  public List<MetricPoint> decodeMetrics(
      ExportMetricsServiceRequest request, long receivedAtMillis) {
    List<MetricPoint> decoded = new ArrayList<>();
    for (ResourceMetrics resourceMetrics : request.getResourceMetricsList()) {
      Map<String, String> resourceAttributes =
          attributes(resourceMetrics.getResource().getAttributesList());
      String serviceName = resourceAttributes.getOrDefault(SERVICE_NAME_ATTRIBUTE, "");
      for (ScopeMetrics scopeMetrics : resourceMetrics.getScopeMetricsList()) {
        for (Metric metric : scopeMetrics.getMetricsList()) {
          PointFactory make =
              (type, temporality, value, epochNanos, attributes, histogram) ->
                  decoded.add(
                      new MetricPoint(
                          metric.getName(),
                          metric.getDescription(),
                          metric.getUnit(),
                          type,
                          value,
                          epochNanos,
                          attributes(attributes),
                          serviceName,
                          resourceAttributes,
                          receivedAtMillis,
                          temporality,
                          histogram));
          switch (metric.getDataCase()) {
            case GAUGE -> {
              for (NumberDataPoint point : metric.getGauge().getDataPointsList()) {
                make.add(
                    "GAUGE",
                    null,
                    number(point),
                    point.getTimeUnixNano(),
                    point.getAttributesList(),
                    null);
              }
            }
            case SUM -> {
              Sum sum = metric.getSum();
              String type = sum.getIsMonotonic() ? "COUNTER" : "UP_DOWN_COUNTER";
              String temporality = temporality(sum.getAggregationTemporality());
              for (NumberDataPoint point : sum.getDataPointsList()) {
                make.add(
                    type,
                    temporality,
                    number(point),
                    point.getTimeUnixNano(),
                    point.getAttributesList(),
                    null);
              }
            }
            case HISTOGRAM -> {
              Histogram histogram = metric.getHistogram();
              String temporality = temporality(histogram.getAggregationTemporality());
              for (HistogramDataPoint point : histogram.getDataPointsList()) {
                HistogramData data =
                    HistogramData.explicit(
                        point.getCount(),
                        point.hasSum() ? point.getSum() : null,
                        point.hasMin() ? point.getMin() : null,
                        point.hasMax() ? point.getMax() : null,
                        point.getExplicitBoundsList(),
                        point.getBucketCountsList());
                make.add(
                    "HISTOGRAM",
                    temporality,
                    data.mean(),
                    point.getTimeUnixNano(),
                    point.getAttributesList(),
                    data);
              }
            }
            case EXPONENTIAL_HISTOGRAM -> {
              ExponentialHistogram histogram = metric.getExponentialHistogram();
              String temporality = temporality(histogram.getAggregationTemporality());
              for (ExponentialHistogramDataPoint point : histogram.getDataPointsList()) {
                HistogramData data =
                    HistogramData.exponential(
                        point.getCount(),
                        point.hasSum() ? point.getSum() : null,
                        point.hasMin() ? point.getMin() : null,
                        point.hasMax() ? point.getMax() : null,
                        point.getScale(),
                        point.getZeroCount(),
                        buckets(point.getPositive()),
                        buckets(point.getNegative()));
                make.add(
                    "EXPONENTIAL_HISTOGRAM",
                    temporality,
                    data.mean(),
                    point.getTimeUnixNano(),
                    point.getAttributesList(),
                    data);
              }
            }
            default -> {
              // Summary (and a metric with no data at all): not kept.
            }
          }
        }
      }
    }
    return decoded;
  }

  /** Builds one decoded point of the metric being walked. */
  @FunctionalInterface
  private interface PointFactory {
    void add(
        String type,
        String temporality,
        double value,
        long epochNanos,
        List<KeyValue> attributes,
        HistogramData histogram);
  }

  private static double number(NumberDataPoint point) {
    return point.hasAsDouble() ? point.getAsDouble() : point.getAsInt();
  }

  /** {@code DELTA} / {@code CUMULATIVE}; null when the producer left it unspecified. */
  private static String temporality(AggregationTemporality temporality) {
    return switch (temporality) {
      case AGGREGATION_TEMPORALITY_DELTA -> "DELTA";
      case AGGREGATION_TEMPORALITY_CUMULATIVE -> "CUMULATIVE";
      default -> null;
    };
  }

  private static HistogramData.Buckets buckets(ExponentialHistogramDataPoint.Buckets buckets) {
    return new HistogramData.Buckets(buckets.getOffset(), buckets.getBucketCountsList());
  }

  private static List<SpanEvent> events(List<Span.Event> events) {
    return events.stream()
        .map(
            e -> new SpanEvent(e.getName(), e.getTimeUnixNano(), attributes(e.getAttributesList())))
        .toList();
  }

  private static Map<String, String> attributes(List<KeyValue> attributes) {
    Map<String, String> flattened = new LinkedHashMap<>();
    for (KeyValue attribute : attributes) {
      flattened.put(attribute.getKey(), flatten(attribute.getValue()));
    }
    return flattened;
  }

  /** Flattens any OTLP attribute value to a display string; nested structures via short forms. */
  private static String flatten(AnyValue value) {
    return switch (value.getValueCase()) {
      case STRING_VALUE -> value.getStringValue();
      case BOOL_VALUE -> String.valueOf(value.getBoolValue());
      case INT_VALUE -> String.valueOf(value.getIntValue());
      case DOUBLE_VALUE -> String.valueOf(value.getDoubleValue());
      case BYTES_VALUE -> Base64.getEncoder().encodeToString(value.getBytesValue().toByteArray());
      case ARRAY_VALUE ->
          value.getArrayValue().getValuesList().stream()
              .map(TelemetryDecoder::flatten)
              .collect(Collectors.joining(",", "[", "]"));
      case KVLIST_VALUE ->
          value.getKvlistValue().getValuesList().stream()
              .map(kv -> kv.getKey() + "=" + flatten(kv.getValue()))
              .collect(Collectors.joining(",", "{", "}"));
      case VALUE_NOT_SET -> "";
    };
  }

  private static String hex(ByteString id) {
    return id.isEmpty() ? "" : HEX.formatHex(id.toByteArray());
  }

  private static String stripPrefix(String enumName, String prefix) {
    return enumName.startsWith(prefix) ? enumName.substring(prefix.length()) : enumName;
  }
}
