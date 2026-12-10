package eu.wohlben.qits.telemetry.rules;

import java.time.Duration;
import java.util.Collection;

/** The rules' shared words and the retention arithmetic (ticket qits-3215). */
public final class MetricRules {

  /** The note of every rule of a repository that releases no {@code deployments.yml}. */
  public static final String DEPLOYS_NOTHING = "repository deploys nothing";

  /** The note of a rule a release just declared, until the first evaluation judges it. */
  public static final String NOT_EVALUATED = "not evaluated yet";

  private MetricRules() {}

  /**
   * How long points are kept: the longest window of any live rule plus {@link
   * RuleEvaluator#margin}, or null when no rule is live (then nothing needs keeping).
   */
  public static Duration retention(Collection<MetricRule> rules) {
    Duration longest = null;
    for (MetricRule rule : rules) {
      if (!rule.live()) {
        continue;
      }
      Duration window = rule.definition().windowDuration();
      if (window != null && (longest == null || window.compareTo(longest) > 0)) {
        longest = window;
      }
    }
    return longest == null ? null : longest.plus(RuleEvaluator.margin(longest));
  }
}
