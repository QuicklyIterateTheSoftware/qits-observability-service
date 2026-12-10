package eu.wohlben.qits.telemetry.control;

import eu.wohlben.qits.telemetry.rules.Direction;
import eu.wohlben.qits.telemetry.rules.MetricRule;
import eu.wohlben.qits.telemetry.rules.RuleDefinition;
import eu.wohlben.qits.telemetry.rules.RuleState;
import eu.wohlben.qits.telemetry.rules.RuleTransition;
import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jboss.logging.Logger;

/**
 * <b>A CRIT metric rule is on the board</b> (ticket qits-3215): the issue policy, free of CDI so
 * {@code RuleIssuesTest} drives it with a fake desk and an in-memory book. {@code
 * RuleIssueReconciler} is the bean that runs it.
 *
 * <ul>
 *   <li><b>Open</b>: a rule that is CRIT and holds no issue gets an OPEN ISSUE in its project — the
 *       title names the repository and the rule, the description the value against the thresholds,
 *       the aggregation and window, the released version and a link to the rule's page on the board
 *       — and the returned qualified id is stored on the rule ({@code open_issue}).
 *   <li><b>Resolve</b>: a rule that holds an issue and is no longer CRIT (OK, WARN, NO_DATA or
 *       INVALID) gets a comment saying when it left CRIT and at what value, then RESOLVED with a
 *       one-line reason, and the stored id is cleared. A rule a release removed gets "removed in
 *       &lt;version&gt;" the same way. A 404 or 409 (gone, or a person resolved it first) clears the
 *       id too and is not an error.
 * </ul>
 *
 * <p><b>One reconcile, from the rows, rather than a call per transition.</b> Each pass compares
 * every stored rule's state with the issue it holds, so a filing that failed is simply filed on the
 * next pass, a CRIT rule whose issue a pass never got to is caught up, and there is <b>at most one
 * open issue per rule</b>: only this pass writes {@code open_issue}, and it opens only where none is
 * held. The transitions add only what the rows cannot say: a removed rule's row is gone, so its issue
 * is remembered here (in memory: a restart before it is resolved leaves it open for a person), and
 * the exact instant and value at which a rule left CRIT. An issue filed whose answer was lost before
 * the id was stored is filed again on the next pass — a duplicate a person can close, never a CRIT
 * rule nobody hears of.
 *
 * <p>Logs: INFO for an issue filed or resolved, a WARN throttled to once a minute (DEBUG otherwise)
 * for a call that failed, never ERROR — this service's own ERROR logs feed its own issues.
 */
public final class RuleIssues {

  private static final Logger LOG = Logger.getLogger(RuleIssues.class);

  /** qits-projects' limit on an issue's description ({@code Archetypes.ISSUE_DESCRIPTION_LIMIT}). */
  static final int DESCRIPTION_LIMIT = 280;

  private static final long WARN_EVERY_MILLIS = 60_000L;

  /** Where the rules and their issues are stored: {@code MetricRuleStore} in production. */
  public interface Book {
    List<MetricRule> rules();

    /** Stores (null: clears) the rule's issue; false when the rule is gone. */
    boolean setOpenIssue(String repositoryId, String ruleId, String qualifiedId);
  }

  /** What one pass did. */
  public record Pass(int opened, int resolved, int failed) {}

  private final RuleIssueDesk desk;
  private final Book book;
  private final String boardUrl;

  /** Removed rules' issues still to resolve, by qualified id. */
  private final Map<String, RuleTransition> removals = new ConcurrentHashMap<>();

  /** The transition that took a rule holding an issue out of CRIT, by qualified id. */
  private final Map<String, RuleTransition> leftCrit = new ConcurrentHashMap<>();

  /** Issues whose closing comment is written, so a retried resolve does not write it twice. */
  private final Set<String> commented = ConcurrentHashMap.newKeySet();

  private final AtomicLong lastWarnMillis = new AtomicLong(Long.MIN_VALUE);

  /**
   * @param boardUrl the board's base, {@code qits.observability.board-url}; the rule's page is
   *     {@code <boardUrl>/projects/<projectId>/observability/rules/<repositoryId>/<ruleId>}
   */
  public RuleIssues(RuleIssueDesk desk, Book book, String boardUrl) {
    this.desk = desk;
    this.book = book;
    this.boardUrl = boardUrl == null ? "" : boardUrl.strip().replaceAll("/+$", "");
  }

