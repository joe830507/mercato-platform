package io.github.joe830507.mercato.iam.internal.security;

import java.util.Optional;
import org.springframework.security.oauth2.jwt.JwtDecoder;

/**
 * Registry mapping trusted Keycloak issuer URIs to their dedicated {@link JwtDecoder}.
 */
public interface MercatoJwtDecoderRegistry {

    Optional<JwtDecoder> findDecoderForIssuer(String issuer);
}
