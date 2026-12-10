package eu.wohlben.qits.telemetry.control;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.eventstream.QitsEventBus;
import eu.wohlben.qits.telemetry.events.RuleStateChanged;
import eu.wohlben.qits.telemetry.rules.RuleState;
import eu.wohlben.qits.telemetry.rules.RuleTransition;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionSynchronizationRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jboss.logging.Logger;

/**
 * Announces every metric rule's change of state on qits-events (ticket qits-3215): one {@link
 * RuleStateChanged} per {@link RuleTransition} whose state actually moved ({@code from != to}; an
 * appearance has {@code from} null, a removal {@code to} null, so both count).
 *
 * <p><b>Published after the rows committed.</b> {@link RuleTransitions} hands the transitions over
 * only once the store wrote them in transactions of their own ({@code MetricRuleEvaluation} writes
 * each rule in its own, {@code RuleReleases} every store call {@code requiringNew}), so a rollback
 * can no longer take the rows back and the event is safe to send. The release path still runs
 * inside the bus listener's claim transaction on the eventstream datasource, though, and a publish
 * there would attempt its PUT while that transaction holds the frame: when a transaction is active
 * the events are registered with it and published once it completes — whatever its outcome, since
 * the rule rows they announce are already committed either way. With none active they go at once.
 *
 * <p><b>Never throws, and never logs at ERROR</b> (this service's own ERROR logs feed its own
 * issues): the bus does not throw, and a failure past it is logged at DEBUG.
 */
@ApplicationScoped
public class RuleStateAnnouncer implements RuleTransitionListener {

  private static final Logger LOG = Logger.getLogger(RuleStateAnnouncer.class);

  @Inject QitsEventBus bus;

  @Inject TransactionSynchronizationRegistry transactions;

  @Override
  public void onTransitions(List<RuleTransition> transitions) {
    List<QitsEvent> events = events(transitions);
    if (events.isEmpty()) {
      return;
    }
    if (inTransaction()) {
      transactions.registerInterposedSynchronization(
          new Synchronization() {
            @Override
            public void beforeCompletion() {}

            @Override
            public void afterCompletion(int status) {
              events.forEach(RuleStateAnnouncer.this::publishQuietly);
            }
          });
      return;
    }
    events.forEach(this::publishQuietly);
  }

  /** The events a run's transitions announce, in order: one per transition that changed state. */
  static List<QitsEvent> events(List<RuleTransition> transitions) {
    List<QitsEvent> events = new ArrayList<>();
    for (RuleTransition transition : transitions) {
      if (Objects.equals(transition.from(), transition.to())) {
        continue;
      }
      events.add(
          new RuleStateChanged(
              null,
              transition.at(),
              transition.repositoryId(),
              transition.projectId(),
              transition.repoName(),
              transition.ruleId(),
              transition.description(),
              name(transition.from()),
              name(transition.to()),
              transition.value(),
              transition.at(),
              transition.cause().name(),
              transition.version()));
    }
    return events;
  }

  private boolean inTransaction() {
    try {
      return transactions.getTransactionKey() != null;
    } catch (RuntimeException e) {
      return false;
    }
  }

  private static String name(RuleState state) {
    return state == null ? null : state.name();
  }

  private void publishQuietly(QitsEvent event) {
    try {
      bus.publish(event);
    } catch (RuntimeException e) {
      LOG.debugf(e, "%s %s was not published", event.signature(), event.eventId());
    }
  }
}
