package eu.wohlben.qits.telemetry.dto;

import eu.wohlben.qits.telemetry.rules.RuleTransition;
import java.time.Instant;

/**
 * One state change of a rule ({@code getMetricRule}'s {@code transitions}): {@code from} is null
 * when the rule appeared, {@code value} the value the new state was judged on (null without one).
 */
public record MetricRuleTransitionDto(Instant at, String from, String to, Double value) {

  public static MetricRuleTransitionDto of(RuleTransition transition) {
    return new MetricRuleTransitionDto(
        transition.at(),
        transition.from() == null ? null : transition.from().name(),
        transition.to() == null ? null : transition.to().name(),
        transition.value());
  }
}
