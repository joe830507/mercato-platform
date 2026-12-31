package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.joe830507.mercato.iam.internal.security.IamSecurityConfiguration;
import io.github.joe830507.mercato.iam.internal.security.MercatoJwtDecoderRegistry;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Pins the HTTP status every endpoint returns to every kind of caller. The expected values were recorded
 * against the role-based ({@code hasRole}) checks. The only intended change since then is that {@code OPERATOR}
 * can no longer read the audit log (D15).
 */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.opentelemetry.logging.export.otlp.enabled=false",
                "mercato.security.buyer.issuer-uri=" + EndpointAuthorizationMatrixIntegrationTest.BUYER_REALM,
                "mercato.security.staff.issuer-uri=" + EndpointAuthorizationMatrixIntegrationTest.STAFF_REALM
        }
)
class EndpointAuthorizationMatrixIntegrationTest {

    static final String BUYER_REALM = "https://auth.mercato.test/realms/mercato-buyer";
    static final String STAFF_REALM = "https://auth.mercato.test/realms/mercato-staff";

    private static final KeyPair KEY_PAIR = generateRsaKeyPair();

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestDecoderConfiguration {

        @Bean
        @Primary
        MercatoJwtDecoderRegistry testJwtDecoderRegistry(Clock clock) {
            Map<String, JwtDecoder> decoders = Map.of(
                    BUYER_REALM, decoder(BUYER_REALM, "mercato-buyer", clock),
                    STAFF_REALM, decoder(STAFF_REALM, "mercato-staff", clock)
            );
            return issuer -> Optional.ofNullable(decoders.get(issuer));
        }

        private static JwtDecoder decoder(String issuer, String audience, Clock clock) {
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey((RSAPublicKey) KEY_PAIR.getPublic()).build();
            decoder.setJwtValidator(IamSecurityConfiguration.buildTokenValidator(issuer, audience, clock));
            return decoder;
        }
    }

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @Autowired
    private Clock clock;

