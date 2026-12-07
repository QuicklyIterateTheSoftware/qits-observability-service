package eu.wohlben.qits.telemetry.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.pact.consumer.ConsumerPact;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.Trigger;
import io.quarkus.oidc.OidcConfigurationMetadata;
import io.vertx.core.json.JsonObject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.interfaces.RSAPublicKey;
import org.jose4j.jwk.JsonWebKey;
import org.jose4j.jwk.JsonWebKeySet;
import org.jose4j.jwk.RsaJsonWebKey;
import org.junit.jupiter.api.Test;

/**
 * This service's pact with qits-idp-service (ticket qits-1149). quarkus-oidc's calls: the discovery
 * document, then the JWKS. The tenant is lazy ({@code jwks.resolve-early=false}), so the trigger is
 * the first authenticated request. With {@code tls: wildcard} (qits-3260) the gate of
 * qits-ingress-core adds the Basic grant, the token introspection and the session introspection,
 * run by {@code IngressIdpPactTest}.
 *
 * <p>Each row's call reads the answer the way quarkus-oidc does: the discovery document through
 * {@link OidcConfigurationMetadata}, the keys as a jose4j {@link JsonWebKeySet}.
 *
 * <p>{@code issuer} is bound EXACTLY, not by type: quarkus-oidc refuses every token whose {@code
 * iss} differs from it by one character.
 */
class IdpConsumerPactTest {

  static final String CONSUMER = "qits-observability-service";

  static final GoldenMasters IDP = GoldenMasters.of("qits-idp-service", "qits-idp");

  static final Trigger FIRST_BEARER = Trigger.operation("the first authenticated request");

  static final String STATE = "a published signing key";

  static final GoldenInteraction DISCOVERY =
      GoldenInteraction.of(FIRST_BEARER, STATE, "getOpenIdConfiguration")
          .consumes("issuer", "jwks_uri", "token_endpoint")
          .exact("issuer");

  static final GoldenInteraction JWKS =
      GoldenInteraction.of(FIRST_BEARER, STATE, "getJwks")
          .consumes("keys[].kid", "keys[].kty", "keys[].n", "keys[].e", "keys[].alg", "keys[].use");

  /**
   * The gate's calls (qits-ingress-core, qits-3260), made only with {@code tls: wildcard}, run by
   * {@code IngressIdpPactTest} through the library's own {@code IdpCalls}. A caller's Basic client
   * id and secret is relayed verbatim to {@code POST /idp/token}, with no audience.
   */
  static final GoldenInteraction GATE_GRANT =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's gate (a Basic client id and secret)"),
              "a service client with the system role",
              "issueToken")
          .header("Authorization", "{authorization}")
          .consumes("access_token");

  /** A {@code qits_tok_} value (`qits observe`), asked about with this service's own client. */
  static final GoldenInteraction GATE_INTROSPECT =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's gate (a qits_tok_ value)"),
              "a commissioned token",
              "introspectToken")
          .header("Authorization", "{authorization}")
          .consumes("accessToken", "expiresIn");

  /** idp's refusal of a deleted token: only the status is read. */
  static final GoldenInteraction GATE_INTROSPECT_REFUSED =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's gate (a deleted qits_tok_ value)"),
              "a commissioned token that was deleted",
              "introspectToken")
          .header("Authorization", "{authorization}");

  /** A browser's qits-session cookie on swagger-ui or the API document (the session paths). */
  static final GoldenInteraction GATE_SESSION =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's session gate (a qits-session cookie)"),
              "a signed-in person",
              "introspectSession")
          .header("Authorization", "{authorization}")
          .consumes("userId", "expiresAt");

  /** A cookie idp does not know: only the status is read. */
  static final GoldenInteraction GATE_SESSION_REFUSED =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's session gate (an unknown cookie)"),
              "no session with the given token",
              "introspectSession")
          .header("Authorization", "{authorization}");

  static final ConsumerPact PACT =
      ConsumerPact.of(
          CONSUMER,
          IDP,
          DISCOVERY,
          JWKS,
          GATE_GRANT,
          GATE_INTROSPECT,
          GATE_INTROSPECT_REFUSED,
          GATE_SESSION,
          GATE_SESSION_REFUSED);

  private static final HttpClient HTTP = HttpClient.newHttpClient();

  @Test
  void discoveryNamesTheIssuerAndTheKeyAddress() {
    PACT.run(
        DISCOVERY,
        (url, recorded) -> {
          OidcConfigurationMetadata metadata =
              new OidcConfigurationMetadata(
                  new JsonObject(get(url + "/idp/.well-known/openid-configuration")));
          String recordedIssuer = IDP.json(STATE, "getOpenIdConfiguration").path("issuer").asText();
          assertEquals(recordedIssuer, metadata.getIssuer());
          assertNotNull(metadata.getJsonWebKeySetUri());
          assertNotNull(metadata.getTokenUri());
        });
  }

  @Test
  void theKeysParseAsRsaSigningKeys() {
    PACT.run(
        JWKS,
        (url, recorded) -> {
          JsonWebKeySet set = new JsonWebKeySet(get(url + "/idp/jwks"));
          assertFalse(set.getJsonWebKeys().isEmpty(), "at least one key");
          for (JsonWebKey key : set.getJsonWebKeys()) {
            assertNotNull(key.getKeyId());
            assertEquals("sig", key.getUse());
            assertNotNull(key.getAlgorithm());
            assertTrue(key instanceof RsaJsonWebKey, "an RSA key");
            assertNotNull(((RsaJsonWebKey) key).getRsaPublicKey());
            assertTrue(key.getKey() instanceof RSAPublicKey);
          }
        });
  }

  @Test
  void everyInteractionCarriesBothReferences() {
    PACT.assertEveryInteractionCarriesBothReferences();
  }

  /** {@code pacts/qits-observability-service_qits-idp-service.json} is what the rows write. */
  @Test
  void theCommittedPactIsWhatTheRowsWrite() {
    PACT.compareOrWritePactFile();
  }

  private static String get(String url) throws Exception {
    HttpResponse<String> response =
        HTTP.send(
            HttpRequest.newBuilder(URI.create(url)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), url);
    return response.body();
  }
}
