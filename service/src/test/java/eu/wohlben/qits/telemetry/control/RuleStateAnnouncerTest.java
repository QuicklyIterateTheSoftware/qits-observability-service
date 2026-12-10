package eu.wohlben.qits.telemetry.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.telemetry.events.RuleStateChanged;
import eu.wohlben.qits.telemetry.rules.RuleState;
import eu.wohlben.qits.telemetry.rules.RuleTransition;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Which transitions become a {@link RuleStateChanged}, and with what (ticket qits-3215). Plain JUnit. */
class RuleStateAnnouncerTest {

  static final Instant AT = Instant.parse("2026-12-10T10:15:30.123456Z");

  static RuleTransition transition(
      RuleState from, RuleState to, Double value, RuleTransition.Cause cause) {
    return new RuleTransition(
        "repo", "project", "qits-ruled-service", "api-latency-p95", from, to, value, AT, cause,
        "2026.1210.1", "proj-1", "invoice API p95 latency");
  }

  @Test
  void everyChangeOfStateIsOneEventAndANonChangeNone() {
    List<QitsEvent> events =
        RuleStateAnnouncer.events(
            List.of(
                transition(null, RuleState.NO_DATA, null, RuleTransition.Cause.APPEARED),
                transition(RuleState.NO_DATA, RuleState.CRIT, 1.5, RuleTransition.Cause.EVALUATED),
                transition(RuleState.OK, RuleState.OK, 0.1, RuleTransition.Cause.EVALUATED),
                transition(RuleState.CRIT, null, 1.5, RuleTransition.Cause.REMOVED)));
    assertEquals(3, events.size());

    RuleStateChanged appeared = (RuleStateChanged) events.get(0);
    assertNull(appeared.from());
    assertEquals("NO_DATA", appeared.to());
    assertEquals("APPEARED", appeared.cause());

    RuleStateChanged crit = (RuleStateChanged) events.get(1);
    assertEquals("NO_DATA", crit.from());
    assertEquals("CRIT", crit.to());
    assertEquals(1.5, crit.value());
    assertEquals(AT, crit.at());
    assertEquals(AT, crit.occurredAt());
    assertEquals("repo", crit.repositoryId());
    assertEquals("project", crit.projectId());
    assertEquals("qits-ruled-service", crit.repoName());
    assertEquals("api-latency-p95", crit.ruleId());
    assertEquals("invoice API p95 latency", crit.description());
    assertEquals("2026.1210.1", crit.version());

    RuleStateChanged removed = (RuleStateChanged) events.get(2);
    assertEquals("CRIT", removed.from());
    assertNull(removed.to());
    assertEquals("REMOVED", removed.cause());
  }
}
