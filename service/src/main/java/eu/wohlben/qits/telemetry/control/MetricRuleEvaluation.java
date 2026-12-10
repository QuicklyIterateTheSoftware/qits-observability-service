package eu.wohlben.qits.telemetry.control;

import eu.wohlben.qits.telemetry.rules.MetricRule;
import eu.wohlben.qits.telemetry.rules.MetricRules;
import eu.wohlben.qits.telemetry.rules.RuleEvaluation;
import eu.wohlben.qits.telemetry.rules.RuleEvaluator;
import eu.wohlben.qits.telemetry.rules.RulePoint;
import eu.wohlben.qits.telemetry.rules.RuleTransition;
import eu.wohlben.qits.telemetry.rules.persistence.MetricRuleStore;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jboss.logging.Logger;

/**
 * Evaluates every stored rule (ticket qits-3215) every {@code
 * qits.observability.rules.evaluate-interval} (30 s; {@code %test} switches it off and calls {@link
 * #evaluate}). The recorder's pending points are flushed first, so a run judges everything ingested
 * before it; then each rule is judged by {@link RuleEvaluator} over its bucket's persisted points of
 * its metric (window plus margin), and its row updated. A definition error is INVALID with that
 * error, a repository that deploys nothing NO_DATA.
 *
 * <p>The run answers its transitions and hands them to every {@link RuleTransitionListener} once
 * they are written — the seam pass 5 hooks the event and the work issue into. Each rule is written
 * in its own transaction, so one rule's failure costs only that rule.
 *
 * <p>With no rules database ({@code %dev}) there is nothing to evaluate, and nothing is.
 */
@ApplicationScoped
public class MetricRuleEvaluation {

  private static final Logger LOG = Logger.getLogger(MetricRuleEvaluation.class);

  private static final long WARN_EVERY_MILLIS = 60_000L;

  @Inject MetricRuleStore store;
  @Inject MetricRuleRecorder recorder;
  @Inject RuleTransitions transitions;
  @Inject TelemetryClock clock;

  private final AtomicLong lastWarnMillis = new AtomicLong(Long.MIN_VALUE);

  @Scheduled(
      identity = "metric-rule-evaluate",
      every = "${qits.observability.rules.evaluate-interval:30s}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void scheduled() {
    try {
      evaluate();
    } catch (RuntimeException e) {
      warn("metric-rule evaluation failed: " + e);
    }
  }

  /** One run over every rule; answers the transitions it wrote. */
  public List<RuleTransition> evaluate() {
    if (!store.active()) {
      return List.of();
    }
    recorder.flush();
    Instant now = clock.now();
    List<MetricRule> rules = store.rules();
    Map<String, List<RulePoint>> points = new HashMap<>();
    Map<String, Duration> reach = new HashMap<>();
    for (MetricRule rule : rules) {
      if (rule.live() && rule.definition().windowDuration() != null) {
        Duration window = rule.definition().windowDuration();
        reach.merge(
            key(rule), window.plus(RuleEvaluator.margin(window)),
            (a, b) -> a.compareTo(b) >= 0 ? a : b);
      }
    }
    List<RuleTransition> changed = new ArrayList<>();
    for (MetricRule rule : rules) {
      try {
        RuleEvaluation evaluation = evaluate(rule, now, points, reach);
        store.record(rule, evaluation, now).ifPresent(changed::add);
      } catch (RuntimeException e) {
        warn(
            "metric rule "
                + rule.repositoryId()
                + "/"
                + rule.ruleId()
                + " could not be evaluated: "
                + e);
      }
    }
    transitions.announce(changed);
    return changed;
  }

  private RuleEvaluation evaluate(
      MetricRule rule,
      Instant now,
      Map<String, List<RulePoint>> points,
      Map<String, Duration> reach) {
    if (rule.error() != null) {
      return RuleEvaluation.invalid(rule.error());
    }
    if (rule.application() == null) {
      return RuleEvaluation.noData(MetricRules.DEPLOYS_NOTHING);
    }
    String key = key(rule);
    List<RulePoint> series =
        points.computeIfAbsent(
            key,
            k ->
                store.points(
                    rule.sourceKey(), rule.definition().metric(), now.minus(reach.get(k))));
    return RuleEvaluator.evaluate(rule.definition(), series, now);
  }

  private static String key(MetricRule rule) {
    return rule.sourceKey() + "\n" + rule.definition().metric();
  }

  private void warn(String message) {
    long now = System.currentTimeMillis();
    long last = lastWarnMillis.get();
    if (last != Long.MIN_VALUE && now - last < WARN_EVERY_MILLIS) {
      return;
    }
    if (lastWarnMillis.compareAndSet(last, now)) {
      LOG.warn(message);
    }
  }
}
