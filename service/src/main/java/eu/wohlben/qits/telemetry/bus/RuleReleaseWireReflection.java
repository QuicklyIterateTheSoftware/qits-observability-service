package eu.wohlben.qits.telemetry.bus;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * Native-image registration for the payload {@link RuleReleaseSubscriber} decodes with Jackson.
 * Kept apart from {@code events/EventWireReflection}, which lists exactly what this service
 * publishes.
 */
@RegisterForReflection(targets = {RuleReleaseSubscriber.SoftwareReleasePayload.class})
public final class RuleReleaseWireReflection {

  private RuleReleaseWireReflection() {}
}
