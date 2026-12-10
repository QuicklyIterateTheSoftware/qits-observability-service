package eu.wohlben.qits.telemetry.control;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.telemetry.TelemetryFixtures;
import eu.wohlben.qits.telemetry.bus.RuleReleaseSubscriber;
import eu.wohlben.qits.telemetry.rules.MetricRule;
import eu.wohlben.qits.telemetry.rules.MetricRules;
import eu.wohlben.qits.telemetry.rules.RuleState;
import eu.wohlben.qits.telemetry.rules.RuleTransition;
import eu.wohlben.qits.telemetry.rules.persistence.MetricRuleStore;
import eu.wohlben.qits.telemetry.testdb.MetricRuleTables;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The metric rules end to end against the suite's postgres (ticket qits-3215): a release loads a
 * repository's rules, a duplicate and an older version change nothing, a newer one replaces the set
 * (and its removals are reported), the recorder keeps only the series a rule reads, a new rule is
 * seeded from the buffer, the evaluation judges it, and the purge drops what no rule reads.
 */
@QuarkusTest
class MetricRulesFlowTest {

  static final String REPO = "00000000-0000-4000-8000-0000000000aa";
  static final String PROJECT = "00000000-0000-4000-8000-0000000000bb";
  static final String REPO_NAME = "qits-ruled-service";
  static final String APPLICATION = "qits-ruled";
  static final String V1 = "2026.1210.93919";
  static final String V2 = "2026.1210.140655";

  static final String RULES_V1 =
      """
      rules:
        - id: api-latency-p95
          description: API p95 latency
          metric: http.server.request.duration
          where: { http.route: /invoices }
          aggregation: p95
          window: 5m
          warn: 0.2
          crit: 0.4
        - id: broken
          metric: http.server.request.duration
          aggregation: rate
          window: 5m
          crit: lots
      """;

  static final String RULES_V2 =
      """
      rules:
        - id: api-latency-p95
          description: API p95 latency
          metric: http.server.request.duration
          where: { http.route: /invoices }
          aggregation: p95
          window: 5m
          warn: 0.2
          crit: 0.4
      """;

  @Inject RuleReleases releases;
  @Inject MetricRuleStore store;
  @Inject MetricRuleTables tables;
  @Inject MetricRuleRecorder recorder;
  @Inject MetricRuleEvaluation evaluation;
  @Inject MetricRulePurge purge;
  @Inject TelemetryStore buffer;
  @Inject RuleReleaseSubscriber subscriber;

  @BeforeEach
  void reset() {
    recorder.flush();
    tables.clear();
    buffer.clear();
    recorder.refreshInterests();
  }

  static RuleReleases.Release release(String version, String type, String packageName) {
    return new RuleReleases.Release(REPO, PROJECT, REPO_NAME, version, type, packageName);
  }

  static FakeRuleSource source() {
    return new FakeRuleSource()
        .deployments(V1, "memory: 256m\n")
        .rules(V1, RULES_V1)
        .deployments(V2, "memory: 256m\n")
        .rules(V2, RULES_V2);
  }

  @Test
  void aReleaseLoadsItsRulesAndAnInvalidOneDoesNotCostTheOther() {
    FakeRuleSource source = source();
    RuleReleases.Result result = releases.handle(release(V1, "maven", "x"), source);
    assertEquals(RuleReleases.Outcome.LOADED, result.outcome());
    assertEquals(2, result.transitions().size());
    assertTrue(
        result.transitions().stream()
            .allMatch(t -> t.cause() == RuleTransition.Cause.APPEARED && t.from() == null));

    Map<String, MetricRule> rules = byId();
    MetricRule latency = rules.get("api-latency-p95");
    assertEquals(APPLICATION, latency.application(), "the role suffix is stripped");
    assertEquals(RuleState.NO_DATA, latency.state());
    assertEquals(MetricRules.NOT_EVALUATED, latency.note());
    assertEquals("sha-" + V1, latency.commitSha());
    assertEquals(V1, latency.version());
    MetricRule broken = rules.get("broken");
    assertEquals(RuleState.INVALID, broken.state());
    assertTrue(broken.error().contains("crit must be a number"), broken.error());
    assertEquals(2, tables.count("metric_rule_transition"));
  }

