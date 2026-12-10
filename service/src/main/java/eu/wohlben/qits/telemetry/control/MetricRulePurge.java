package eu.wohlben.qits.telemetry.control;

import eu.wohlben.qits.telemetry.rules.MetricRule;
import eu.wohlben.qits.telemetry.rules.MetricRules;
import eu.wohlben.qits.telemetry.rules.persistence.MetricRuleStore;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The retention of the rules' history (ticket qits-3215), every {@code
 * qits.observability.rules.purge-interval} (5 m; off in {@code %test}, which calls {@link #purge}).
 *
 * <p>Points are kept for the <b>longest window of any live rule plus a margin</b> of 10 %, at least
 * five minutes ({@link MetricRules#retention}) — derived, so nothing is configured twice — and the
 * points of a (bucket, metric) no live rule reads go at once, which is how a removed rule's series
 * leave. With no live rule nothing is kept. Transitions older than {@value #TRANSITION_RETENTION_KEY}
 * (P30D) go too; a removed rule's went with it.
 */
@ApplicationScoped
public class MetricRulePurge {

  static final String TRANSITION_RETENTION_KEY = "qits.observability.rules.transition-retention";

  private static final Logger LOG = Logger.getLogger(MetricRulePurge.class);

  @Inject MetricRuleStore store;
  @Inject TelemetryClock clock;

  @ConfigProperty(name = TRANSITION_RETENTION_KEY, defaultValue = "P30D")
  Duration transitionRetention;

  @Scheduled(
      identity = "metric-rule-purge",
      every = "${qits.observability.rules.purge-interval:5m}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void scheduled() {
    try {
      purge();
    } catch (RuntimeException e) {
      // WARN, never ERROR: this service's own ERROR logs feed its own issues.
      LOG.warnf("metric-rule purge failed: %s", e.toString());
    }
  }

  /** Purges now and answers how many points went; 0 when there is no rules database. */
  public int purge() {
    if (!store.active()) {
      return 0;
    }
    Instant now = clock.now();
    List<MetricRule> rules = store.rules();
    Map<String, Set<String>> read = new HashMap<>();
    for (MetricRule rule : rules) {
      if (rule.live()) {
        read.computeIfAbsent(rule.sourceKey(), k -> new HashSet<>())
            .add(rule.definition().metric());
      }
    }
    int purged = store.purgeUnread(read);
    Duration retention = MetricRules.retention(rules);
    if (retention != null) {
      purged += store.purgePointsBefore(now.minus(retention));
    }
    store.purgeTransitionsBefore(now.minus(transitionRetention));
    LOG.debugf("purged %d metric-rule points (retention %s)", purged, retention);
    return purged;
  }
}
