package eu.wohlben.qits.telemetry.dto;

import eu.wohlben.qits.telemetry.rules.RuleEvaluator;
import java.time.Instant;

/**
 * One step of a rule's graph ({@code getMetricRule}'s {@code points}): the rule's aggregation over
 * the window ending {@code at}, from the persisted points, and the {@code state} that value reads
 * as. {@code value} is null where there was nothing to aggregate.
 */
public record MetricRuleValueDto(Instant at, Double value, String state) {

  public static MetricRuleValueDto of(RuleEvaluator.Step step) {
    return new MetricRuleValueDto(step.at(), step.value(), step.state().name());
  }
}
