package eu.wohlben.qits.telemetry.contracts;

import static eu.wohlben.qits.telemetry.TelemetryFixtures.attribute;
import static eu.wohlben.qits.telemetry.TelemetryFixtures.spanBuilder;
import static eu.wohlben.qits.telemetry.TelemetryFixtures.traceRequest;

import com.google.protobuf.ByteString;
import eu.wohlben.qits.telemetry.control.ErrorFingerprinter;
import eu.wohlben.qits.telemetry.control.FakeRuleSource;
import eu.wohlben.qits.telemetry.control.MetricRuleEvaluation;
import eu.wohlben.qits.telemetry.control.MetricRuleRecorder;
import eu.wohlben.qits.telemetry.control.RuleReleases;
import eu.wohlben.qits.telemetry.control.TelemetryDecoder;
import eu.wohlben.qits.telemetry.control.TelemetryStore;
import eu.wohlben.qits.telemetry.issues.ErrorIssueDelta;
import eu.wohlben.qits.telemetry.issues.ErrorIssues;
import eu.wohlben.qits.telemetry.issues.persistence.ErrorIssueStore;
import eu.wohlben.qits.telemetry.testdb.ErrorIssueTables;
import eu.wohlben.qits.telemetry.testdb.MetricRuleTables;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import io.opentelemetry.proto.logs.v1.SeverityNumber;
import io.opentelemetry.proto.metrics.v1.AggregationTemporality;
import io.opentelemetry.proto.metrics.v1.ExponentialHistogram;
import io.opentelemetry.proto.metrics.v1.ExponentialHistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.Gauge;
import io.opentelemetry.proto.metrics.v1.Histogram;
import io.opentelemetry.proto.metrics.v1.HistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import io.opentelemetry.proto.metrics.v1.ResourceMetrics;
import io.opentelemetry.proto.metrics.v1.ScopeMetrics;
import io.opentelemetry.proto.metrics.v1.Sum;
import io.opentelemetry.proto.resource.v1.Resource;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.proto.trace.v1.Status;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * <b>qits-observability's provider states</b> (epic qits-546, ticket qits-1149): each fills the
 * in-memory buffer for one consumer situation and hands back its parameters.
 *
 * <p>Two callers. {@link GoldenMasterRecordingTest} runs a state before it records each operation
 * that names it, and {@link ConsumerPactVerificationTest}'s {@code @State} methods delegate here.
 *
 * <p><b>A state empties the buffer first</b>, so it assumes nothing about what ran before it.
 *
 * <p><b>Every time is fixed.</b> Record times and the ingest stamp are on {@link #T0}, and every
 * state fixes the query API's "now" at {@link #NOW}, five minutes later ({@link ContractClock}). So
 * a {@code sinceMinutes} window of five minutes or more, or a records search without {@code until},
 * finds the state's records. The one live value is the buffer's {@code startedAt}, which the
 * recording freezes.
 */
@ApplicationScoped
public class ProviderStates {

  public static final String TELEMETRY_FROM_ONE_SERVICE = "telemetry from one platform service";
  public static final String AN_EMPTY_TELEMETRY_BUFFER = "an empty telemetry buffer";

  /** The records search's state (qits-platform-access-cli, {@code qits observe query}). */
  public static final String TELEMETRY_RECORDS_OF_EVERY_KIND = "telemetry records of every kind";

  /** The merged log tail's state (qits-landing-app's Logs page, qits-2534). */
  public static final String TELEMETRY_FROM_TWO_SERVICES = "telemetry from two platform services";

  /**
   * Three stored error issues and one buffered ERROR log of the first (epic qits-2538): the state
   * of {@code listErrorIssues}, {@code getErrorIssue}, {@code dismissErrorIssue}, and of {@code
   * searchTelemetryLogs} by {@code fingerprint}.
   */
  public static final String ERROR_ISSUES = "stored error issues";

  /**
   * Metric history of every kept type (ticket qits-3215): the state of {@code
   * listTelemetryMetrics} with the new type, temporality and histogram fields, and of {@code
   * listTelemetryMetricSeries}.
   */
  public static final String METRIC_HISTORY = "metric history from one platform service";

  /**
   * One repository's metric rules (ticket qits-3215), evaluated: the state of {@code
   * listMetricRules} and {@code getMetricRule}. A CRIT latency rule with a graph, an OK count, an
   * INVALID one, and a second repository that deploys nothing.
   */
  public static final String METRIC_RULES = "metric rules of a deployed repository";

  static final String RULES_REPOSITORY_ID = "00000000-0000-4000-8000-0000000000a1";
  static final String RULES_PROJECT_ID = "00000000-0000-4000-8000-0000000000b1";
  static final String UNDEPLOYED_REPOSITORY_ID = "00000000-0000-4000-8000-0000000000a2";
  static final String RULES_VERSION = "2026.1231.120000";

  /** The histogram {@link #METRIC_HISTORY} holds three points of, for two routes. */
  static final String LATENCY_METRIC = "http.server.request.duration";

  /**
   * The first issue's id, written directly rather than computed, so qits-projects' own state can
   * name the same issue on a ticket.
   */
  static final String ISSUE_FINGERPRINT = "0123456789abcdef0123456789abcdef";

  /** The message-only issue: no exception, no location. */
  static final String MESSAGE_ONLY_FINGERPRINT = "fedcba9876543210fedcba9876543210";

  /** The dismissed issue, regressed once and dismissed again. */
  static final String DISMISSED_FINGERPRINT = "00112233445566778899aabbccddeeff";

  /** The second service of {@link #TELEMETRY_FROM_TWO_SERVICES}. */
  static final String OTHER_SERVICE = "qits-other";

  static final String OTHER_SOURCE = TelemetryStore.SERVICE_KEY_PREFIX + OTHER_SERVICE;

  /** 2026-01-01T00:00:00Z: the time every record in a state is dated from. */
  static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  /** 2026-01-01T00:05:00Z: "now" in every state. */
  static final Instant NOW = T0.plusSeconds(300);

  /** A one-hour window ending at {@link #NOW}: what {@code qits observe query --since 1h} sends. */
  static final Instant WINDOW_SINCE = NOW.minusSeconds(3600);

  static final String SERVICE = "qits-example";
  static final String SOURCE = TelemetryStore.SERVICE_KEY_PREFIX + SERVICE;

  /** The trace that failed: a server span in ERROR with an exception event, and a slow child. */
  static final String FAILED_TRACE_ID = "6a1f0c2b9d8e47f3a5b4c3d2e1f00a01";

  static final String FAILED_ROOT_SPAN_ID = "7b2e1d3c4f5a6b01";
  static final String SLOW_CHILD_SPAN_ID = "7b2e1d3c4f5a6b02";

  /** A second trace that went well, so the trace list has more than one row. */
  static final String OK_TRACE_ID = "6a1f0c2b9d8e47f3a5b4c3d2e1f00a02";

  static final String OK_SPAN_ID = "7b2e1d3c4f5a6b03";

  /** What a state hands back: its parameters, keys sorted. */
  public record Setup(Map<String, String> params) {}

  @Inject TelemetryStore store;
  @Inject TelemetryDecoder decoder;
  @Inject ContractClock clock;
  @Inject ErrorIssueStore issues;
  @Inject ErrorIssueTables issueTables;
  @Inject MetricRuleTables ruleTables;
  @Inject RuleReleases ruleReleases;
  @Inject MetricRuleRecorder ruleRecorder;
  @Inject MetricRuleEvaluation ruleEvaluation;

  private final Map<String, Supplier<Setup>> states = new LinkedHashMap<>();

  public ProviderStates() {
    states.put(TELEMETRY_FROM_ONE_SERVICE, this::telemetryFromOneService);
    states.put(AN_EMPTY_TELEMETRY_BUFFER, this::anEmptyTelemetryBuffer);
    states.put(TELEMETRY_RECORDS_OF_EVERY_KIND, this::telemetryRecordsOfEveryKind);
    states.put(TELEMETRY_FROM_TWO_SERVICES, this::telemetryFromTwoServices);
    states.put(ERROR_ISSUES, this::storedErrorIssues);
    states.put(METRIC_HISTORY, this::metricHistory);
    states.put(METRIC_RULES, this::metricRules);
  }

  /** Every state name this provider answers for. */
  public Set<String> names() {
    return Collections.unmodifiableSet(states.keySet());
  }

  /** Runs the named state; an unknown name is a programming error, not an empty state. */
  public Setup setUp(String state) {
    Supplier<Setup> setup = states.get(state);
    if (setup == null) {
      throw new IllegalArgumentException(
          "No provider state '" + state + "' — this provider answers for " + states.keySet());
    }
    return setup.get();
  }

  /** {@link #setUp} for a pact {@code @State} method, which returns only the params. */
  public Map<String, String> params(String state) {
    return setUp(state).params();
  }

  /** The state's slug: lower-cased, every run of non-alphanumerics replaced by {@code -}. */
  public static String slug(String state) {
    return state.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
  }

  // --- the states ------------------------------------------------------------------------------

  /**
   * The {@code Authorization} value an exporter that carries a credential sends: the runner
   * toolkit's {@code Telemetry} posts its OTLP batches under the runner's bearer. Ingest is
   * {@code @PermitAll}, so the value only has to be one the service accepts; under {@code %test}
   * there is no token check, and in production the bearer the toolkit sends is a real one.
   */
  static final String CONTRACT_AUTHORIZATION = "Bearer qits_tok_contract-telemetry";

  /**
   * Nothing buffered. {@code authorization} is the bearer an exporter that carries one sends to
   * the OTLP receiver ({@code exportLogs}); the query operations ignore it. {@code source} and
   * {@code traceId} are {@value #SOURCE} and {@value #FAILED_TRACE_ID} — the trace and source a
   * buffered service would have held, {@link #telemetryFromOneService()}'s values, now absent —
   * so a trace lookup against this state is an unknown or evicted trace, not a made-up one.
   */
  private Setup anEmptyTelemetryBuffer() {
    store.clear();
    clock.fixAt(NOW);
    Map<String, String> params = new TreeMap<>();
    params.put("authorization", CONTRACT_AUTHORIZATION);
    params.put("source", SOURCE);
    params.put("traceId", FAILED_TRACE_ID);
    return new Setup(Collections.unmodifiableMap(params));
  }

  /**
   * One platform service, {@value #SERVICE}, exported what a deployed Quarkus service exports: its
   * resource names the service, the release and the environment, and carries no qits.* pair, so the
   * telemetry lands in the service bucket {@value #SOURCE}.
   *
   * <ul>
   *   <li>Trace {@value #FAILED_TRACE_ID}: a server span {@code GET /invoices} in ERROR with an
   *       {@code exception} event (750 ms), and inside it a 600 ms {@code SELECT invoices} span —
   *       a slow span at the default 500 ms threshold.
   *   <li>Trace {@value #OK_TRACE_ID}: a 5 ms {@code GET /health} that went well.
   *   <li>Two logs in the failed trace: an INFO and an ERROR carrying the exception attributes.
   *   <li>Two metric series: the gauge {@code jvm.memory.used} and the counter {@code
   *       http.server.requests}.
   * </ul>
   */
  private Setup telemetryFromOneService() {
    store.clear();
    clock.fixAt(NOW);
    long received = T0.toEpochMilli() + 2_000L;
    long t0 = T0.toEpochMilli() * 1_000_000L;
    Resource resource =
        Resource.newBuilder()
            .addAttributes(attribute("service.name", SERVICE))
            .addAttributes(attribute("service.version", "2026.1231.120000"))
            .addAttributes(attribute("deployment.environment.name", "dev"))
            .build();

    Span root =
        spanBuilder(FAILED_TRACE_ID, FAILED_ROOT_SPAN_ID, "GET /invoices", t0, t0 + 750_000_000L)
            .addAttributes(attribute("http.route", "/invoices"))
            .setStatus(
                Status.newBuilder()
                    .setCode(Status.StatusCode.STATUS_CODE_ERROR)
                    .setMessage("invoice store unreachable"))
            .addEvents(
                Span.Event.newBuilder()
                    .setName("exception")
                    .setTimeUnixNano(t0 + 700_000_000L)
                    .addAttributes(attribute("exception.type", "java.lang.IllegalStateException"))
                    .addAttributes(attribute("exception.message", "invoice store unreachable"))
                    .addAttributes(
                        attribute(
                            "exception.stacktrace",
                            "java.lang.IllegalStateException: invoice store unreachable\n"
                                + "\tat eu.example.InvoiceResource.list(InvoiceResource.java:42)\n")))
            .build();
    Span slowChild =
        spanBuilder(
                FAILED_TRACE_ID,
                SLOW_CHILD_SPAN_ID,
                "SELECT invoices",
                t0 + 50_000_000L,
                t0 + 650_000_000L)
            .setParentSpanId(ByteString.copyFrom(HexFormat.of().parseHex(FAILED_ROOT_SPAN_ID)))
            .setKind(Span.SpanKind.SPAN_KIND_CLIENT)
            .build();
    Span ok =
        spanBuilder(OK_TRACE_ID, OK_SPAN_ID, "GET /health", t0 + 1_000_000_000L, t0 + 1_005_000_000L)
            .addAttributes(attribute("http.route", "/health"))
            .build();
    store.addSpans(decoder.decodeSpans(traceRequest(resource, root, slowChild, ok), received));

    LogRecord info =
        log(t0 + 10_000_000L, SeverityNumber.SEVERITY_NUMBER_INFO, "INFO", "listing invoices")
            .build();
    LogRecord error =
        log(
                t0 + 700_000_000L,
                SeverityNumber.SEVERITY_NUMBER_ERROR,
                "ERROR",
                "invoice store unreachable")
            .addAttributes(attribute("exception.type", "java.lang.IllegalStateException"))
            .addAttributes(attribute("exception.message", "invoice store unreachable"))
            .build();
    store.addLogs(
        decoder.decodeLogs(
            ExportLogsServiceRequest.newBuilder()
                .addResourceLogs(
                    ResourceLogs.newBuilder()
                        .setResource(resource)
                        .addScopeLogs(
                            ScopeLogs.newBuilder()
                                .setScope(
                                    InstrumentationScope.newBuilder()
                                        .setName("io.quarkus.opentelemetry"))
                                .addLogRecords(info)
                                .addLogRecords(error)))
                .build(),
            received));

    Metric gauge =
        Metric.newBuilder()
            .setName("jvm.memory.used")
            .setUnit("By")
            .setGauge(
                Gauge.newBuilder()
                    .addDataPoints(
                        NumberDataPoint.newBuilder()
                            .setTimeUnixNano(t0 + 1_000_000_000L)
                            .setAsDouble(150_000_000d)
                            .addAttributes(attribute("pool", "heap"))))
            .build();
    Metric counter =
        Metric.newBuilder()
            .setName("http.server.requests")
            .setSum(
                Sum.newBuilder()
                    .setIsMonotonic(true)
                    .addDataPoints(
                        NumberDataPoint.newBuilder()
                            .setTimeUnixNano(t0 + 1_000_000_000L)
                            .setAsInt(3)))
            .build();
    store.addMetrics(
        decoder.decodeMetrics(
            ExportMetricsServiceRequest.newBuilder()
                .addResourceMetrics(
                    ResourceMetrics.newBuilder()
                        .setResource(resource)
                        .addScopeMetrics(
                            ScopeMetrics.newBuilder().addMetrics(gauge).addMetrics(counter)))
                .build(),
            received));

    Map<String, String> params = new TreeMap<>();
    params.put("source", SOURCE);
    params.put("service", SERVICE);
    params.put("traceId", FAILED_TRACE_ID);
    return new Setup(Collections.unmodifiableMap(params));
  }

  /**
   * The buffer of {@link #TELEMETRY_FROM_ONE_SERVICE} — logs, spans and metric points — seen by a
   * records search over a time window. Params add {@code now} (the fixed "now") and {@code since}
   * / {@code until}, the one-hour window ending there that {@code qits observe query --since 1h}
   * sends; every record lies inside it.
   */
  private Setup telemetryRecordsOfEveryKind() {
    Map<String, String> params = new TreeMap<>(telemetryFromOneService().params());
    params.put("now", NOW.toString());
    params.put("since", WINDOW_SINCE.toString());
    params.put("until", NOW.toString());
    return new Setup(Collections.unmodifiableMap(params));
  }

  /**
   * {@link #TELEMETRY_FROM_ONE_SERVICE}'s buffer plus a second platform service, {@value
   * #OTHER_SERVICE}, which logged one WARN between that service's two lines and carries no trace.
   * So the merged tail interleaves two sources by record time. Params add {@code otherService} and
   * {@code otherSource}.
   */
  private Setup telemetryFromTwoServices() {
    Map<String, String> params = new TreeMap<>(telemetryFromOneService().params());
    long received = T0.toEpochMilli() + 2_000L;
    long t0 = T0.toEpochMilli() * 1_000_000L;
    Resource resource =
        Resource.newBuilder()
            .addAttributes(attribute("service.name", OTHER_SERVICE))
            .addAttributes(attribute("service.version", "2026.1231.110000"))
            .addAttributes(attribute("deployment.environment.name", "dev"))
            .build();
    LogRecord warn =
        LogRecord.newBuilder()
            .setTimeUnixNano(t0 + 300_000_000L)
            .setObservedTimeUnixNano(t0 + 300_000_000L)
            .setSeverityNumber(SeverityNumber.SEVERITY_NUMBER_WARN)
            .setSeverityText("WARN")
            .setBody(AnyValue.newBuilder().setStringValue("cache miss rate high"))
            .build();
    store.addLogs(
        decoder.decodeLogs(
            ExportLogsServiceRequest.newBuilder()
                .addResourceLogs(
                    ResourceLogs.newBuilder()
                        .setResource(resource)
                        .addScopeLogs(
                            ScopeLogs.newBuilder()
                                .setScope(
                                    InstrumentationScope.newBuilder()
                                        .setName("io.quarkus.opentelemetry"))
                                .addLogRecords(warn)))
                .build(),
            received));
    params.put("otherService", OTHER_SERVICE);
    params.put("otherSource", OTHER_SOURCE);
    return new Setup(Collections.unmodifiableMap(params));
  }

  /**
   * {@value #SERVICE}'s metrics, three exports ten seconds apart, so every series has history:
   *
   * <ul>
   *   <li>{@value #LATENCY_METRIC}, a cumulative explicit histogram (bounds 0.1, 0.5, 1 s), one
   *       series per {@code http.route}: {@code /invoices} at every export, {@code /health} at the
   *       first only.
   *   <li>{@code rpc.client.duration}, a delta exponential histogram, at every export.
   *   <li>{@code db.pool.connections.used}, a cumulative non-monotonic Sum (an UpDownCounter).
   *   <li>{@code http.server.requests}, a cumulative monotonic Sum (a counter).
   *   <li>{@code jvm.memory.used}, a gauge.
   * </ul>
   *
   * <p>Params: {@code source}, {@code service} and {@code name} ({@value #LATENCY_METRIC}).
   */
  private Setup metricHistory() {
    store.clear();
    clock.fixAt(NOW);
    Resource resource =
        Resource.newBuilder()
            .addAttributes(attribute("service.name", SERVICE))
            .addAttributes(attribute("service.version", "2026.1231.120000"))
            .addAttributes(attribute("deployment.environment.name", "dev"))
            .build();
    for (int i = 0; i < 3; i++) {
      long received = T0.toEpochMilli() + 10_000L * (i + 1);
      long at = received * 1_000_000L;
      ScopeMetrics.Builder scope =
          ScopeMetrics.newBuilder()
              .setScope(InstrumentationScope.newBuilder().setName("io.quarkus.opentelemetry"))
              .addMetrics(latency(at, "/invoices", 4L * (i + 1), 2L * (i + 1), i, i == 2 ? 1 : 0));
      if (i == 0) {
        scope.addMetrics(latency(at, "/health", 3, 0, 0, 0));
      }
      scope
          .addMetrics(
              Metric.newBuilder()
                  .setName("rpc.client.duration")
                  .setUnit("ms")
                  .setExponentialHistogram(
                      ExponentialHistogram.newBuilder()
                          .setAggregationTemporality(
                              AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA)
                          .addDataPoints(
                              ExponentialHistogramDataPoint.newBuilder()
                                  .setTimeUnixNano(at)
                                  .setScale(2)
                                  .setZeroCount(0)
                                  .setCount(3 + i)
                                  .setSum(30.0 + 10 * i)
                                  .setMin(4.0)
                                  .setMax(16.0)
                                  .setPositive(
                                      ExponentialHistogramDataPoint.Buckets.newBuilder()
                                          .setOffset(8)
                                          .addBucketCounts(1)
                                          .addBucketCounts(1 + i)
                                          .addBucketCounts(1)))))
          .addMetrics(
              Metric.newBuilder()
                  .setName("db.pool.connections.used")
                  .setUnit("{connection}")
                  .setSum(
                      Sum.newBuilder()
                          .setIsMonotonic(false)
                          .setAggregationTemporality(
                              AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE)
                          .addDataPoints(
                              NumberDataPoint.newBuilder().setTimeUnixNano(at).setAsInt(5 - i))))
          .addMetrics(
              Metric.newBuilder()
                  .setName("http.server.requests")
                  .setSum(
                      Sum.newBuilder()
                          .setIsMonotonic(true)
                          .setAggregationTemporality(
                              AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE)
                          .addDataPoints(
                              NumberDataPoint.newBuilder()
                                  .setTimeUnixNano(at)
                                  .setAsInt(10L * (i + 1)))))
          .addMetrics(
              Metric.newBuilder()
                  .setName("jvm.memory.used")
                  .setUnit("By")
                  .setGauge(
                      Gauge.newBuilder()
                          .addDataPoints(
                              NumberDataPoint.newBuilder()
                                  .setTimeUnixNano(at)
                                  .setAsDouble(150_000_000d + 1_000_000d * i)
                                  .addAttributes(attribute("pool", "heap")))));
      store.addMetrics(
          decoder.decodeMetrics(
              ExportMetricsServiceRequest.newBuilder()
                  .addResourceMetrics(
                      ResourceMetrics.newBuilder().setResource(resource).addScopeMetrics(scope))
                  .build(),
              received));
    }
    Map<String, String> params = new TreeMap<>();
    params.put("source", SOURCE);
    params.put("service", SERVICE);
    params.put("name", LATENCY_METRIC);
    return new Setup(Collections.unmodifiableMap(params));
  }

  /**
   * {@value #SERVICE}'s latency, three cumulative exports ten seconds apart, and two repositories'
   * rules read from a release (through a stand-in for the git host, as the release listener would)
   * and evaluated once at {@link #NOW}:
   *
   * <ul>
   *   <li>{@value #RULES_REPOSITORY_ID} deploys {@value #SERVICE}: {@code latency-p95} on {@code
   *       /invoices} (CRIT, with history), {@code requests} (the count, OK) and {@code broken}
   *       (an unknown aggregation, INVALID).
   *   <li>{@value #UNDEPLOYED_REPOSITORY_ID} releases no deployments file: its one rule is NO_DATA,
   *       "repository deploys nothing".
   * </ul>
   *
   * <p>Params: {@code repositoryId}, {@code ruleId} ({@code latency-p95}) and {@code project}.
   */
  private Setup metricRules() {
    store.clear();
    ruleRecorder.flush();
    ruleTables.clear();
    clock.fixAt(NOW);
    Resource resource =
        Resource.newBuilder()
            .addAttributes(attribute("service.name", SERVICE))
            .addAttributes(attribute("service.version", RULES_VERSION))
            .build();
    for (int i = 0; i < 3; i++) {
      long received = T0.toEpochMilli() + 10_000L * (i + 1);
      store.addMetrics(
          decoder.decodeMetrics(
              ExportMetricsServiceRequest.newBuilder()
                  .addResourceMetrics(
                      ResourceMetrics.newBuilder()
                          .setResource(resource)
                          .addScopeMetrics(
                              ScopeMetrics.newBuilder()
                                  .addMetrics(
                                      latency(
                                          received * 1_000_000L,
                                          "/invoices",
                                          4L * (i + 1),
                                          2L * (i + 1),
                                          2L * i,
                                          i))))
                  .build(),
              received));
    }
    String file =
        """
        rules:
          - id: latency-p95
            description: invoices p95 latency
            metric: http.server.request.duration
            where: { http.route: /invoices }
            aggregation: p95
            window: 5m
            warn: 0.5
            crit: 1.0
          - id: requests
            description: invoices requests
            metric: http.server.request.duration
            aggregation: count
            window: 5m
            warn: 1000
          - id: broken
            description: a typo
            metric: http.server.request.duration
            aggregation: p42
            window: 5m
            crit: 1
        """;
    ruleReleases.handle(
        new RuleReleases.Release(
            RULES_REPOSITORY_ID,
            RULES_PROJECT_ID,
            SERVICE + "-service",
            RULES_VERSION,
            "docker",
            "qits/" + SERVICE),
        new FakeRuleSource()
            .deployments(RULES_VERSION, "memory: 256m\n")
            .rules(RULES_VERSION, file));
    ruleReleases.handle(
        new RuleReleases.Release(
            UNDEPLOYED_REPOSITORY_ID,
            RULES_PROJECT_ID,
            SERVICE + "-golib",
            RULES_VERSION,
            "go",
            "example.com/" + SERVICE),
        new FakeRuleSource()
            .rules(
                RULES_VERSION,
                """
                rules:
                  - id: heap
                    description: heap in use
                    metric: jvm.memory.used
                    aggregation: max
                    window: 10m
                    crit: 500000000
                """));
    ruleEvaluation.evaluate();
    Map<String, String> params = new TreeMap<>();
    params.put("repositoryId", RULES_REPOSITORY_ID);
    params.put("ruleId", "latency-p95");
    params.put("project", RULES_PROJECT_ID);
    return new Setup(Collections.unmodifiableMap(params));
  }

  /** One cumulative {@value #LATENCY_METRIC} point for {@code route}; sum 0.25 s each. */
  private static Metric latency(long at, String route, long... bucketCounts) {
    HistogramDataPoint.Builder point =
        HistogramDataPoint.newBuilder()
            .setTimeUnixNano(at)
            .addAttributes(attribute("http.route", route))
            .addExplicitBounds(0.1)
            .addExplicitBounds(0.5)
            .addExplicitBounds(1.0)
            .setMin(0.02)
            .setMax(1.5);
    long count = 0;
    for (long bucket : bucketCounts) {
      point.addBucketCounts(bucket);
      count += bucket;
    }
    point.setCount(count).setSum(0.25 * count);
    return Metric.newBuilder()
        .setName(LATENCY_METRIC)
        .setUnit("s")
        .setHistogram(
            Histogram.newBuilder()
                .setAggregationTemporality(
                    AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE)
                .addDataPoints(point))
        .build();
  }

  /**
   * Three issues, written through the store as a flush writes them, and one buffered ERROR log.
   *
   * <ul>
   *   <li>{@value #ISSUE_FINGERPRINT}: OPEN, {@value #SERVICE}'s {@code IllegalStateException} at
   *       {@code eu.example.InvoiceResource.list}, three occurrences over two hours (two hourly
   *       rows), first seen in {@code 2026.1230.090000}, last in {@code 2026.1231.120000}, last
   *       trace {@value #FAILED_TRACE_ID}.
   *   <li>{@value #MESSAGE_ONLY_FINGERPRINT}: OPEN, {@value #SERVICE}, no exception and no location —
   *       the normalised message is all it has.
   *   <li>{@value #DISMISSED_FINGERPRINT}: DISMISSED by {@code operator}, after it regressed once.
   * </ul>
   *
   * <p>The buffer holds one ERROR log of {@value #SERVICE} stamped with the first issue's
   * fingerprint, in trace {@value #FAILED_TRACE_ID}. Params: {@code fingerprint}, {@code
   * dismissedFingerprint}, {@code service}, {@code traceId}.
   */
  private Setup storedErrorIssues() {
    store.clear();
    issueTables.clear();
    clock.fixAt(NOW);
    Instant hourBefore = T0.minusSeconds(3600);
    issues.apply(
        List.of(
            new ErrorIssueDelta(
                ISSUE_FINGERPRINT,
                SERVICE,
                "java.lang.IllegalStateException",
                "eu.example.InvoiceResource.list",
                "invoice store unreachable",
                "invoice store unreachable",
                "java.lang.IllegalStateException: invoice store unreachable\n"
                    + "\tat eu.example.InvoiceResource.list(InvoiceResource.java:42)\n",
                FAILED_TRACE_ID,
                hourBefore.plusSeconds(600),
                T0.plusMillis(700),
                "2026.1230.090000",
                "2026.1231.120000",
                3,
                new TreeMap<>(Map.of(hourBefore, 2L, T0, 1L))),
            new ErrorIssueDelta(
                MESSAGE_ONLY_FINGERPRINT,
                SERVICE,
                null,
                null,
                "nightly export finished with <n> failures",
                "nightly export finished with 3 failures",
                null,
                null,
                T0.plusSeconds(30),
                T0.plusSeconds(30),
                "2026.1231.120000",
                "2026.1231.120000",
                1,
                new TreeMap<>(Map.of(T0, 1L))),
            dismissedDelta(hourBefore.plusSeconds(60))),
        T0);
    issues.dismiss(DISMISSED_FINGERPRINT, "operator", T0.plusSeconds(60));
    issues.apply(List.of(dismissedDelta(T0.plusSeconds(120))), T0.plusSeconds(180));
    issues.dismiss(DISMISSED_FINGERPRINT, "operator", T0.plusSeconds(240));

    long received = T0.toEpochMilli() + 2_000L;
    long t0 = T0.toEpochMilli() * 1_000_000L;
    Resource resource =
        Resource.newBuilder()
            .addAttributes(attribute("service.name", SERVICE))
            .addAttributes(attribute("service.version", "2026.1231.120000"))
            .build();
    LogRecord error =
        log(
                t0 + 700_000_000L,
                SeverityNumber.SEVERITY_NUMBER_ERROR,
                "ERROR",
                "invoice store unreachable")
            .addAttributes(attribute("exception.type", "java.lang.IllegalStateException"))
            .addAttributes(attribute(ErrorFingerprinter.FINGERPRINT_ATTRIBUTE, ISSUE_FINGERPRINT))
            .build();
    store.addLogs(
        decoder.decodeLogs(
            ExportLogsServiceRequest.newBuilder()
                .addResourceLogs(
                    ResourceLogs.newBuilder()
                        .setResource(resource)
                        .addScopeLogs(
                            ScopeLogs.newBuilder()
                                .setScope(
                                    InstrumentationScope.newBuilder()
                                        .setName("io.quarkus.opentelemetry"))
                                .addLogRecords(error)))
                .build(),
            received));

    Map<String, String> params = new TreeMap<>();
    params.put("fingerprint", ISSUE_FINGERPRINT);
    params.put("dismissedFingerprint", DISMISSED_FINGERPRINT);
    params.put("service", SERVICE);
    params.put("traceId", FAILED_TRACE_ID);
    return new Setup(Collections.unmodifiableMap(params));
  }

  /** One occurrence of the issue that ends up dismissed, at {@code at}. */
  private static ErrorIssueDelta dismissedDelta(Instant at) {
    return new ErrorIssueDelta(
        DISMISSED_FINGERPRINT,
        SERVICE,
        "java.util.concurrent.TimeoutException",
        "eu.example.ReportJob.run",
        "report timed out",
        "report timed out",
        null,
        null,
        at,
        at,
        "2026.1231.120000",
        "2026.1231.120000",
        1,
        new TreeMap<>(Map.of(ErrorIssues.hourOf(at), 1L)));
  }

  private static LogRecord.Builder log(
      long epochNanos, SeverityNumber severity, String severityText, String body) {
    return LogRecord.newBuilder()
        .setTimeUnixNano(epochNanos)
        .setObservedTimeUnixNano(epochNanos)
        .setSeverityNumber(severity)
        .setSeverityText(severityText)
        .setBody(AnyValue.newBuilder().setStringValue(body))
        .setTraceId(ByteString.copyFrom(HexFormat.of().parseHex(FAILED_TRACE_ID)))
        .setSpanId(ByteString.copyFrom(HexFormat.of().parseHex(FAILED_ROOT_SPAN_ID)));
  }
}