  /** Notes what the rows will not say: a removed rule's issue, and when a rule left CRIT. */
  public void onTransitions(List<RuleTransition> transitions) {
    for (RuleTransition transition : transitions) {
      String issue = transition.openIssue();
      if (issue == null || issue.isBlank()) {
        continue;
      }
      if (transition.cause() == RuleTransition.Cause.REMOVED) {
        removals.put(issue, transition);
      } else if (transition.from() == RuleState.CRIT && transition.to() != RuleState.CRIT) {
        leftCrit.put(issue, transition);
      }
    }
  }

  /** Whether a removed rule's issue is still owed a resolve (for a test). */
  public boolean owesRemoval(String qualifiedId) {
    return removals.containsKey(qualifiedId);
  }

  /**
   * One pass: files the issue of every CRIT rule that holds none, resolves the issue of every rule
   * that holds one and is no longer CRIT, then every removed rule's. Each is its own attempt, so one
   * that qits-projects refuses leaves the others to go ahead.
   */
  public synchronized Pass reconcile() {
    int opened = 0;
    int resolved = 0;
    int failed = 0;
    for (MetricRule rule : book.rules()) {
      if (rule.state() == RuleState.CRIT && rule.openIssue() == null) {
        if (open(rule)) {
          opened++;
        } else {
          failed++;
        }
      } else if (rule.state() == RuleState.CRIT) {
        leftCrit.remove(rule.openIssue()); // back in CRIT before a pass resolved it: keep it open
      } else if (rule.openIssue() != null) {
        if (resolveLeft(rule)) {
          resolved++;
        } else {
          failed++;
        }
      }
    }
    for (Map.Entry<String, RuleTransition> removal : new LinkedHashMap<>(removals).entrySet()) {
      if (resolveRemoved(removal.getKey(), removal.getValue())) {
        resolved++;
      } else {
        failed++;
      }
    }
    return new Pass(opened, resolved, failed);
  }

  private boolean open(MetricRule rule) {
    String issue;
    try {
      issue = desk.open(rule.projectId(), title(rule), description(rule, boardUrl));
    } catch (RuntimeException e) {
      warn(
          "could not file the issue of CRIT metric rule "
              + rule.repoName()
              + "/"
              + rule.ruleId()
              + ", trying again on the next pass: "
              + e.getMessage());
      return false;
    }
    boolean stored;
    try {
      stored = book.setOpenIssue(rule.repositoryId(), rule.ruleId(), issue);
    } catch (RuntimeException e) {
      warn("filed issue " + issue + " but could not store it on the rule: " + e.getMessage());
      return false;
    }
    if (!stored) {
      // Removed by a release while the issue was being filed: resolve it as a removal.
      removals.put(
          issue,
          new RuleTransition(
              rule.repositoryId(),
              rule.projectId(),
              rule.repoName(),
              rule.ruleId(),
              rule.state(),
              null,
              rule.lastValue(),
              Instant.now(),
              RuleTransition.Cause.REMOVED,
              rule.version(),
              issue,
              rule.definition().description()));
    }
    LOG.infof("filed issue %s: %s", issue, title(rule));
    return true;
  }

  private boolean resolveLeft(MetricRule rule) {
    String issue = rule.openIssue();
    RuleTransition left = leftCrit.get(issue);
    Instant at = left != null ? left.at() : rule.stateSince();
    Double value = left != null ? left.value() : rule.lastValue();
    String comment =
        "Left CRIT at " + instant(at) + " with " + valueText(value) + "; now " + rule.state() + ".";
    String reason =
        rule.ruleId() + " of " + rule.repoName() + " is " + rule.state() + " since " + instant(at)
            + ", no longer CRIT.";
    if (!close(issue, comment, reason)) {
      return false;
    }
    try {
      book.setOpenIssue(rule.repositoryId(), rule.ruleId(), null);
    } catch (RuntimeException e) {
      warn("resolved issue " + issue + " but could not clear it on the rule: " + e.getMessage());
      return false;
    }
    leftCrit.remove(issue);
    commented.remove(issue);
    return true;
  }

  private boolean resolveRemoved(String issue, RuleTransition removal) {
    String version = removal.version() == null ? "a later release" : removal.version();
    String comment = "Rule removed in " + version + ".";
    String reason =
        removal.ruleId() + " of " + removal.repoName() + " was removed in " + version + ".";
    if (!close(issue, comment, reason)) {
      return false;
    }
    removals.remove(issue);
    leftCrit.remove(issue);
    commented.remove(issue);
    return true;
  }

