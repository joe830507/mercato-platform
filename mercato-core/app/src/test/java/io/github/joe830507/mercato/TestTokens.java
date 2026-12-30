package io.github.joe830507.mercato;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.joe830507.mercato.iam.internal.security.IamSecurityConfiguration;
import io.github.joe830507.mercato.iam.internal.security.MercatoJwtDecoderRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/** Signs tokens for both realms and sends requests with them. Import {@link Decoders} to have them accepted. */
final class TestTokens {

    static final String BUYER_ISSUER = "https://auth.mercato.test/realms/mercato-buyer";
    static final String STAFF_ISSUER = "https://auth.mercato.test/realms/mercato-staff";

    private static final RSAKey KEY = generateKey();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private TestTokens() {
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Decoders {

        @Bean
        @Primary
        MercatoJwtDecoderRegistry testJwtDecoderRegistry(Clock clock) throws JOSEException {
            Map<String, JwtDecoder> decoders = Map.of(
                    BUYER_ISSUER, decoder(BUYER_ISSUER, "mercato-buyer", clock),
                    STAFF_ISSUER, decoder(STAFF_ISSUER, "mercato-staff", clock)
            );
            return issuer -> Optional.ofNullable(decoders.get(issuer));
        }

        private static JwtDecoder decoder(String issuer, String audience, Clock clock) throws JOSEException {
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(KEY.toRSAPublicKey()).build();
            decoder.setJwtValidator(IamSecurityConfiguration.buildTokenValidator(issuer, audience, clock));
            return decoder;
        }
    }

    static String buyer(String accountId, String... roles) {
        return sign(BUYER_ISSUER, "mercato-buyer", accountId, true, roles);
    }

    static String unverifiedBuyer(String accountId) {
        return sign(BUYER_ISSUER, "mercato-buyer", accountId, false, "BUYER");
    }

    static String staff(String accountId, String... roles) {
        return sign(STAFF_ISSUER, "mercato-staff", accountId, false, roles);
    }

    static HttpResponse<String> get(int port, String path, String token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    static HttpResponse<String> post(int port, String path, String token, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String sign(
            String issuer, String audience, String subject, boolean emailVerified, String... roles) {
        try {
            Instant now = Instant.now();
            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), new JWTClaimsSet.Builder()
                    .issuer(issuer)
                    .audience(audience)
                    .subject(subject)
                    .issueTime(Date.from(now))
                    .expirationTime(Date.from(now.plusSeconds(270)))
                    .claim("email", subject + "@example.invalid")
                    .claim("email_verified", emailVerified)
                    .claim("realm_access", Map.of("roles", List.of(roles)))
                    .build());
            jwt.sign(new RSASSASigner(KEY));
            return jwt.serialize();
        } catch (JOSEException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static RSAKey generateKey() {
        try {
            return new RSAKeyGenerator(2048).generate();
        } catch (JOSEException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
