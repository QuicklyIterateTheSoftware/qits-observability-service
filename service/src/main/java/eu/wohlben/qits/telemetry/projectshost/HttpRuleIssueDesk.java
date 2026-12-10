package eu.wohlben.qits.telemetry.projectshost;

import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.telemetry.control.RuleIssueDesk;
import eu.wohlben.qits.telemetry.githost.ServiceBearer;
import io.quarkus.arc.lookup.LookupIfProperty;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.http.HttpClient;
import java.time.Duration;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * {@link RuleIssueDesk} over qits-projects-service (ticket qits-3215): {@link ProjectsIssueDoors} at
 * {@code qits.observability.projects.url}, under this service's own {@code qits} client bearer
 * ({@link ServiceBearer}, {@code qits:system}), through a JDK {@link HttpClient} wrapped by {@link
 * QitsHttpClients} so the call is traced and names its caller. Pacted in {@code
 * pacts/qits-observability-service_qits-projects-service.json}.
 *
 * <p>Present only with {@code qits.observability.projects.enabled=true} (the shipped default);
 * {@code %dev} and {@code %test} switch it off, which is the port's documented absent
 * configuration. The {@code HttpClient} is a bean field built in {@code @PostConstruct}, never a
 * class constant, for the native image (AGENTS.md).
 */
@ApplicationScoped
@LookupIfProperty(name = HttpRuleIssueDesk.ENABLED_KEY, stringValue = "true")
public class HttpRuleIssueDesk implements RuleIssueDesk {

  static final String ENABLED_KEY = "qits.observability.projects.enabled";

  @ConfigProperty(name = "qits.observability.projects.url")
  String url;

  @ConfigProperty(name = "qits.observability.projects.timeout", defaultValue = "5S")
  Duration timeout;

  @Inject QitsHttpClients clients;

  @Inject ServiceBearer bearer;

  private ProjectsIssueDoors doors;

  @PostConstruct
  void open() {
    HttpClient client =
        clients.wrap(
            HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
    doors = new ProjectsIssueDoors(url, bearer::token, client, timeout);
  }

  @Override
  public String open(String projectId, String title, String description) {
    return doors.open(projectId, title, description);
  }

  @Override
  public boolean comment(String qualifiedId, String body) {
    return doors.comment(qualifiedId, body);
  }

  @Override
  public boolean resolve(String qualifiedId, String reason) {
    return doors.resolve(qualifiedId, reason);
  }
}
