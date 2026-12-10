package eu.wohlben.qits.telemetry.api;

import eu.wohlben.qits.telemetry.dto.MetricRuleDto;
import eu.wohlben.qits.telemetry.dto.MetricRuleTransitionDto;
import eu.wohlben.qits.telemetry.dto.MetricRuleValueDto;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * Native-image reflection registration for every type Jackson writes on {@link
 * MetricRuleController}'s doors, as {@link ErrorIssueWireReflection} is for the error issues. A new
 * served type joins this list in the commit that adds it: {@code MetricRuleWireReflectionTest}
 * walks the controller's answers and fails naming any it misses.
 */
@RegisterForReflection(
    targets = {
      MetricRuleController.ListMetricRulesRequest.Response.class,
      MetricRuleController.GetMetricRuleRequest.Response.class,
      MetricRuleDto.class,
      MetricRuleTransitionDto.class,
      MetricRuleValueDto.class
    })
public final class MetricRuleWireReflection {

  private MetricRuleWireReflection() {}
}
