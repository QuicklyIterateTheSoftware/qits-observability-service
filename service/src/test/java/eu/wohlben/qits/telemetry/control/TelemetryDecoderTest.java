package eu.wohlben.qits.telemetry.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.telemetry.TelemetryFixtures;
import eu.wohlben.qits.telemetry.dto.HistogramData;
import eu.wohlben.qits.telemetry.dto.MetricPoint;
import eu.wohlben.qits.telemetry.dto.StoredLog;
import eu.wohlben.qits.telemetry.dto.StoredSpan;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.ArrayValue;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import io.opentelemetry.proto.logs.v1.SeverityNumber;
import io.opentelemetry.proto.metrics.v1.AggregationTemporality;
import io.opentelemetry.proto.metrics.v1.ExponentialHistogram;
import io.opentelemetry.proto.metrics.v1.ExponentialHistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.Histogram;
import io.opentelemetry.proto.metrics.v1.HistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import io.opentelemetry.proto.metrics.v1.Sum;
import io.opentelemetry.proto.metrics.v1.Summary;
import io.opentelemetry.proto.metrics.v1.SummaryDataPoint;
import java.util.List;
import org.junit.jupiter.api.Test;

class TelemetryDecoderTest {

  private final TelemetryDecoder decoder = new TelemetryDecoder();

  @Test
  void decodesErrorSpanWithExceptionEventAndResourceAttributes() {
    List<StoredSpan> spans =
        decoder.decodeSpans(
            TelemetryFixtures.errorTraceRequest(
                "my-service",
                "repo-1",
                "wt-1",
                TelemetryFixtures.TRACE_ID_A,
                TelemetryFixtures.SPAN_ID_A),
            42L);

    assertEquals(1, spans.size());
    StoredSpan span = spans.getFirst();
    assertEquals(TelemetryFixtures.TRACE_ID_A, span.traceId());
    assertEquals(TelemetryFixtures.SPAN_ID_A, span.spanId());
    assertEquals("", span.parentSpanId());
    assertEquals("my-service", span.serviceName());
    assertEquals("test-instrumentation", span.scopeName());
    assertEquals("SERVER", span.kind());
    assertEquals("ERROR", span.status());
    assertEquals("boom", span.statusMessage());
    assertEquals("repo-1", span.resourceAttributes().get("qits.repository.id"));
    assertEquals("wt-1", span.resourceAttributes().get("qits.workspace.id"));
    assertEquals(42L, span.receivedAtMillis());
    assertTrue(span.isError());
    assertTrue(span.hasExceptionEvent());
    assertEquals(
        "java.lang.IllegalStateException",
        span.events().getFirst().attributes().get("exception.type"));
  }

  @Test
  void decodesLogWithTraceCorrelationAndObservedTimeFallback() {
    List<StoredLog> logs =
        decoder.decodeLogs(
            TelemetryFixtures.logsRequest(
                "my-service",
                "repo-1",
                "wt-1",
                SeverityNumber.SEVERITY_NUMBER_ERROR,
                "it broke",
                TelemetryFixtures.TRACE_ID_A),
            42L);
    assertEquals(1, logs.size());
    StoredLog log = logs.getFirst();
    assertEquals("it broke", log.body());
    assertEquals(17, log.severityNumber());
    assertTrue(log.isError());
    assertEquals(TelemetryFixtures.TRACE_ID_A, log.traceId());
    assertTrue(log.hasTrace());
    assertEquals("my-service", log.serviceName());

    // A record with no timeUnixNano falls back to observedTimeUnixNano.
    ExportLogsServiceRequest observedOnly =
        ExportLogsServiceRequest.newBuilder()
            .addResourceLogs(
                ResourceLogs.newBuilder()
                    .setResource(TelemetryFixtures.resource("svc", "r", "w"))
                    .addScopeLogs(
                        ScopeLogs.newBuilder()
                            .addLogRecords(
                                LogRecord.newBuilder()
                                    .setObservedTimeUnixNano(777L)
                                    .setBody(AnyValue.newBuilder().setStringValue("late")))))
            .build();
    assertEquals(777L, decoder.decodeLogs(observedOnly, 1L).getFirst().epochNanos());
  }

