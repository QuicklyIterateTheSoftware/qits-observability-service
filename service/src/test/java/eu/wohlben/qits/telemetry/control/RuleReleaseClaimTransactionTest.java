package eu.wohlben.qits.telemetry.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.telemetry.rules.persistence.MetricRuleStore;
import eu.wohlben.qits.telemetry.testdb.MetricRuleTables;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import io.quarkus.hibernate.orm.PersistenceUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The release listener's frame runs inside the eventstream library's claim transaction, on the
 * {@code eventstream} datasource (ticket qits-3215, the live failure {@code ARJUNA016053: Could not
 * commit transaction}). Anything the handling does on the {@code observability} datasource while
 * that transaction is active enlists a second non-XA resource and marks it rollback-only, so the
 * claim fails and the listener's catch-up never moves. This drives {@link
 * RuleReleases#handle(RuleReleases.Release, RuleDeclarationSource)} the way the claim does: a
 * transaction that has already touched the eventstream datasource.
 */
@QuarkusTest
class RuleReleaseClaimTransactionTest {

  @Inject RuleReleases releases;
  @Inject MetricRuleStore store;
  @Inject MetricRuleTables tables;
  @Inject MetricRuleRecorder recorder;

  @Inject
  @PersistenceUnit("eventstream")
  EntityManager claim;

  @BeforeEach
  void reset() {
    recorder.flush();
    tables.clear();
    recorder.refreshInterests();
  }

  @Test
  void aReleaseHandledInsideTheClaimTransactionCommitsItAndStoresTheRules() {
    RuleReleases.Release release =
        MetricRulesFlowTest.release(MetricRulesFlowTest.V1, "maven", "x");
    FakeRuleSource source = MetricRulesFlowTest.source();

    RuleReleases.Outcome[] outcome = new RuleReleases.Outcome[1];
    // The claim transaction: the eventstream datasource is enlisted first, as offerLocked does.
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              claim.createNativeQuery("select 1").getSingleResult();
              outcome[0] = releases.handle(release, source).outcome();
            });

    assertEquals(RuleReleases.Outcome.LOADED, outcome[0]);
    assertEquals(2, QuarkusTransaction.requiringNew().call(() -> store.rules()).size());
    assertFalse(
        QuarkusTransaction.requiringNew().call(() -> store.source(MetricRulesFlowTest.REPO)).isEmpty());

    // A replay of the same frame (a duplicate) and a docker correction take the same path.
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              claim.createNativeQuery("select 1").getSingleResult();
              outcome[0] = releases.handle(release, source).outcome();
            });
    assertEquals(RuleReleases.Outcome.DUPLICATE, outcome[0]);
    assertTrue(tables.count("metric_rule_transition") >= 2);
  }
}
