package io.github.joe830507.mercato.iam.internal.security;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.api.MercatoRole;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.MDC;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * Converts a verified {@link Jwt} into a {@link JwtAuthenticationToken} with issuer-scoped roles
 * and the permissions they stand for. Only permissions become authorities, so {@code hasRole} never matches.
 * When permissions come from the database the token grants nothing: {@link AccountAuthorizationFilter} adds them.
 *
 * <p>Critical isolation invariant:
 * <ul>
 *     <li>Tokens issued by {@code mercato-buyer} can ONLY receive the {@code BUYER} role.
 *         Even if a buyer token contains forged {@code ADMIN} or {@code OPERATOR} claims,
 *         those roles are strictly stripped.</li>
 *     <li>Tokens issued by {@code mercato-staff} can ONLY receive the {@code ADMIN} and/or
 *         {@code OPERATOR} roles. Any {@code BUYER} claim is strictly stripped.</li>
 * </ul>
 */
public class MercatoJwtAuthenticationConverter implements Converter<Jwt, AbstractAuthenticationToken> {

    private final IamSecurityProperties properties;

    public MercatoJwtAuthenticationConverter(IamSecurityProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
        Objects.requireNonNull(jwt, "jwt must not be null");
        String issuer = jwt.getIssuer() != null ? jwt.getIssuer().toString() : null;
        if (issuer == null || issuer.isBlank()) {
            throw new BadJwtException("Verified JWT is missing iss claim");
        }
        String subject = jwt.getSubject();
        if (subject == null || subject.isBlank() || containsUnsafeSubjectChars(subject)) {
            throw new InvalidBearerTokenException("Verified JWT has missing or invalid sub claim");
        }

        ActorRealm realm = resolveRealm(issuer);
        Set<String> rawRoles = properties.getAuthorizationSource() == AuthorizationSource.DATABASE
                ? Set.of()
                : extractRoles(jwt, properties.getRoleClaimPath());
        Set<MercatoRole> allowedRoles = mapIssuerScopedRoles(realm, rawRoles);

        Set<String> permissions = TokenRolePermissions.of(allowedRoles);
        Collection<GrantedAuthority> authorities = permissions.stream()
                .map(SimpleGrantedAuthority::new)
                .collect(Collectors.toUnmodifiableSet());

        String correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
        if (correlationId == null || correlationId.isBlank()) {
            correlationId = "req_unknown";
        }
        String traceId = currentTraceId();

        AuthenticatedActor actor = new AuthenticatedActor(
                subject,
                realm,
                allowedRoles,
                permissions,
                correlationId,
                traceId
        );

        JwtAuthenticationToken authentication = new JwtAuthenticationToken(jwt, authorities, subject);
        authentication.setDetails(actor);
        return authentication;
    }

    private ActorRealm resolveRealm(String issuer) {
        if (issuer.equals(properties.getBuyer().getIssuerUri())) {
            return ActorRealm.BUYER;
        }
        if (issuer.equals(properties.getStaff().getIssuerUri())) {
            return ActorRealm.STAFF;
        }
        throw new BadJwtException("Untrusted token issuer");
    }

    private Set<MercatoRole> mapIssuerScopedRoles(ActorRealm realm, Set<String> rawRoles) {
        EnumSet<MercatoRole> mapped = EnumSet.noneOf(MercatoRole.class);
        if (realm == ActorRealm.BUYER) {
            if (rawRoles.contains(MercatoRole.BUYER.roleName())) {
                mapped.add(MercatoRole.BUYER);
            }
        } else if (realm == ActorRealm.STAFF) {
            if (rawRoles.contains(MercatoRole.ADMIN.roleName())) {
                mapped.add(MercatoRole.ADMIN);
            }
            if (rawRoles.contains(MercatoRole.OPERATOR.roleName())) {
                mapped.add(MercatoRole.OPERATOR);
            }
        }
        return Collections.unmodifiableSet(mapped);
    }

    @SuppressWarnings("unchecked")
    private Set<String> extractRoles(Jwt jwt, String claimPath) {
        String path = (claimPath == null || claimPath.isBlank()) ? "realm_access.roles" : claimPath;
        String[] segments = path.split("\\.");
        Object current = jwt.getClaims();
        for (String segment : segments) {
            if (current instanceof Map<?, ?> map) {
                current = map.get(segment);
            } else {
                return Set.of();
            }
        }
        if (current instanceof Collection<?> collection) {
            return collection.stream()
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .collect(Collectors.toUnmodifiableSet());
        }
        return Set.of();
    }

    private static boolean containsUnsafeSubjectChars(String subject) {
        for (int i = 0; i < subject.length(); i++) {
            char c = subject.charAt(i);
            if (c == '\u0000' || c == '\r' || c == '\n') {
                return true;
            }
        }
        return false;
    }

    static String currentTraceId() {
        SpanContext ctx = Span.current().getSpanContext();
        return ctx.isValid() ? ctx.getTraceId() : null;
    }
}
