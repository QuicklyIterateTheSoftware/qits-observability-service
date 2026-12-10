package eu.wohlben.qits.telemetry.control;

import eu.wohlben.qits.telemetry.rules.MetricRule;
import eu.wohlben.qits.telemetry.rules.RuleTransition;
import eu.wohlben.qits.telemetry.rules.persistence.MetricRuleStore;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Runs {@link RuleIssues} (ticket qits-3215): the {@link RuleTransitionListener} that keeps one work
 * ISSUE open per CRIT metric rule, through the {@link RuleIssueDesk} port.
 *
 * <p><b>Never on the caller's thread.</b> {@link #onTransitions} only notes what the transitions say
 * (a removed rule's issue, when a rule left CRIT) and wakes one daemon thread, which runs a pass —
 * so no call to qits-projects happens inside the evaluation's or the release listener's transaction,
 * and none on ingest. The thread also runs a pass every {@code
 * qits.observability.rules.issue-interval} (30s, the evaluation's), which is what retries a filing
 * or a resolve that failed. Nothing runs on its own in test mode: the suite calls {@link
 * #reconcile()}.
 *
 * <p><b>Without a desk</b> ({@code qits.observability.projects.enabled=false}, the {@code %dev} and
 * {@code %test} setting) or without a rules database ({@code %dev}), a pass does nothing and nothing
 * is remembered; the events and the rules are unaffected.
 */
@ApplicationScoped
public class RuleIssueReconciler implements RuleTransitionListener {

  private static final Logger LOG = Logger.getLogger(RuleIssueReconciler.class);

  @Inject MetricRuleStore store;

  @Inject Instance<RuleIssueDesk> desks;

  @ConfigProperty(name = "qits.observability.board-url")
  String boardUrl;

  @ConfigProperty(name = "qits.observability.rules.issue-interval", defaultValue = "30s")
  Duration interval;

  private final Semaphore wake = new Semaphore(0);

  private volatile RuleIssues issues;

  private volatile Thread ticker;

  void onStart(@Observes StartupEvent event) {
    if (LaunchMode.current() == LaunchMode.TEST || policy().isEmpty()) {
      return;
    }
    Thread thread =
        new Thread(
            () -> {
              while (!Thread.currentThread().isInterrupted()) {
                try {
                  reconcile();
                } catch (RuntimeException e) {
                  LOG.debugf("a metric rule issue pass failed: %s", e.toString());
                }
                try {
                  wake.tryAcquire(Math.max(1_000L, interval.toMillis()), TimeUnit.MILLISECONDS);
                  wake.drainPermits();
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  return;
                }
              }
            },
            "obs-rule-issues");
    thread.setDaemon(true);
    ticker = thread;
    thread.start();
  }

  @PreDestroy
  void shutdown() {
    Thread thread = ticker;
    if (thread != null) {
      thread.interrupt();
    }
  }

  @Override
  public void onTransitions(List<RuleTransition> transitions) {
    policy().ifPresent(policy -> policy.onTransitions(transitions));
    wake.release();
  }

  /** One pass; empty when there is no desk or no rules database. Public so the suite drives it. */
  public Optional<RuleIssues.Pass> reconcile() {
    if (!store.active()) {
      return Optional.empty();
    }
    return policy().map(RuleIssues::reconcile);
  }

  /** The policy, or empty without a desk; built once, so what it remembers lives as long as it. */
  Optional<RuleIssues> policy() {
    RuleIssues existing = issues;
    if (existing != null) {
      return Optional.of(existing);
    }
    if (!desks.isResolvable()) {
      return Optional.empty();
    }
    synchronized (this) {
      if (issues == null) {
        issues = new RuleIssues(desks.get(), new StoreBook(store), boardUrl);
      }
      return Optional.of(issues);
    }
  }

  /** The store as the policy's book: every call its own transaction. */
  private record StoreBook(MetricRuleStore store) implements RuleIssues.Book {
    @Override
    public List<MetricRule> rules() {
      return store.rules();
    }

    @Override
    public boolean setOpenIssue(String repositoryId, String ruleId, String qualifiedId) {
      return store.setOpenIssue(repositoryId, ruleId, qualifiedId);
    }
  }
}