  /** Comment (once), then RESOLVED; true when the issue is resolved or no longer there. */
  private boolean close(String issue, String comment, String reason) {
    try {
      if (!commented.contains(issue)) {
        if (!desk.comment(issue, comment)) {
          LOG.infof("issue %s is gone (404), so nothing is left to resolve", issue);
          return true;
        }
        commented.add(issue);
      }
      if (desk.resolve(issue, oneLine(reason))) {
        LOG.infof("resolved issue %s: %s", issue, oneLine(reason));
      } else {
        LOG.infof("issue %s was already resolved or is gone (404/409)", issue);
      }
      return true;
    } catch (RuntimeException e) {
      warn(
          "could not resolve issue " + issue + ", trying again on the next pass: "
              + e.getMessage());
      return false;
    }
  }

  // --- the texts ---------------------------------------------------------------------------------

  /** {@code <repoName>: <ruleId> is CRIT}. */
  static String title(MetricRule rule) {
    return rule.repoName() + ": " + rule.ruleId() + " is CRIT";
  }

  /** The rule's page on the board. */
  static String link(MetricRule rule, String boardUrl) {
    return boardUrl
        + "/projects/"
        + rule.projectId()
        + "/observability/rules/"
        + rule.repositoryId()
        + "/"
        + rule.ruleId();
  }

  /**
   * The value against the thresholds, the aggregation and window, the version and the link, within
   * qits-projects' 280 characters: the wording compacts first, then the metric and the rule's
   * description give way, and last the description is cut short with an ellipsis. The link always
   * stays whole.
   */
  static String description(MetricRule rule, String boardUrl) {
    RuleDefinition definition = rule.definition();
    String link = link(rule, boardUrl);
    String side = definition.directionKind() == Direction.BELOW ? "below" : "above";
    String what = definition.description() == null ? null : oneLine(definition.description());
    String thresholds =
        "crit "
            + number(definition.crit())
            + (definition.warn() == null ? "" : ", warn " + number(definition.warn()));
    String value = rule.lastValue() == null ? "no value" : number(rule.lastValue());
    String judged =
        definition.aggregation() + " of " + definition.metric() + " over " + definition.window();
    String shortJudged = definition.aggregation() + " over " + definition.window();
    String version = rule.version() == null ? "" : " Released " + rule.version() + ".";

    List<String> candidates = new ArrayList<>();
    candidates.add(
        (what == null ? "" : what + ": ")
            + judged + " is " + value + ", " + side + " " + thresholds + "." + version
            + " " + link);
    candidates.add(
        (what == null ? "" : what + ": ")
            + shortJudged + " is " + value + " (" + thresholds + ")." + version + " " + link);
    candidates.add(shortJudged + " is " + value + " (" + thresholds + ")." + version + " " + link);
    candidates.add(shortJudged + " is " + value + " (" + thresholds + "). " + link);
    for (String candidate : candidates) {
      if (length(candidate) <= DESCRIPTION_LIMIT) {
        return candidate;
      }
    }
    String last = candidates.getLast();
    if (length(link) <= DESCRIPTION_LIMIT) {
      String head = last.substring(0, last.length() - link.length());
      int room = DESCRIPTION_LIMIT - length(link) - 2;
      if (room > 0) {
        return head.substring(0, Math.min(room, head.length())).strip() + "… " + link;
      }
    }
    return link.length() > DESCRIPTION_LIMIT ? link.substring(0, DESCRIPTION_LIMIT) : link;
  }

  static String valueText(Double value) {
    return value == null ? "no value" : "value " + number(value);
  }

  /** At most six significant digits, no trailing zeros, never an exponent for everyday values. */
  static String number(Double value) {
    if (value == null) {
      return "-";
    }
    if (value.isNaN() || value.isInfinite()) {
      return value.toString();
    }
    BigDecimal rounded =
        new BigDecimal(value).round(new MathContext(6)).stripTrailingZeros();
    return rounded.abs().compareTo(new BigDecimal("1e-6")) >= 0
            && rounded.abs().compareTo(new BigDecimal("1e12")) < 0
        ? rounded.toPlainString()
        : rounded.toString();
  }

  private static String instant(Instant at) {
    return at == null ? "an unknown time" : at.truncatedTo(ChronoUnit.SECONDS).toString();
  }

  private static String oneLine(String text) {
    return text.replaceAll("\\s+", " ").strip();
  }

  private static int length(String text) {
    return text.codePointCount(0, text.length());
  }

  private void warn(String message) {
    long now = System.currentTimeMillis();
    long last = lastWarnMillis.get();
    if ((last == Long.MIN_VALUE || now - last >= WARN_EVERY_MILLIS)
        && lastWarnMillis.compareAndSet(last, now)) {
      LOG.warn(message);
    } else {
      LOG.debug(message);
    }
  }
}