  @Test
  void aDuplicateAndAnOlderVersionReadNothing() {
    FakeRuleSource source = source();
    releases.handle(release(V2, "maven", "x"), source);
    int reads = source.reads.size();
    assertEquals(
        RuleReleases.Outcome.DUPLICATE,
        releases.handle(release(V2, "npm", "@qits/x"), source).outcome());
    assertEquals(
        RuleReleases.Outcome.OLDER, releases.handle(release(V1, "maven", "x"), source).outcome());
    assertEquals(reads, source.reads.size(), "neither went to the git host");
  }

  @Test
  void theDockerReleaseOfTheSameVersionNamesTheApplication() {
    FakeRuleSource source = source();
    releases.handle(release(V1, "maven", "x"), source);
    RuleReleases.Result renamed =
        releases.handle(release(V1, "docker", "qits/qits-ruled-app"), source);
    assertEquals(RuleReleases.Outcome.RENAMED, renamed.outcome());
    assertEquals("qits-ruled-app", byId().get("api-latency-p95").application());
  }

  @Test
  void aDeclaredApplicationWins() {
    FakeRuleSource source = source().deployments(V1, "application: qits-elsewhere\n");
    releases.handle(release(V1, "docker", "qits/qits-ruled"), source);
    assertEquals("qits-elsewhere", byId().get("api-latency-p95").application());
    assertEquals(
        RuleReleases.Outcome.DUPLICATE,
        releases.handle(release(V1, "docker", "qits/qits-ruled"), source).outcome());
  }

  @Test
  void aRepositoryThatDeploysNothingListsItsRulesAsNoData() {
    FakeRuleSource source = new FakeRuleSource().rules(V1, RULES_V2);
    releases.handle(release(V1, "maven", "x"), source);
    MetricRule rule = byId().get("api-latency-p95");
    assertNull(rule.application());
    assertEquals(RuleState.NO_DATA, rule.state());
    assertEquals(MetricRules.DEPLOYS_NOTHING, rule.note());
    evaluation.evaluate();
    assertEquals(MetricRules.DEPLOYS_NOTHING, byId().get("api-latency-p95").note());
  }

  @Test
  void aNewerVersionReplacesTheSetAndReportsTheRemoval() {
    FakeRuleSource source = source();
    releases.handle(release(V1, "maven", "x"), source);
    RuleReleases.Result result = releases.handle(release(V2, "maven", "x"), source);
    assertEquals(RuleReleases.Outcome.LOADED, result.outcome());
    assertEquals(1, result.transitions().size());
    RuleTransition removal = result.transitions().getFirst();
    assertEquals(RuleTransition.Cause.REMOVED, removal.cause());
    assertEquals("broken", removal.ruleId());
    assertEquals(RuleState.INVALID, removal.from());
    assertNull(removal.to());
    assertEquals(V2, removal.version());
    assertEquals(List.of("api-latency-p95"), List.copyOf(byId().keySet()));
    assertEquals(V2, byId().get("api-latency-p95").version());
  }

  @Test
  void incompleteReleasesAndUnreadableFilesChangeNothing() {
    assertEquals(
        RuleReleases.Outcome.INCOMPLETE,
        releases
            .handle(new RuleReleases.Release(REPO, null, null, V1, "maven", "x"), source())
            .outcome());
    FakeRuleSource failing = source();
    failing.failure = new RuleDeclarationSource.ReadFailure("git host down", true);
    assertThrows(
        RuleDeclarationSource.ReadFailure.class,
        () -> releases.handle(release(V1, "maven", "x"), failing));
    assertTrue(store.rules().isEmpty());
  }

