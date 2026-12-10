package eu.wohlben.qits.telemetry.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.telemetry.rules.MetricRule;
import eu.wohlben.qits.telemetry.rules.RuleDefinition;
import eu.wohlben.qits.telemetry.rules.RuleState;
import eu.wohlben.qits.telemetry.rules.RuleTransition;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The issue policy over a fake desk and an in-memory book (ticket qits-3215), no Quarkus: one issue
 * per CRIT rule and never a second, resolved with a comment on leaving CRIT or on removal, a failed
 * filing retried on the next pass, and 404/409 taken as "nothing left to resolve".
 */
class RuleIssuesTest {

  static final String BOARD = "https://qits.example.test";
  static final String REPO = "00000000-0000-4000-8000-000000000002";
  static final String PROJECT = "00000000-0000-4000-8000-000000000001";
  static final Instant T0 = Instant.parse("2026-12-10T10:00:00Z");

  FakeRuleIssueDesk desk;
  MemoryBook book;
  RuleIssues issues;

  @BeforeEach
  void setUp() {
    desk = new FakeRuleIssueDesk();
    book = new MemoryBook();
    issues = new RuleIssues(desk, book, BOARD + "/");
  }

  @Test
  void aCritRuleGetsOneIssueAndNeverASecond() {
    book.put(rule("api-latency-p95", RuleState.CRIT, 1.25, null));
    RuleIssues.Pass first = issues.reconcile();
    assertEquals(1, first.opened());
    assertEquals(1, desk.opened.size());
    FakeRuleIssueDesk.Opened opened = desk.opened.getFirst();
    assertEquals(PROJECT, opened.projectId());
    assertEquals("qits-ruled-service: api-latency-p95 is CRIT", opened.title());
    assertTrue(
        opened.description().endsWith(
            BOARD + "/projects/" + PROJECT + "/observability/rules/" + REPO + "/api-latency-p95"),
        opened.description());
    assertTrue(opened.description().contains("is 1.25"), opened.description());
    assertTrue(opened.description().contains("crit 1"), opened.description());
    assertTrue(opened.description().contains("2026.1210.1"), opened.description());
    assertEquals("proj-1", book.get("api-latency-p95").openIssue());

    RuleIssues.Pass second = issues.reconcile();
    assertEquals(0, second.opened());
    assertEquals(1, desk.opened.size(), "still CRIT with its issue open: no second one");
  }

  @Test
  void leavingCritCommentsResolvesAndClears() {
    book.put(rule("api-latency-p95", RuleState.CRIT, 1.25, null));
    issues.reconcile();
    Instant left = T0.plusSeconds(90);
    book.put(rule("api-latency-p95", RuleState.OK, 0.1, "proj-1", left));
    issues.onTransitions(
        List.of(transition("api-latency-p95", RuleState.CRIT, RuleState.OK, 0.1, left, "proj-1")));

    RuleIssues.Pass pass = issues.reconcile();
    assertEquals(1, pass.resolved());
    assertEquals(
        List.of("proj-1: Left CRIT at 2026-12-10T10:01:30Z with value 0.1; now OK."),
        desk.comments);
    assertEquals(1, desk.resolved.size());
    assertTrue(desk.resolved.getFirst().startsWith("proj-1: api-latency-p95 of qits-ruled-service is OK"));
    assertFalse(desk.resolved.getFirst().contains("\n"), "a one-line reason");
    assertNull(book.get("api-latency-p95").openIssue());

    // CRIT again later: a new issue, since the first is resolved.
    book.put(rule("api-latency-p95", RuleState.CRIT, 2.0, null));
    issues.reconcile();
    assertEquals(2, desk.opened.size());
    assertEquals("proj-2", book.get("api-latency-p95").openIssue());
  }

  @Test
  void aFailedFilingIsRetriedOnTheNextPass() {
    book.put(rule("api-latency-p95", RuleState.CRIT, 1.25, null));
    desk.failNext = new RuleIssueDesk.Failure("qits-projects answered 503");
    RuleIssues.Pass failed = issues.reconcile();
    assertEquals(1, failed.failed());
    assertNull(book.get("api-latency-p95").openIssue());

    RuleIssues.Pass retried = issues.reconcile();
    assertEquals(1, retried.opened());
    assertEquals("proj-1", book.get("api-latency-p95").openIssue());
  }

  @Test
  void aFailedResolveKeepsTheIssueAndDoesNotCommentTwice() {
    book.put(rule("api-latency-p95", RuleState.WARN, 0.7, "proj-7"));
    desk.failResolves = new RuleIssueDesk.Failure("timeout");
    assertEquals(1, issues.reconcile().failed());
    assertEquals("proj-7", book.get("api-latency-p95").openIssue(), "kept for the retry");

    desk.failResolves = null;
    assertEquals(1, issues.reconcile().resolved());
    assertEquals(1, desk.comments.size(), "the comment was written once");
    assertEquals(1, desk.resolved.size());
    assertNull(book.get("api-latency-p95").openIssue());
  }

