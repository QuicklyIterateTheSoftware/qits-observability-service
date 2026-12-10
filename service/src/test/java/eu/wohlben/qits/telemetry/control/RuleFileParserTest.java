package eu.wohlben.qits.telemetry.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.telemetry.rules.Aggregation;
import eu.wohlben.qits.telemetry.rules.Direction;
import eu.wohlben.qits.telemetry.rules.RuleDefinition;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@link RuleFileParser}: the file format, and one bad rule costing only itself. */
class RuleFileParserTest {

  static final String FILE =
      """
      rules:
        - id: api-latency-p95
          description: API p95 latency
          metric: http.server.request.duration
          where: { http.route: "/api/work", http.request.method: GET }
          aggregation: p95
          window: 5m
          warn: 0.5
          crit: 1.0
        - id: queue-low
          description: work queue drained
          metric: queue.depth
          aggregation: min
          window: 1h
          warn: "10"
          direction: below
      """;

  @Test
  void readsEveryField() {
    RuleFileParser.Parsed parsed = RuleFileParser.parse(FILE);
    assertEquals(2, parsed.rules().size());
    assertTrue(parsed.problems().isEmpty());

    RuleFileParser.Declared latency = parsed.rules().getFirst();
    assertNull(latency.error());
    RuleDefinition d = latency.definition();
    assertEquals("api-latency-p95", d.id());
    assertEquals("API p95 latency", d.description());
    assertEquals("http.server.request.duration", d.metric());
    assertEquals(Map.of("http.route", "/api/work", "http.request.method", "GET"), d.where());
    assertEquals(Aggregation.P95, d.aggregationKind());
    assertEquals(Duration.ofMinutes(5), d.windowDuration());
    assertEquals(0.5, d.warn());
    assertEquals(1.0, d.crit());
    assertEquals(Direction.ABOVE, d.directionKind());

    RuleFileParser.Declared queue = parsed.rules().get(1);
    assertNull(queue.error());
    assertEquals(10.0, queue.definition().warn(), "a quoted number reads");
    assertNull(queue.definition().crit());
    assertEquals(Direction.BELOW, queue.definition().directionKind());
  }

  @Test
  void aBadRuleIsInvalidAndTheOthersStillLoad() {
    RuleFileParser.Parsed parsed =
        RuleFileParser.parse(
            """
            rules:
              - id: fine
                metric: m
                aggregation: avg
                window: 5m
                crit: 1
              - id: unknown-aggregation
                metric: m
                aggregation: p42
                window: 5m
                crit: 1
              - id: bad-threshold
                metric: m
                aggregation: avg
                window: 5m
                crit: lots
              - id: too-long
                metric: m
                aggregation: avg
                window: 2d
                crit: 1
              - id: no-threshold
                metric: m
                aggregation: avg
                window: 5m
              - id: upside-down
                metric: m
                aggregation: avg
                window: 5m
                warn: 2
                crit: 1
              - id: Not_An_Id
                metric: m
              - just a string
              - id: fine
                metric: other
                aggregation: avg
                window: 5m
                crit: 1
            """);
    Map<String, String> errors = new java.util.LinkedHashMap<>();
    parsed.rules().forEach(r -> errors.put(r.definition().id(), r.error()));
    assertEquals(6, errors.size(), errors.toString());
    assertTrue(errors.get("fine").contains("more than once"), errors.get("fine"));
    assertTrue(errors.get("unknown-aggregation").contains("p42"));
    assertTrue(errors.get("bad-threshold").contains("crit must be a number"));
    assertTrue(errors.get("too-long").contains("between 1m and 24h"));
    assertTrue(errors.get("no-threshold").contains("at least one"));
    assertTrue(errors.get("upside-down").contains("beyond crit"));
    assertEquals(2, parsed.problems().size(), parsed.problems().toString());
  }

  @Test
  void anUnreadableOrEmptyFileDeclaresNothing() {
    assertTrue(RuleFileParser.parse(null).rules().isEmpty());
    assertTrue(RuleFileParser.parse("").rules().isEmpty());
    assertTrue(RuleFileParser.parse("rules:\n").rules().isEmpty());
    RuleFileParser.Parsed broken = RuleFileParser.parse("rules: [\n  - {");
    assertTrue(broken.rules().isEmpty());
    assertEquals(1, broken.problems().size());
    assertEquals(1, RuleFileParser.parse("rules: nope").problems().size());
  }

  @Test
  void theDeploymentsFilesApplication() {
    assertEquals(
        "qits-ci", RuleFileParser.application("application: qits-ci\nmemory: 512m\n"));
    assertNull(RuleFileParser.application("memory: 512m\n"));
    assertNull(RuleFileParser.application(""));
    assertNull(RuleFileParser.application(": : :"));
  }

  @Test
  void theApplicationFromTheImageOrTheRepositoryName() {
    assertEquals("qits-observability", RuleApplications.ofPackage("qits/qits-observability"));
    assertEquals("qits-ci", RuleApplications.ofRepository("qits-ci-service"));
    assertEquals("qits-githost", RuleApplications.ofRepository("qits-githost-goservice"));
    assertEquals("qits-mirror-node", RuleApplications.ofRepository("qits-mirror-node-daemon"));
    assertEquals("qits-landing", RuleApplications.ofRepository("qits-landing-app"));
    assertEquals("plain", RuleApplications.ofRepository("plain"));
  }

  @Test
  void calverOrdersByNumberNotByText() {
    assertTrue(Calver.compare("2026.1210.93919", "2026.1210.140655") < 0);
    assertTrue(Calver.compare("2026.1210.140655", "2026.919.235959") > 0);
    assertEquals(0, Calver.compare("2026.1210.1", "2026.1210.1"));
  }
}
