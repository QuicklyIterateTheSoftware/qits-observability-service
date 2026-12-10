package eu.wohlben.qits.telemetry.control;

/**
 * The seam to qits-projects' issue doors (ticket qits-3215), which {@link RuleIssues} uses to put a
 * CRIT metric rule on the board: {@code POST /projects/api/work} files an ISSUE, {@code POST
 * /projects/api/work/{qualifiedId}/comments} says when and at what value the rule left CRIT, and
 * {@code POST /projects/api/work/{qualifiedId}/status} resolves it with a one-line reason — all with
 * this service's own {@code qits} client bearer ({@code qits:system}, which the three doors admit
 * for an issue). Its implementation is {@code projectshost/HttpRuleIssueDesk}.
 *
 * <p><b>Absent is supported</b>: with {@code qits.observability.projects.enabled=false} (the {@code
 * %dev} and {@code %test} setting) there is no desk, no issue is filed or resolved, and the rules,
 * their transitions and the {@code RuleStateChanged} events are unaffected.
 *
 * <p>Every call throws {@link Failure} when qits-projects could not be reached or answered what its
 * door does not promise; {@link RuleIssues} tries again on its next pass.
 */
public interface RuleIssueDesk {

  /** Files an OPEN issue in the project (by id) and answers its qualified id. */
  String open(String projectId, String title, String description);

  /** Adds a remark to the issue's thread; false when qits-projects knows no such issue (404). */
  boolean comment(String qualifiedId, String body);

  /**
   * Moves the issue to RESOLVED with a one-line reason; false when it is gone (404) or can no longer
   * be resolved (409: a person resolved it, or made it obsolete, first).
   */
  boolean resolve(String qualifiedId, String reason);

  /** qits-projects could not be reached, or did not answer as its door promises. */
  class Failure extends RuntimeException {
    public Failure(String message) {
      super(message);
    }

    public Failure(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
