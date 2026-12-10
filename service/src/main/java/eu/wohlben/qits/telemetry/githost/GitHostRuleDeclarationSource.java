package eu.wohlben.qits.telemetry.githost;

import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.telemetry.control.RuleDeclarationSource;
import io.quarkus.arc.lookup.LookupIfProperty;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * {@link RuleDeclarationSource} over qits-githost-goservice (ticket qits-3215), written like
 * qits-deployments' {@code githost/GitHostSpecSource}: the public name-addressed blob route at the
 * released tag, under this service's own {@code qits} client bearer ({@link ServiceBearer}, {@code
 * qits:system}), through a JDK {@link HttpClient} wrapped by {@link QitsHttpClients} so the call is
 * traced and names its caller. Pacted in {@code pacts/qits-observability-service_qits-githost-goservice.json}.
 *
 * <p>Present only with {@code qits.observability.githost.enabled=true} (the shipped default); {@code
 * %dev} and {@code %test} switch it off, which is the port's documented absent configuration. The
 * {@code HttpClient} is a bean field built in {@code @PostConstruct}, never a class constant, for
 * the native image (AGENTS.md).
 */
@ApplicationScoped
@LookupIfProperty(name = GitHostRuleDeclarationSource.ENABLED_KEY, stringValue = "true")
public class GitHostRuleDeclarationSource implements RuleDeclarationSource {

  static final String ENABLED_KEY = "qits.observability.githost.enabled";

  @ConfigProperty(name = "qits.observability.githost.url")
  String url;

  @ConfigProperty(name = "qits.observability.githost.timeout", defaultValue = "10S")
  Duration timeout;

  @Inject QitsHttpClients clients;

  @Inject ServiceBearer bearer;

  private GitHostBlobs blobs;

  @PostConstruct
  void open() {
    HttpClient client =
        clients.wrap(
            HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
    blobs = new GitHostBlobs(url, bearer::token, client, timeout);
  }

  @Override
  public Optional<Blob> read(String projectId, String repoName, String version, String path) {
    return blobs.read(projectId, repoName, version, path);
  }
}
