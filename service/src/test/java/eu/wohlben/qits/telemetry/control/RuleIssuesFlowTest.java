package eu.wohlben.qits.telemetry.control;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.telemetry.TelemetryFixtures;
import eu.wohlben.qits.telemetry.rules.MetricRule;
import eu.wohlben.qits.telemetry.rules.RuleState;
import eu.wohlben.qits.telemetry.rules.persistence.MetricRuleStore;
import eu.wohlben.qits.telemetry.testdb.MetricRuleTables;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A CRIT rule's issue end to end against the suite's postgres (ticket qits-3215): the evaluation
 * makes the rule CRIT, a pass files one issue and stores it on the row, a second pass files none, the
 * rule going OK has it commented and resolved and the row cleared, and a removal resolves the issue
 * a CRIT rule still held. The desk is the suite's fake ({@link SuiteRuleIssueDesk}).
 */
@QuarkusTest
class RuleIssuesFlowTest {

  static final String REPO = "00000000-0000-4000-8000-0000000000a1";
  static final String PROJECT = "00000000-0000-4000-8000-0000000000b1";
  static final String REPO_NAME = "qits-ruled-service";
  static final String APPLICATION = "qits-ruled";
  static final String V1 = MetricRulesFlowTest.V1;
  static final String V2 = MetricRulesFlowTest.V2;

  @Inject RuleReleases releases;
  @Inject MetricRuleStore store;
  @Inject MetricRuleTables tables;
  @Inject MetricRuleRecorder recorder;
  @Inject MetricRuleEvaluation evaluation;
  @Inject TelemetryStore buffer;
  @Inject RuleIssueReconciler reconciler;
  @Inject SuiteRuleIssueDesk desk;

  @BeforeEach
  void reset() {
    recorder.flush();
    tables.clear();
    buffer.clear();
    recorder.refreshInterests();
    desk.reset();
  }

  @Test
  void aCritRuleIsFiledOnceAndResolvedWhenItRecovers() {
    long now = System.currentTimeMillis();
    ingest(now - 120_000, 10, 0, 0, 0);
    ingest(now - 60_000, 20, 0, 5, 0);
    releases.handle(release(V1), source());
    evaluation.evaluate();
    assertEquals(RuleState.CRIT, rule().state());

    RuleIssues.Pass first = reconciler.reconcile().orElseThrow();
    assertEquals(1, first.opened());
    assertEquals(1, desk.opened.size());
    assertEquals(PROJECT, desk.opened.getFirst().projectId());
    assertEquals(REPO_NAME + ": api-latency-p95 is CRIT", desk.opened.getFirst().title());
    assertTrue(
        desk.opened.getFirst().description().endsWith(
            "/projects/" + PROJECT + "/observability/rules/" + REPO + "/api-latency-p95"));
    String issue = desk.opened.getFirst().qualifiedId();
    assertEquals(issue, rule().openIssue());

    assertEquals(0, reconciler.reconcile().orElseThrow().opened(), "at most one per rule");

    ingest(now - 1_000, 120, 0, 5, 0);
    evaluation.evaluate();
    assertEquals(RuleState.OK, rule().state());
    RuleIssues.Pass recovered = reconciler.reconcile().orElseThrow();
    assertEquals(1, recovered.resolved());
    assertEquals(1, desk.comments.size());
    assertTrue(desk.comments.getFirst().startsWith(issue + ": Left CRIT at "), desk.comments.getFirst());
    assertTrue(desk.comments.getFirst().endsWith("; now OK."), desk.comments.getFirst());
    assertEquals(1, desk.resolved.size());
    assertNull(rule().openIssue());
  }

  @Test
  void aRemovedCritRuleHasItsIssueResolved() {
    long now = System.currentTimeMillis();
    ingest(now - 120_000, 10, 0, 0, 0);
    ingest(now - 60_000, 20, 0, 5, 0);
    releases.handle(release(V1), source());
    evaluation.evaluate();
    reconciler.reconcile();
    String issue = rule().openIssue();

    releases.handle(release(V2), new FakeRuleSource().deployments(V2, "memory: 1m\n"));
    assertTrue(store.list(null, REPO, null).isEmpty());
    assertEquals(1, reconciler.reconcile().orElseThrow().resolved());
    assertEquals(issue + ": Rule removed in " + V2 + ".", desk.comments.getFirst());
    assertTrue(desk.resolved.getFirst().startsWith(issue + ": api-latency-p95 of " + REPO_NAME));
  }

  static RuleReleases.Release release(String version) {
    return new RuleReleases.Release(REPO, PROJECT, REPO_NAME, version, "maven", "x");
  }

  static FakeRuleSource source() {
    return new FakeRuleSource()
        .deployments(V1, "memory: 256m\n")
        .rules(V1, MetricRulesFlowTest.RULES_V2);
  }

  private MetricRule rule() {
    return store.find(REPO, "api-latency-p95").orElseThrow();
  }

  /** One export of {@code qits-ruled}: /invoices with these buckets. */
  private static void ingest(long atMillis, long... invoices) {
    byte[] body =
        TelemetryFixtures.metricsRequest(
                APPLICATION,
                null,
                null,
                TelemetryFixtures.latencyHistogram("/invoices", atMillis * 1_000_000L, invoices))
            .toByteArray();
    given()
        .contentType("application/x-protobuf")
        .body(body)
        .when()
        .post("/observability/api/otel/v1/metrics")
        .then()
        .statusCode(200);
  }
}
