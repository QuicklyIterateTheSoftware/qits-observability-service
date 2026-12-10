package eu.wohlben.qits.telemetry.rules;

/**
 * What a metric rule says about its series (ticket qits-3215). {@link #rank()} is the order the
 * rule list answers in: what needs a person first.
 *
 * <ul>
 *   <li>{@code OK} — the value is on the good side of both thresholds.
 *   <li>{@code WARN} / {@code CRIT} — it crossed the warn / crit threshold.
 *   <li>{@code NO_DATA} — nothing to judge: no matching point in the window, no observation a
 *       percentile could be read from, or a repository that deploys nothing. Never read as OK.
 *   <li>{@code INVALID} — the definition cannot be evaluated: malformed in the file, or an
 *       aggregation that does not fit the series' type. Never evaluated until a release fixes it.
 * </ul>
 */
public enum RuleState {
  OK(4),
  WARN(1),
  CRIT(0),
  NO_DATA(2),
  INVALID(3);

  private final int rank;

  RuleState(int rank) {
    this.rank = rank;
  }

  /** CRIT 0, WARN 1, NO_DATA 2, INVALID 3, OK 4. */
  public int rank() {
    return rank;
  }
}