  @Test
  void theSubscriberReadsTheBusPayloadAndWithoutASourceLoadsNothing() {
    // %test runs with the git-host port absent: the event settles and nothing is loaded.
    subscriber.onFrame(
        new EventFrame(
            "00000000-0000-4000-8000-0000000000cc",
            "SoftwareRelease",
            Instant.now(),
            "{\"repoId\":\"" + REPO + "\",\"projectId\":\"" + PROJECT + "\",\"repoName\":\""
                + REPO_NAME + "\",\"version\":\"" + V1
                + "\",\"packageType\":\"docker\",\"packageName\":\"qits/qits-ruled\","
                + "\"priority\":\"normal\"}",
            null,
            null,
            "dev"));
    assertTrue(store.rules().isEmpty());
    assertEquals(
        RuleReleases.Outcome.UNAVAILABLE,
        releases.handle(release(V1, "docker", "qits/qits-ruled")).outcome());
  }

  @Test
  void aNewRuleIsSeededFromTheBufferRecordsOnlyItsSeriesAndIsJudged() {
    long now = System.currentTimeMillis();
    // Two exports before the rule exists: /invoices and /health.
    ingest(now - 120_000, 10, 0, 0, 0);
    ingest(now - 60_000, 20, 0, 5, 0);
    releases.handle(release(V1, "maven", "x"), source());
    assertEquals(2L, store.pointCounts().get("_service/" + APPLICATION), "seeded: /invoices only");

    List<RuleTransition> transitions = evaluation.evaluate();
    MetricRule judged = byId().get("api-latency-p95");
    // the window added 10 + 5 observations; p95 falls in (0.5, 1.0]
    assertEquals(RuleState.CRIT, judged.state(), judged.note());
    assertNotNull(judged.lastValue());
    assertTrue(judged.warmingUp(), "the data reaches back two minutes of five");
    assertTrue(
        transitions.stream()
            .anyMatch(
                t -> t.ruleId().equals("api-latency-p95")
                    && t.from() == RuleState.NO_DATA
                    && t.to() == RuleState.CRIT));

    // A later export is recorded through ingest; /health is not.
    ingest(now - 1_000, 120, 0, 5, 0);
    assertEquals(1, recorder.pendingPoints());
    recorder.flush();
    assertEquals(3L, store.pointCounts().get("_service/" + APPLICATION));
    // Mostly fast now: 100 more under 0.1
    evaluation.evaluate();
    assertEquals(RuleState.OK, byId().get("api-latency-p95").state());
    assertEquals(3, store.transitions(REPO, "api-latency-p95", 50).size());

    // The rule removed: its series no longer read, so the purge drops them.
    releases.handle(
        release(V2, "maven", "x"), new FakeRuleSource().deployments(V2, "memory: 1m\n"));
    assertTrue(byId().isEmpty());
    purge.purge();
    assertNull(store.pointCounts().get("_service/" + APPLICATION));
  }

  /** One export of {@code qits-ruled}: /invoices with these buckets, /health with one fast. */
  private static void ingest(long atMillis, long... invoices) {
    byte[] body =
        TelemetryFixtures.metricsRequest(
                APPLICATION,
                null,
                null,
                TelemetryFixtures.latencyHistogram("/invoices", atMillis * 1_000_000L, invoices),
                TelemetryFixtures.latencyHistogram("/health", atMillis * 1_000_000L, 1, 0, 0, 0))
            .toByteArray();
    given()
        .contentType("application/x-protobuf")
        .body(body)
        .when()
        .post("/observability/api/otel/v1/metrics")
        .then()
        .statusCode(200);
  }

  private Map<String, MetricRule> byId() {
    return store.list(null, REPO, null).stream()
        .collect(
            Collectors.toMap(
                MetricRule::ruleId, r -> r, (a, b) -> a, java.util.LinkedHashMap::new));
  }
}
