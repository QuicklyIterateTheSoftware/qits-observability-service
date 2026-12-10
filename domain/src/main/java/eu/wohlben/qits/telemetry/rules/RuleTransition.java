package eu.wohlben.qits.telemetry.rules;

import java.time.Instant;

/**
 * One change of one rule, as an evaluation run or a release reports it — the seam ticket qits-3215's
 * pass 5 (the {@code RuleStateChanged} event, the work ISSUE) hooks into.
 *
 * <ul>
 *   <li>{@link Cause#APPEARED}: a release declared the rule; {@code from} is null, {@code to} its
 *       first state.
 *   <li>{@link Cause#EVALUATED}: an evaluation changed its state from {@code from} to {@code to}.
 *   <li>{@link Cause#REMOVED}: a release no longer declares it; {@code from} is its last state,
 *       {@code to} null, {@code version} the release that dropped it and {@code openIssue} the issue
 *       it still held, so a listener can resolve it ("rule removed in &lt;version&gt;").
 * </ul>
 *
 * <p>{@code value} is the value the new state was judged on (for a removal, the last one).
 */
public record RuleTransition(
    String repositoryId,
    String projectId,
    String repoName,
    String ruleId,
    RuleState from,
    RuleState to,
    Double value,
    Instant at,
    Cause cause,
    String version,
    String openIssue) {

  /** Why the rule changed. */
  public enum Cause {
    APPEARED,
    EVALUATED,
    REMOVED
  }
}
