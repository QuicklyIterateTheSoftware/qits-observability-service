package eu.wohlben.qits.telemetry.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

import eu.wohlben.qits.telemetry.TelemetryFixtures;
import eu.wohlben.qits.telemetry.control.FakeRuleSource;
import eu.wohlben.qits.telemetry.control.MetricRuleEvaluation;
import eu.wohlben.qits.telemetry.control.MetricRuleRecorder;
import eu.wohlben.qits.telemetry.control.RuleReleases;
import eu.wohlben.qits.telemetry.control.TelemetryStore;
import eu.wohlben.qits.telemetry.testdb.MetricRuleTables;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code GET /rules} and {@code GET /rules/{repositoryId}/{ruleId}} (ticket qits-3215): the order,
 * the filters, the refusals, and one rule's transitions and graph.
 */
@QuarkusTest
@TestSecurity(user = "operator", roles = "qits:agent")
class MetricRuleControllerTest {

  static final String RULES = "/observability/api/rules";
  static final String PROJECT = "00000000-0000-4000-8000-0000000000bb";
  static final String SERVICE_REPO = "00000000-0000-4000-8000-0000000000a1";
  static final String LIBRARY_REPO = "00000000-0000-4000-8000-0000000000a2";
  static final String VERSION = "2026.1210.140655";

  static final String FILE =
      """
      rules:
        - id: latency
          description: invoices p95
          metric: http.server.request.duration
          where: { http.route: /invoices }
          aggregation: p95
          window: 5m
          warn: 0.2
          crit: 0.4
        - id: requests
          description: invoices seen
          metric: http.server.request.duration
          aggregation: count
          window: 5m
          warn: 100000
        - id: wrong
          metric: http.server.request.duration
          aggregation: p42
          window: 5m
          crit: 1
      """;

  @Inject RuleReleases releases;
  @Inject MetricRuleTables tables;
  @Inject MetricRuleRecorder recorder;
  @Inject MetricRuleEvaluation evaluation;
  @Inject TelemetryStore buffer;

  @BeforeEach
  void seed() {
    recorder.flush();
    tables.clear();
    buffer.clear();
    recorder.refreshInterests();
    long now = System.currentTimeMillis();
    for (int i = 4; i >= 1; i--) {
      byte[] body =
          TelemetryFixtures.metricsRequest(
                  "qits-ruled",
                  null,
                  null,
                  TelemetryFixtures.latencyHistogram(
                      "/invoices", (now - i * 30_000L) * 1_000_000L, 10L * (5 - i), 0, 2L * (5 - i), 0))
              .toByteArray();
      given()
          .contentType("application/x-protobuf")
          .body(body)
          .post("/observability/api/otel/v1/metrics")
          .then()
          .statusCode(200);
    }
    releases.handle(
        new RuleReleases.Release(
            SERVICE_REPO, PROJECT, "qits-ruled-service", VERSION, "docker", "qits/qits-ruled"),
        new FakeRuleSource().deployments(VERSION, "memory: 1m\n").rules(VERSION, FILE));
    releases.handle(
        new RuleReleases.Release(
            LIBRARY_REPO, "another-project", "qits-ruled-golib", VERSION, "go", "x"),
        new FakeRuleSource().rules(VERSION, FILE));
    evaluation.evaluate();
  }

  @Test
  void theListPutsWhatNeedsAPersonFirst() {
    given()
        .get(RULES)
        .then()
        .statusCode(200)
        .body("rules", hasSize(6))
        .body(
            "rules.state",
            contains("CRIT", "NO_DATA", "NO_DATA", "INVALID", "INVALID", "OK"))
        .body("rules[0].ruleId", equalTo("latency"))
        .body("rules[0].repositoryId", equalTo(SERVICE_REPO))
        .body("rules[0].projectId", equalTo(PROJECT))
        .body("rules[0].repoName", equalTo("qits-ruled-service"))
        .body("rules[0].application", equalTo("qits-ruled"))
        .body("rules[0].description", equalTo("invoices p95"))
        .body("rules[0].metric", equalTo("http.server.request.duration"))
        .body("rules[0].where.'http.route'", equalTo("/invoices"))
        .body("rules[0].aggregation", equalTo("p95"))
        .body("rules[0].window", equalTo("5m"))
        .body("rules[0].warn", equalTo(0.2f))
        .body("rules[0].crit", equalTo(0.4f))
        .body("rules[0].direction", equalTo("above"))
        .body("rules[0].since", notNullValue())
        .body("rules[0].value", greaterThan(0.4f))
        .body("rules[0].warmingUp", equalTo(true))
        .body("rules[0].coveredFrom", notNullValue())
        .body("rules[0].error", nullValue())
        .body("rules[0].version", equalTo(VERSION))
        .body("rules[0].commitSha", equalTo("sha-" + VERSION))
        .body("rules[0].openIssue", nullValue())
        .body("rules[1].note", equalTo("repository deploys nothing"))
        .body("rules[5].ruleId", equalTo("requests"))
        // 12 → 48 observations across the four exports: the first is only the baseline
        .body("rules[5].value", equalTo(36.0f));
  }

  @Test
  void theFiltersNarrow() {
    given()
        .queryParam("project", PROJECT)
        .get(RULES)
        .then()
        .statusCode(200)
        .body("rules", hasSize(3))
        .body("rules.projectId", everyItem(equalTo(PROJECT)));
    given()
        .queryParam("repositoryId", LIBRARY_REPO)
        .get(RULES)
        .then()
        .body("rules", hasSize(3))
        .body("rules.application", everyItem(nullValue()));
    given()
        .queryParam("state", "invalid")
        .get(RULES)
        .then()
        .body("rules", hasSize(2))
        .body("rules.error", everyItem(notNullValue()));
    given().queryParam("state", "BROKEN").get(RULES).then().statusCode(400);
  }

  @Test
  void oneRuleWithItsTransitionsAndItsGraph() {
    given()
        .get(RULES + "/" + SERVICE_REPO + "/latency")
        .then()
        .statusCode(200)
        .body("rule.ruleId", equalTo("latency"))
        .body("rule.state", equalTo("CRIT"))
        .body("transitions", hasSize(2))
        .body("transitions[0].from", equalTo("NO_DATA"))
        .body("transitions[0].to", equalTo("CRIT"))
        .body("transitions[0].value", greaterThan(0.4f))
        .body("transitions[1].from", nullValue())
        .body("transitions[1].to", equalTo("NO_DATA"))
        .body("points", hasSize(60))
        .body("points[59].state", equalTo("CRIT"));
    given()
        .get(RULES + "/" + SERVICE_REPO + "/wrong")
        .then()
        .statusCode(200)
        .body("rule.state", equalTo("INVALID"))
        .body("points", hasSize(0));
    given().get(RULES + "/" + SERVICE_REPO + "/nope").then().statusCode(404);
  }

  @Test
  @TestSecurity
  void anonymousIsRefused() {
    given().get(RULES).then().statusCode(401);
  }
}