    /** {@code noRole} covers tokens without a usable role, including roles that belong to the other realm. */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', textBlock = """
            # method | path                                                               | anonymous | buyer | operator | admin | noRole
            GET      | /actuator/health                                                   | 200       | 200   | 200      | 200   | 200
            HEAD     | /actuator/health                                                   | 200       | 200   | 200      | 200   | 200
            OPTIONS  | /actuator/health                                                   | 401       | 403   | 403      | 403   | 403
            POST     | /actuator/health                                                   | 401       | 403   | 403      | 403   | 403
            GET      | /actuator/info                                                     | 401       | 403   | 403      | 403   | 403
            GET      | /v3/api-docs                                                       | 401       | 403   | 403      | 403   | 403
            GET      | /api/unconfigured                                                  | 401       | 403   | 403      | 403   | 403
            GET      | /api/v1/products/categories                                        | 200       | 200   | 200      | 200   | 200
            GET      | /api/v1/products/01890000-0000-7000-8000-000000000001              | 404       | 404   | 404      | 404   | 404
            GET      | /api/v1/search/products                                            | 200       | 200   | 200      | 200   | 200
            HEAD     | /api/v1/search/products                                            | 200       | 200   | 200      | 200   | 200
            OPTIONS  | /api/v1/search/products                                            | 401       | 200   | 403      | 403   | 403
            HEAD     | /api/v1/products/categories                                        | 200       | 200   | 200      | 200   | 200
            POST     | /api/v1/products/categories                                        | 401       | 405   | 403      | 403   | 403
            GET      | /api/v1/inventory/availability?skuIds=sku_unknown                  | 200       | 200   | 200      | 200   | 200
            HEAD     | /api/v1/inventory/availability?skuIds=sku_unknown                  | 200       | 200   | 200      | 200   | 200
            OPTIONS  | /api/v1/inventory/availability                                     | 401       | 200   | 403      | 403   | 403
            HEAD     | /api/v1/inventory/unknown                                          | 401       | 404   | 403      | 403   | 403
            POST     | /api/v1/inventory/availability                                     | 401       | 405   | 403      | 403   | 403
            GET      | /api/v1/inventory/unknown                                          | 401       | 404   | 403      | 403   | 403
            GET      | /api/v1/me                                                         | 401       | 200   | 403      | 403   | 403
            HEAD     | /api/v1/me                                                         | 401       | 200   | 403      | 403   | 403
            HEAD     | /api/v1/buyers/caller/profile                                      | 401       | 200   | 403      | 403   | 403
            POST     | /api/v1/me                                                         | 401       | 405   | 403      | 403   | 403
            GET      | /api/v1/buyers/caller/profile                                      | 401       | 200   | 403      | 403   | 403
            GET      | /api/v1/buyers/someone-else/profile                                | 401       | 404   | 403      | 403   | 403
            GET      | /api/v1/unknown                                                    | 401       | 404   | 403      | 403   | 403
            GET      | /api/v1/admin/audit-logs                                           | 401       | 403   | 403      | 200   | 403
            HEAD     | /api/v1/admin/audit-logs                                           | 401       | 403   | 403      | 200   | 403
            GET      | /error                                                             | 401       | 403   | 403      | 403   | 403
            HEAD     | /error                                                             | 401       | 403   | 403      | 403   | 403
            HEAD     | /actuator/info                                                     | 401       | 403   | 403      | 403   | 403
            HEAD     | /api/v1/admin/me                                                   | 401       | 403   | 200      | 200   | 403
            POST     | /api/v1/admin/audit-logs                                           | 401       | 403   | 405      | 405   | 403
            GET      | /api/v1/admin/me                                                   | 401       | 403   | 200      | 200   | 403
            GET      | /api/v1/admin/unknown                                              | 401       | 403   | 404      | 404   | 403
            GET      | /api/v1/admin/outbox/events?status=FAILED                          | 401       | 403   | 200      | 200   | 403
            HEAD     | /api/v1/admin/outbox/events?status=FAILED                          | 401       | 403   | 403      | 200   | 403
            POST     | /api/v1/admin/outbox/events                                        | 401       | 403   | 403      | 405   | 403
            GET      | /api/v1/admin/outbox/unknown                                       | 401       | 403   | 403      | 404   | 403
            POST     | /api/v1/admin/outbox/01890000-0000-7000-8000-000000000001/replay   | 401       | 403   | 403      | 404   | 403
            """)
    void everyCallerGetsTheSameStatusAsBefore(
            String method, String path, int anonymous, int buyer, int operator, int admin, int noRole
    ) throws Exception {
        Map<String, Integer> expected = new LinkedHashMap<>();
        Map<String, Integer> actual = new LinkedHashMap<>();
        record Caller(String name, String token, int expectedStatus) {
        }
        for (Caller caller : List.of(
                new Caller("anonymous", null, anonymous),
                new Caller("buyer", buyerToken("BUYER"), buyer),
                new Caller("buyer claiming staff roles", buyerToken("BUYER", "ADMIN", "OPERATOR"), buyer),
                new Caller("operator", staffToken("OPERATOR"), operator),
                new Caller("operator claiming BUYER", staffToken("OPERATOR", "BUYER"), operator),
                new Caller("admin", staffToken("ADMIN"), admin),
                new Caller("admin and operator", staffToken("ADMIN", "OPERATOR"), admin),
                new Caller("buyer realm, no role", buyerToken(), noRole),
                new Caller("buyer realm, only staff roles", buyerToken("ADMIN", "OPERATOR"), noRole),
                new Caller("staff realm, no role", staffToken(), noRole),
                new Caller("staff realm, only BUYER", staffToken("BUYER"), noRole),
                new Caller("staff realm, new role names", staffToken("SUPER_ADMIN", "OPS_ADMIN"), noRole)
        )) {
            expected.put(caller.name(), caller.expectedStatus());
            actual.put(caller.name(), status(method, path, caller.token()));
        }
        assertThat(actual).isEqualTo(expected);
    }

    private int status(String method, String path, String token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return httpClient.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private String buyerToken(String... roles) throws Exception {
        return token(BUYER_REALM, "mercato-buyer", roles);
    }

    private String staffToken(String... roles) throws Exception {
        return token(STAFF_REALM, "mercato-staff", roles);
    }

    private String token(String issuer, String audience, String... roles) throws Exception {
        Instant now = clock.instant();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), new JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(audience)
                .subject("caller")
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300)))
                .claim("realm_access", Map.of("roles", List.of(roles)))
                .build());
        jwt.sign(new RSASSASigner(KEY_PAIR.getPrivate()));
        return jwt.serialize();
    }

    private static KeyPair generateRsaKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("RSA is required", ex);
        }
    }
}
