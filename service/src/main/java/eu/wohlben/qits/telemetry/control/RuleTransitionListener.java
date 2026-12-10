package eu.wohlben.qits.telemetry.control;

import eu.wohlben.qits.telemetry.rules.RuleTransition;
import java.util.List;

/**
 * The seam a rule's change is announced through (ticket qits-3215): every {@code
 * @ApplicationScoped} implementation is handed the transitions of each evaluation run ({@code
 * MetricRuleEvaluation.evaluate}) and of each release that changed a repository's rule set ({@code
 * RuleReleases.handle}: appearances and removals), <b>after</b> the rows that record them have
 * committed. None is shipped yet; pass 5 adds the {@code RuleStateChanged} event and the work
 * ISSUE (open on entering CRIT, resolve on leaving it or on {@link
 * RuleTransition.Cause#REMOVED}), storing the issue through {@code MetricRuleStore.setOpenIssue}.
 *
 * <p>Called on the evaluating (or the releasing) thread. An implementation must not throw: a
 * throw is logged at WARN and the other listeners still run, and the transitions are not offered
 * again.
 */
public interface RuleTransitionListener {

  /** The run's transitions, never empty. */
  void onTransitions(List<RuleTransition> transitions);
}
