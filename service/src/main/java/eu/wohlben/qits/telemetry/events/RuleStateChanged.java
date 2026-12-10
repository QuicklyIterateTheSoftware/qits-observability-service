package eu.wohlben.qits.telemetry.events;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import java.time.Instant;
import java.util.UUID;

/**
 * <b>A metric rule's state changed</b> (ticket qits-3215): one per {@code rules/RuleTransition}
 * whose state actually moved, published by {@code control/RuleStateAnnouncer} once the rows that
 * record it have committed. The wire name is the simple class name.
 *
 * <ul>
 *   <li>{@code cause} {@code APPEARED}: a release declared the rule. {@code from} is absent (null),
 *       {@code to} its first state ({@code NO_DATA}, or {@code INVALID}).
 *   <li>{@code cause} {@code EVALUATED}: an evaluation, or a release that made the definition
 *       INVALID or the repository stop deploying, moved it from {@code from} to {@code to}.
 *   <li>{@code cause} {@code REMOVED}: a release no longer declares it. {@code to} is absent (null),
 *       {@code from} its last state; {@code version} is the release that dropped it.
 * </ul>
 *
 * <p>States are the {@code RuleState} names ({@code OK}, {@code WARN}, {@code CRIT}, {@code NO_DATA},
 * {@code INVALID}), as strings so the wire does not depend on the enum. {@code value} is what the
 * new state was judged on (a removal: the last value), absent when there was none. {@code at} is the
 * transition's instant, which is also {@code occurredAt}. {@code version} is the release the rule
 * was read from (a removal: the release that dropped it). The canonical payload drops a null, so an
 * absent field is a null one. No component may be called {@code name} or {@code signature}: those
 * are {@link QitsEvent}'s.
 */
public record RuleStateChanged(
    UUID eventId,
    Instant occurredAt,
    String repositoryId,
    String projectId,
    String repoName,
    String ruleId,
    String description,
    String from,
    String to,
    Double value,
    Instant at,
    String cause,
    String version)
    implements QitsEvent {

  public RuleStateChanged {
    if (eventId == null) {
      eventId = Ids.newId();
    }
  }
}
