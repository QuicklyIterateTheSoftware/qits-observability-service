package eu.wohlben.qits.telemetry.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.pact.consumer.ConsumerPact;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.Trigger;
import eu.wohlben.qits.telemetry.projectshost.ProjectsIssueDoors;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * This service's pact with qits-projects-service (ticket qits-3215): the work ISSUE a CRIT metric
 * rule files ({@code createWork}), the comment it gets on leaving CRIT ({@code addWorkComment}) and
 * its one-line resolve ({@code setWorkStatus}), made by {@code projectshost/HttpRuleIssueDesk}
 * through {@link ProjectsIssueDoors} on {@code control/RuleIssueReconciler}'s pass.
 *
 * <p>The rows replay qits-projects' own recordings (pinned at the version qits-deployments pins),
 * so the bodies are the recorded ones. Two of those are not the rules' own: the one ISSUE create
 * qits-projects records is qits-deployments' held-deploy issue, which carries a {@code relatedTo}
 * the rules never send (so this row sends the recorded one through {@link
 * ProjectsIssueDoors#open(String, String, String, String)}), and the one comment it records is on a
 * ticket. The doors themselves are the same ones the rules call — {@code createWork} admits {@code
 * qits:system} for an ISSUE, the comment door any archetype — so the provider verifies what the
 * rules depend on. A recording of an unrelated ISSUE and of a comment on an issue would make the rows
 * exact; they are qits-projects' to add.
 */
class ProjectsConsumerPactTest {

  static final String CONSUMER = "qits-observability-service";

  static final GoldenMasters PROJECTS = GoldenMasters.of("qits-projects-service", "qits-projects");

  static final Trigger PASS = Trigger.schedule("the metric rule issue pass");

  static final GoldenInteraction OPEN =
      GoldenInteraction.of(PASS, "a released request whose deploy is held for a ticket", "createWork")
          .consumes("qualifiedId");

  static final GoldenInteraction COMMENT =
      GoldenInteraction.of(PASS, "a ticket with a comment", "addWorkComment");

  static final GoldenInteraction RESOLVE =
      GoldenInteraction.of(PASS, "a project with an open issue", "setWorkStatus");

  static final ConsumerPact PACT = ConsumerPact.of(CONSUMER, PROJECTS, OPEN, COMMENT, RESOLVE);

  private static ProjectsIssueDoors doors(String url) {
    return new ProjectsIssueDoors(
        url + "/projects/api",
        () -> Optional.of("a-service-token"),
        HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(),
        Duration.ofSeconds(5));
  }

  @Test
  void anIssueIsFiledAndItsQualifiedIdRead() {
    PACT.run(
        OPEN,
        (url, recorded) -> {
          JsonNode body = recorded.body();
          String issue =
              doors(url)
                  .open(
                      recorded.params().get("projectId"),
                      body.path("title").asText(),
                      body.path("description").asText(),
                      recorded.params().get("qualifiedId"));
          assertTrue(issue != null && !issue.isBlank(), "qualifiedId");
        });
  }

  @Test
  void theIssueIsCommentedOn() {
    PACT.run(
        COMMENT,
        (url, recorded) ->
            assertTrue(
                doors(url)
                    .comment(
                        recorded.params().get("qualifiedId"),
                        recorded.body().path("body").asText()),
                "a 200 is a comment written"));
  }

  @Test
  void theIssueIsResolvedWithAOneLineReason() {
    PACT.run(
        RESOLVE,
        (url, recorded) -> {
          String reason = recorded.body().path("reason").asText();
          assertEquals(1, reason.lines().count(), "a platform service's reason is one line");
          assertTrue(
              doors(url).resolve(recorded.params().get("qualifiedId"), reason),
              "a 200 is a resolve");
        });
  }

  @Test
  void everyInteractionCarriesBothReferences() {
    PACT.assertEveryInteractionCarriesBothReferences();
  }

  /** {@code pacts/qits-observability-service_qits-projects-service.json}. */
  @Test
  void theCommittedPactIsWhatTheRowsWrite() {
    PACT.compareOrWritePactFile();
  }
}