  @Test
  void decodesGaugeAndMonotonicSum() {
    ExportMetricsServiceRequest request =
        TelemetryFixtures.metricsRequest("my-service", "repo-1", "wt-1", 12.5, 300);
    List<MetricPoint> points = decoder.decodeMetrics(request, 42L);

    assertEquals(2, points.size());
    MetricPoint gauge = points.getFirst();
    assertEquals("jvm.memory.used", gauge.name());
    assertEquals("GAUGE", gauge.type());
    assertNull(gauge.temporality(), "a gauge has no temporality");
    assertNull(gauge.histogram());
    assertEquals(12.5, gauge.value());
    assertEquals("heap", gauge.attributes().get("pool"));
    MetricPoint counter = points.getLast();
    assertEquals("http.server.requests", counter.name());
    assertEquals("COUNTER", counter.type());
    assertEquals(300.0, counter.value());
  }

  @Test
  void typesASumByItsFlagsAndCarriesItsTemporality() {
    Metric queueDepth =
        Metric.newBuilder()
            .setName("queue.depth")
            .setSum(
                Sum.newBuilder()
                    .setIsMonotonic(false)
                    .setAggregationTemporality(
                        AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE)
                    .addDataPoints(NumberDataPoint.newBuilder().setTimeUnixNano(5L).setAsInt(-3)))
            .build();
    Metric requests =
        Metric.newBuilder()
            .setName("requests")
            .setSum(
                Sum.newBuilder()
                    .setIsMonotonic(true)
                    .setAggregationTemporality(AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA)
                    .addDataPoints(
                        NumberDataPoint.newBuilder().setTimeUnixNano(5L).setAsDouble(7.5)))
            .build();

    List<MetricPoint> points =
        decoder.decodeMetrics(
            TelemetryFixtures.metricsRequest("svc", "r", "w", queueDepth, requests), 1L);

    assertEquals(2, points.size());
    assertEquals("UP_DOWN_COUNTER", points.getFirst().type());
    assertEquals("CUMULATIVE", points.getFirst().temporality());
    assertEquals(-3.0, points.getFirst().value());
    assertEquals("COUNTER", points.getLast().type());
    assertEquals("DELTA", points.getLast().temporality());
    assertEquals(7.5, points.getLast().value());
  }

  @Test
  void keepsAnExplicitHistogramAsSent() {
    List<MetricPoint> points =
        decoder.decodeMetrics(
            TelemetryFixtures.metricsRequest(
                "svc",
                "r",
                "w",
                TelemetryFixtures.latencyHistogram("/work", 9_000L, 1, 2, 3, 4)),
            1L);

    assertEquals(1, points.size());
    MetricPoint point = points.getFirst();
    assertEquals("http.server.request.duration", point.name());
    assertEquals("HISTOGRAM", point.type());
    assertEquals("CUMULATIVE", point.temporality());
    assertEquals(9_000L, point.epochNanos());
    assertEquals("/work", point.attributes().get("http.route"));
    HistogramData h = point.histogram();
    assertEquals(10L, h.count());
    assertEquals(2.0, h.sum(), 1e-9);
    assertEquals(0.05, h.min());
    assertEquals(2.0, h.max());
    assertEquals(List.of(0.1, 0.5, 1.0), h.bounds());
    assertEquals(List.of(1L, 2L, 3L, 4L), h.counts());
    assertNull(h.scale());
    assertNull(h.positive());
    assertEquals(0.2, point.value(), 1e-9, "a histogram's value is its mean");
  }

