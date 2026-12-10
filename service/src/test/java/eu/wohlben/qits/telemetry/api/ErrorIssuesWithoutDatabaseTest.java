package eu.wohlben.qits.telemetry.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.telemetry.TelemetryFixtures;
import eu.wohlben.qits.telemetry.control.ErrorIssueAggregator;
import eu.wohlben.qits.telemetry.control.ErrorIssuePurge;
import eu.wohlben.qits.telemetry.control.MetricRuleEvaluation;
import eu.wohlben.qits.telemetry.control.MetricRulePurge;
import eu.wohlben.qits.telemetry.control.MetricRuleRecorder;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.security.TestSecurity;
import jakarta.inject.Inject;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * What {@code %dev} runs as: the {@code observability} datasource switched off, and with it the
 * persistence unit and Flyway — and the {@code eventstream} outbox aimed at no database, never
 * migrated and never touched, since the bus is dark. The process still boots and ingests; the aggregator holds nothing,
 * the purge does nothing, and the error-issue doors answer 503.
 */
@QuarkusTest
@TestProfile(ErrorIssuesWithoutDatabaseTest.NoDatabase.class)
@TestSecurity(user = "operator", roles = "qits:admin")
class ErrorIssuesWithoutDatabaseTest {

  /** The keys {@code %dev} sets. */
  public static class NoDatabase implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of(
          "quarkus.datasource.observability.active", "false",
          "quarkus.hibernate-orm.observability.active", "false",
          "quarkus.flyway.observability.active", "false",
          // And the event bus's outbox (qits-2684) as %dev has it: active, because the library
          // injects its unit directly, but aimed at a port nothing listens on and never touched.
          "quarkus.datasource.eventstream.jdbc.url", "jdbc:postgresql://localhost:1/none",
          "quarkus.flyway.eventstream.migrate-at-start", "false",
          "quarkus.hibernate-orm.eventstream.database.start-offline", "true");
    }
  }

  @Inject ErrorIssueAggregator aggregator;
  @Inject ErrorIssuePurge purge;
  @Inject MetricRuleRecorder ruleRecorder;
  @Inject MetricRuleEvaluation ruleEvaluation;
  @Inject MetricRulePurge rulePurge;

  @Test
  void ingestStillWorksAndTheDoorsSayThereIsNoStore() {
    given()
        .contentType("application/x-protobuf")
        .body(TelemetryFixtures.canaryLogsRequest("up", "down").toByteArray())
        .when()
        .post("/observability/api/otel/v1/logs")
        .then()
        .statusCode(200);
    given()
        .get("/observability/api/telemetry/logs?service=" + TelemetryFixtures.CANARY_SERVICE)
        .then()
        .statusCode(200)
        .body("logs", hasSize(2));

    assertEquals(0, aggregator.pendingFingerprints());
    assertEquals(0, aggregator.flush());
    assertEquals(0, purge.purge());
    given().get("/observability/api/error-issues").then().statusCode(503);
    given()
        .get("/observability/api/error-issues/0123456789abcdef0123456789abcdef")
        .then()
        .statusCode(503);
  }

  /** The metric rules (qits-3215) are unavailable the same way: nothing kept, nothing judged. */
  @Test
  void metricRulesAreUnavailable() {
    given()
        .contentType("application/x-protobuf")
        .body(TelemetryFixtures.metricsRequest("qits-ruled", null, null, 1.0, 1L).toByteArray())
        .when()
        .post("/observability/api/otel/v1/metrics")
        .then()
        .statusCode(200);
    assertEquals(0, ruleRecorder.pendingPoints());
    assertEquals(0, ruleRecorder.flush());
    assertEquals(0, ruleEvaluation.evaluate().size());
    assertEquals(0, rulePurge.purge());
    given().get("/observability/api/rules").then().statusCode(503);
    given().get("/observability/api/rules/a/b").then().statusCode(503);
  }
}
