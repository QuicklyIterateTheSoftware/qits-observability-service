package eu.wohlben.qits.telemetry.githost;

import io.quarkus.oidc.client.NamedOidcClient;
import io.quarkus.oidc.client.OidcClient;
import io.quarkus.oidc.client.runtime.TokensHelper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * This service's machine bearer (ticket qits-3215): a token minted from its own {@code qits} OIDC
 * client ({@code quarkus.oidc-client.qits}, {@code qits:system}), shared by every outbound call that
 * carries one — {@link GitHostRuleDeclarationSource}'s blob reads and {@code
 * projectshost/HttpRuleIssueDesk}'s issue doors. The qits-deployments {@code githost/GitHostBearer}
 * shape. Empty when the client is off ({@code %dev}, {@code %test}) or the mint fails, which the
 * caller turns into a refused call.
 */
@ApplicationScoped
public class ServiceBearer {

  private static final Logger LOG = Logger.getLogger(ServiceBearer.class);

  private static final Duration MINT_TIMEOUT = Duration.ofSeconds(5);

  @ConfigProperty(name = "quarkus.oidc-client.qits.client-enabled", defaultValue = "false")
  boolean enabled;

  @Inject
  @NamedOidcClient("qits")
  OidcClient qits;

  private final TokensHelper tokens = new TokensHelper();

  /** The bearer, or empty when the client is off or could not mint one (logged at WARN). */
  public Optional<String> token() {
    if (!enabled) {
      return Optional.empty();
    }
    try {
      return Optional.ofNullable(
          tokens.getTokens(qits).await().atMost(MINT_TIMEOUT).getAccessToken());
    } catch (RuntimeException e) {
      LOG.warnf("the `qits` oidc client could not mint a token: %s", e.toString());
      return Optional.empty();
    }
  }
}