  @Test
  void aHistogramWithoutSumMinOrMaxSaysSoRatherThanZero() {
    Metric bare =
        Metric.newBuilder()
            .setName("latency")
            .setHistogram(
                Histogram.newBuilder()
                    .setAggregationTemporality(AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA)
                    .addDataPoints(
                        HistogramDataPoint.newBuilder().setCount(2).addBucketCounts(2)))
            .build();

    MetricPoint point =
        decoder
            .decodeMetrics(TelemetryFixtures.metricsRequest("svc", "r", "w", bare), 1L)
            .getFirst();

    assertEquals("DELTA", point.temporality());
    assertEquals(2L, point.histogram().count());
    assertNull(point.histogram().sum());
    assertNull(point.histogram().min());
    assertNull(point.histogram().max());
    assertEquals(List.of(), point.histogram().bounds());
    assertEquals(0.0, point.value());
  }

  @Test
  void keepsAnExponentialHistogramAsSent() {
    Metric exponential =
        Metric.newBuilder()
            .setName("rpc.duration")
            .setUnit("ms")
            .setExponentialHistogram(
                ExponentialHistogram.newBuilder()
                    .setAggregationTemporality(AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA)
                    .addDataPoints(
                        ExponentialHistogramDataPoint.newBuilder()
                            .setTimeUnixNano(11L)
                            .setScale(3)
                            .setZeroCount(1)
                            .setCount(7)
                            .setSum(35.0)
                            .setMin(0.0)
                            .setMax(12.0)
                            .setPositive(
                                ExponentialHistogramDataPoint.Buckets.newBuilder()
                                    .setOffset(-2)
                                    .addBucketCounts(2)
                                    .addBucketCounts(3))
                            .setNegative(
                                ExponentialHistogramDataPoint.Buckets.newBuilder()
                                    .setOffset(4)
                                    .addBucketCounts(1))))
            .build();

    MetricPoint point =
        decoder
            .decodeMetrics(TelemetryFixtures.metricsRequest("svc", "r", "w", exponential), 1L)
            .getFirst();

    assertEquals("EXPONENTIAL_HISTOGRAM", point.type());
    assertEquals("DELTA", point.temporality());
    HistogramData h = point.histogram();
    assertEquals(7L, h.count());
    assertEquals(35.0, h.sum());
    assertEquals(0.0, h.min());
    assertEquals(12.0, h.max());
    assertEquals(3, h.scale());
    assertEquals(1L, h.zeroCount());
    assertEquals(new HistogramData.Buckets(-2, List.of(2L, 3L)), h.positive());
    assertEquals(new HistogramData.Buckets(4, List.of(1L)), h.negative());
    assertNull(h.bounds());
    assertEquals(5.0, point.value());
  }

  @Test
  void dropsSummaries() {
    Metric summary =
        Metric.newBuilder()
            .setName("gc.pause")
            .setSummary(
                Summary.newBuilder()
                    .addDataPoints(SummaryDataPoint.newBuilder().setCount(1).setSum(2.0)))
            .build();
    assertTrue(
        decoder
            .decodeMetrics(TelemetryFixtures.metricsRequest("svc", "r", "w", summary), 1L)
            .isEmpty());
  }

  @Test
  void flattensStructuredAttributeValues() {
    AnyValue array =
        AnyValue.newBuilder()
            .setArrayValue(
                ArrayValue.newBuilder()
                    .addValues(AnyValue.newBuilder().setIntValue(1))
                    .addValues(AnyValue.newBuilder().setStringValue("two")))
            .build();
    ExportLogsServiceRequest request =
        ExportLogsServiceRequest.newBuilder()
            .addResourceLogs(
                ResourceLogs.newBuilder()
                    .setResource(TelemetryFixtures.resource("svc", "r", "w"))
                    .addScopeLogs(
                        ScopeLogs.newBuilder()
                            .addLogRecords(
                                LogRecord.newBuilder().setTimeUnixNano(1).setBody(array))))
            .build();

    assertEquals("[1,two]", decoder.decodeLogs(request, 1L).getFirst().body());
  }
}
