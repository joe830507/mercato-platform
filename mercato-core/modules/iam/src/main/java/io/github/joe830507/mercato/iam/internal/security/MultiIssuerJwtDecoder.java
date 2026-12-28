package io.github.joe830507.mercato.iam.internal.security;

import com.nimbusds.jwt.JWT;
import com.nimbusds.jwt.JWTParser;
import java.text.ParseException;
import java.util.Objects;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;

/**
 * Multi-issuer {@link JwtDecoder} that routes tokens strictly to the {@link JwtDecoder}
 * registered for their exact {@code iss} claim and rejects any untrusted issuer.
 */
public class MultiIssuerJwtDecoder implements JwtDecoder {

    private final MercatoJwtDecoderRegistry registry;

    public MultiIssuerJwtDecoder(MercatoJwtDecoderRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry must not be null");
    }

    @Override
    public Jwt decode(String token) throws JwtException {
        if (token == null || token.isBlank()) {
            throw new BadJwtException("Bearer token must not be blank");
        }
        String issuer = extractUnverifiedIssuer(token);
        JwtDecoder delegate = registry.findDecoderForIssuer(issuer)
                .orElseThrow(() -> new BadJwtException("Untrusted token issuer"));
        return delegate.decode(token);
    }

    private String extractUnverifiedIssuer(String token) {
        try {
            JWT parsed = JWTParser.parse(token);
            String issuer = parsed.getJWTClaimsSet().getIssuer();
            if (issuer == null || issuer.isBlank()) {
                throw new BadJwtException("Token is missing required iss claim");
            }
            return issuer;
        } catch (ParseException ex) {
            throw new BadJwtException("Malformed JWT", ex);
        }
    }
}