  @Test
  void aRemovedRuleResolvesItsIssue() {
    issues.onTransitions(
        List.of(
            new RuleTransition(
                REPO, PROJECT, "qits-ruled-service", "api-latency-p95", RuleState.CRIT, null,
                1.25, T0, RuleTransition.Cause.REMOVED, "2026.1210.2", "proj-3", "p95")));
    assertTrue(issues.owesRemoval("proj-3"));
    assertEquals(1, issues.reconcile().resolved());
    assertEquals(List.of("proj-3: Rule removed in 2026.1210.2."), desk.comments);
    assertEquals(
        List.of("proj-3: api-latency-p95 of qits-ruled-service was removed in 2026.1210.2."),
        desk.resolved);
    assertFalse(issues.owesRemoval("proj-3"));
    issues.reconcile();
    assertEquals(1, desk.resolved.size(), "resolved once");
  }

  @Test
  void aGoneOrAlreadyResolvedIssueIsClearedWithoutError() {
    book.put(rule("gone", RuleState.OK, 0.1, "proj-4"));
    book.put(rule("resolved", RuleState.NO_DATA, null, "proj-5"));
    desk.gone.add("proj-4");
    desk.alreadyResolved.add("proj-5");
    RuleIssues.Pass pass = issues.reconcile();
    assertEquals(2, pass.resolved());
    assertEquals(0, pass.failed());
    assertNull(book.get("gone").openIssue());
    assertNull(book.get("resolved").openIssue());
    assertEquals(List.of("proj-5: Left CRIT at 2026-12-10T10:00:00Z with no value; now NO_DATA."),
        desk.comments);
  }

  @Test
  void aRuleRemovedWhileItsIssueWasFiledHasItResolved() {
    book.put(rule("api-latency-p95", RuleState.CRIT, 1.25, null));
    book.refuseStore = true; // the release deleted the row between the read and the store
    RuleIssues.Pass pass = issues.reconcile();
    assertEquals(1, pass.opened());
    assertEquals(1, pass.resolved());
    assertEquals(1, desk.resolved.size());
  }

  @Test
  void theDescriptionStaysWithinTheLimitAndKeepsTheLink() {
    String longText = "x".repeat(400);
    MetricRule rule =
        new MetricRule(
            REPO, "r", PROJECT, "qits-ruled-service", "qits-ruled", "2026.1210.1", null,
            new RuleDefinition(
                "r", longText, "http.server.request.duration", Map.of(), "p95", "5m", 0.5, 1.0,
                null),
            null, null, RuleState.CRIT, T0, 1.0, false, null, null, T0);
    String description = RuleIssues.description(rule, BOARD);
    assertTrue(description.length() <= RuleIssues.DESCRIPTION_LIMIT, description);
    assertTrue(description.endsWith(RuleIssues.link(rule, BOARD)), description);

    String plain = RuleIssues.description(rule("api-latency-p95", RuleState.CRIT, 1.25, null), BOARD);
    assertTrue(plain.length() <= RuleIssues.DESCRIPTION_LIMIT, plain);
    assertTrue(plain.startsWith("invoice API p95 latency: p95 of http.server.request.duration over 5m is 1.25, above crit 1, warn 0.5"), plain);
  }

  @Test
  void numbersAreShort() {
    assertEquals("0.1", RuleIssues.number(0.1));
    assertEquals("1", RuleIssues.number(1.0));
    assertEquals("0.333333", RuleIssues.number(1.0 / 3));
    assertEquals("1234570", RuleIssues.number(1234567.0));
  }

  // --- fixtures ----------------------------------------------------------------------------------

  static MetricRule rule(String id, RuleState state, Double value, String issue) {
    return rule(id, state, value, issue, T0);
  }

  static MetricRule rule(String id, RuleState state, Double value, String issue, Instant since) {
    return new MetricRule(
        REPO,
        id,
        PROJECT,
        "qits-ruled-service",
        "qits-ruled",
        "2026.1210.1",
        "sha",
        new RuleDefinition(
            id,
            "invoice API p95 latency",
            "http.server.request.duration",
            Map.of(),
            "p95",
            "5m",
            0.5,
            1.0,
            null),
        null,
        null,
        state,
        since,
        value,
        false,
        null,
        issue,
        since);
  }

  static RuleTransition transition(
      String id, RuleState from, RuleState to, Double value, Instant at, String issue) {
    return new RuleTransition(
        REPO, PROJECT, "qits-ruled-service", id, from, to, value, at,
        RuleTransition.Cause.EVALUATED, "2026.1210.1", issue, "invoice API p95 latency");
  }

  /** The rules by id, and their issues. */
  static final class MemoryBook implements RuleIssues.Book {
    final Map<String, MetricRule> rules = new LinkedHashMap<>();
    boolean refuseStore;

    void put(MetricRule rule) {
      rules.put(rule.ruleId(), rule);
    }

    MetricRule get(String id) {
      return rules.get(id);
    }

    @Override
    public List<MetricRule> rules() {
      return new ArrayList<>(rules.values());
    }

    @Override
    public boolean setOpenIssue(String repositoryId, String ruleId, String qualifiedId) {
      MetricRule rule = rules.get(ruleId);
      if (rule == null || refuseStore) {
        return false;
      }
      rules.put(
          ruleId,
          new MetricRule(
              rule.repositoryId(), rule.ruleId(), rule.projectId(), rule.repoName(),
              rule.application(), rule.version(), rule.commitSha(), rule.definition(),
              rule.error(), rule.note(), rule.state(), rule.stateSince(), rule.lastValue(),
              rule.warmingUp(), rule.coveredFrom(), qualifiedId, rule.updatedAt()));
      return true;
    }
  }
}
