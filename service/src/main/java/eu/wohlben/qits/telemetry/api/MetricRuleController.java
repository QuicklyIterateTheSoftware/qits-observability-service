package eu.wohlben.qits.telemetry.api;

import eu.wohlben.qits.telemetry.control.TelemetryClock;
import eu.wohlben.qits.telemetry.dto.MetricRuleDto;
import eu.wohlben.qits.telemetry.dto.MetricRuleTransitionDto;
import eu.wohlben.qits.telemetry.dto.MetricRuleValueDto;
import eu.wohlben.qits.telemetry.error.BadRequestException;
import eu.wohlben.qits.telemetry.error.NotFoundException;
import eu.wohlben.qits.telemetry.error.ServiceUnavailableException;
import eu.wohlben.qits.telemetry.rules.MetricRule;
import eu.wohlben.qits.telemetry.rules.RuleEvaluator;
import eu.wohlben.qits.telemetry.rules.RulePoint;
import eu.wohlben.qits.telemetry.rules.RuleState;
import eu.wohlben.qits.telemetry.rules.persistence.MetricRuleStore;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

/**
 * The metric rules (ticket qits-3215): list them, read one with its state changes and its graph.
 * Under {@code /observability/api/rules}. Read-only: rules come from releases, never from here.
 *
 * <p>Same roles as the telemetry reads. A process with no rules database ({@code %dev}) answers
 * 503.
 */
@Path("/rules")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:agent"})
public class MetricRuleController {

  /** How many state changes {@code getMetricRule} answers, newest first. */
  static final int TRANSITIONS = 50;

  /** How many steps {@code getMetricRule}'s graph has. */
  static final int STEPS = 60;

  @Inject MetricRuleStore store;
  @Inject TelemetryClock clock;

  public static record ListMetricRulesRequest() {
    @Schema(name = "ListMetricRulesResponse")
    public record Response(List<MetricRuleDto> rules) {}
  }

  public static record GetMetricRuleRequest() {
    @Schema(name = "GetMetricRuleResponse")
    public record Response(
        MetricRuleDto rule,
        List<MetricRuleTransitionDto> transitions,
        List<MetricRuleValueDto> points) {}
  }

  /**
   * Every rule matching the filters, what needs a person first: CRIT, WARN, NO_DATA, INVALID, then
   * OK; within a state the most recent change first. {@code project} is a project id, {@code
   * repositoryId} a repository id, {@code state} one of the five states (case-insensitive, 400
   * otherwise).
   */
  @GET
  @Operation(operationId = "listMetricRules")
  public ListMetricRulesRequest.Response list(
      @QueryParam("project") String project,
      @QueryParam("repositoryId") String repositoryId,
      @QueryParam("state") String state) {
    RuleState wanted = state(state);
    requireStore();
    List<MetricRuleDto> rules =
        store.list(emptyToNull(project), emptyToNull(repositoryId), wanted).stream()
            .sorted(ORDER)
            .map(MetricRuleDto::of)
            .toList();
    return new ListMetricRulesRequest.Response(rules);
  }

  /**
   * One rule, its latest {@value #TRANSITIONS} state changes (newest first) and its graph: the
   * aggregated value at {@value #STEPS} regular steps from its oldest persisted point to now, each
   * step evaluated over the window ending there. A rule that reads nothing (INVALID, or a repository
   * that deploys nothing) has no graph. 404 for a rule no repository declares.
   */
  @GET
  @Path("/{repositoryId}/{ruleId}")
  @Operation(operationId = "getMetricRule")
  public GetMetricRuleRequest.Response get(
      @PathParam("repositoryId") String repositoryId, @PathParam("ruleId") String ruleId) {
    requireStore();
    MetricRule rule =
        store
            .find(repositoryId, ruleId)
            .orElseThrow(
                () -> new NotFoundException("no metric rule " + repositoryId + "/" + ruleId));
    List<MetricRuleTransitionDto> transitions =
        store.transitions(repositoryId, ruleId, TRANSITIONS).stream()
            .map(MetricRuleTransitionDto::of)
            .toList();
    return new GetMetricRuleRequest.Response(
        MetricRuleDto.of(rule), transitions, graph(rule, clock.now()));
  }

  private List<MetricRuleValueDto> graph(MetricRule rule, Instant now) {
    if (!rule.live() || rule.definition().validate() != null) {
      return List.of();
    }
    Instant oldest =
        store.oldestPoint(rule.sourceKey(), rule.definition().metric()).orElse(null);
    if (oldest == null || !now.isAfter(oldest)) {
      return List.of();
    }
    Duration window = rule.definition().windowDuration();
    List<RulePoint> points =
        store.points(
            rule.sourceKey(),
            rule.definition().metric(),
            oldest.minus(window).minus(RuleEvaluator.margin(window)));
    return RuleEvaluator.steps(rule.definition(), points, oldest, now, STEPS).stream()
        .map(MetricRuleValueDto::of)
        .toList();
  }

  /** CRIT, WARN, NO_DATA, INVALID, OK; then the newest change first; then repository and id. */
  static final Comparator<MetricRule> ORDER =
      Comparator.comparingInt((MetricRule r) -> r.state().rank())
          .thenComparing(MetricRule::stateSince, Comparator.reverseOrder())
          .thenComparing(MetricRule::repositoryId)
          .thenComparing(MetricRule::ruleId);

  private void requireStore() {
    if (!store.active()) {
      throw new ServiceUnavailableException("this process has no metric-rule store");
    }
  }

  private static RuleState state(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return RuleState.valueOf(value.strip().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new BadRequestException("state must be OK, WARN, CRIT, NO_DATA or INVALID");
    }
  }

  private static String emptyToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }
}
