package eu.wohlben.qits.telemetry.rules;

import java.time.Instant;

/**
 * One evaluation of one rule: its {@code state}, the aggregated {@code value} it was judged on (null
 * when there was none), whether the data covers less than the window ({@code warmingUp}) and how
 * far back it reaches ({@code coveredFrom}, null without data), and a one-line {@code note} for a
 * person where the state needs explaining (an INVALID's reason, a NO_DATA's cause).
 */
public record RuleEvaluation(
    RuleState state, Double value, boolean warmingUp, Instant coveredFrom, String note) {

  public static RuleEvaluation invalid(String reason) {
    return new RuleEvaluation(RuleState.INVALID, null, false, null, reason);
  }

  public static RuleEvaluation noData(String reason) {
    return new RuleEvaluation(RuleState.NO_DATA, null, false, null, reason);
  }
}
