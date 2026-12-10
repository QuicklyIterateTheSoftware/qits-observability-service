package eu.wohlben.qits.telemetry.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.pact.consumer.ConsumerPact;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.Trigger;
import eu.wohlben.qits.telemetry.control.RuleDeclarationSource;
import eu.wohlben.qits.telemetry.githost.GitHostBlobs;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * This service's pact with qits-githost-goservice (ticket qits-3215): the metric rules' read of a
 * repository's {@code .config/qits/} files at a released tag, {@code getBlob} by project and name,
 * made by {@code githost/GitHostRuleDeclarationSource} through {@link GitHostBlobs} on every new
 * {@code SoftwareRelease}.
 *
 * <p>The git host records no blob body (it is the file's raw bytes), so the 200 row binds the status
 * and the {@code Git-Commit-Sha} the rules record; the 404 row is "the file is not there", which is
 * no rules (or, for {@code deployments.yml}, a repository that deploys nothing). The recordings read
 * at {@code main}; the rev is a provider-state value, so the pact sends whichever the state names,
 * where production sends {@code refs%2Ftags%2F<version>}.
 */
class GitHostConsumerPactTest {

  static final String CONSUMER = "qits-observability-service";

  static final GoldenMasters GITHOST = GoldenMasters.of("qits-githost-goservice", "qits-githost");

  static final Trigger RELEASE = Trigger.event("SoftwareRelease");

  static final GoldenInteraction FILE =
      GoldenInteraction.of(RELEASE, "a repository declaring its deployments", "getBlob")
          .readsHeader(GitHostBlobs.COMMIT_SHA_HEADER);

  static final GoldenInteraction NO_FILE =
      GoldenInteraction.of(RELEASE, "a repository declaring no deployments", "getBlob");

  static final ConsumerPact PACT = ConsumerPact.of(CONSUMER, GITHOST, FILE, NO_FILE);

  /** The recordings' rev is a branch; the reader takes a version and spells the tag ref itself. */
  private static Optional<RuleDeclarationSource.Blob> read(String url, Map<String, String> params) {
    GitHostBlobs blobs =
        new GitHostBlobs(
            url, () -> Optional.of("a-service-token"), HttpClient.newHttpClient(),
            Duration.ofSeconds(5));
    return blobs.readAt(
        params.get("projectId"), params.get("repoName"), params.get("rev"), params.get("path"));
  }

  @Test
  void aDeclaredFileIsReadWithItsCommit() {
    PACT.run(
        FILE,
        (url, recorded) -> {
          Optional<RuleDeclarationSource.Blob> blob = read(url, recorded.params());
          assertTrue(blob.isPresent(), "the file is there");
          assertEquals(
              recorded.responseHeader(GitHostBlobs.COMMIT_SHA_HEADER), blob.get().commitSha());
        });
  }

  @Test
  void aMissingFileIsNoFile() {
    PACT.run(
        NO_FILE,
        (url, recorded) -> assertTrue(read(url, recorded.params()).isEmpty(), "a 404 is no file"));
  }

  @Test
  void everyInteractionCarriesBothReferences() {
    PACT.assertEveryInteractionCarriesBothReferences();
  }

  /** {@code pacts/qits-observability-service_qits-githost-goservice.json}. */
  @Test
  void theCommittedPactIsWhatTheRowsWrite() {
    PACT.compareOrWritePactFile();
  }
}
