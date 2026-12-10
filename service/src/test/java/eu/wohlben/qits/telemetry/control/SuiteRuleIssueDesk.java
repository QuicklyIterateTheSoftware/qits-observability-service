package eu.wohlben.qits.telemetry.control;

import jakarta.inject.Singleton;

/**
 * The suite's {@link RuleIssueDesk} bean: {@code %test} switches {@code projectshost/HttpRuleIssueDesk}
 * off, and this stands in so {@code RuleIssuesFlowTest} can drive {@link RuleIssueReconciler} against
 * the real store. Nothing reconciles on its own in test mode, so no other test sees a call.
 * {@code @Singleton}, not {@code @ApplicationScoped}: the test reads the fake's public fields, which
 * a client proxy would answer from itself.
 */
@Singleton
public class SuiteRuleIssueDesk extends FakeRuleIssueDesk {}
