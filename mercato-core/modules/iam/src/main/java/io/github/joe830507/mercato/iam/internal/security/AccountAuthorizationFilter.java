package io.github.joe830507.mercato.iam.internal.security;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.internal.account.AccountAuthorization;
import io.github.joe830507.mercato.iam.internal.account.AccountAuthorizationResolver;
import io.github.joe830507.mercato.iam.internal.web.ProblemDetails;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * Reads the account once per protected request, before any authorization rule runs. Path rules,
 * {@code @PreAuthorize} and {@code ActorContext} then share that snapshot. Public paths, unmapped paths and
 * callers from the wrong realm never cause a query.
 *
 * <ul>
 *     <li>{@link AuthorizationSource#DATABASE}: replaces the caller's permissions with those in the database.
 *         If they cannot be read the request ends with 503.</li>
 *     <li>{@link AuthorizationSource#SHADOW}: only compares them with the token. Nothing that happens here
 *         changes the response.</li>
 * </ul>
 */
class AccountAuthorizationFilter extends OncePerRequestFilter {

    static final String SHADOW_MISMATCH_METRIC = "mercato_iam_authz_shadow_mismatch_total";
    static final String SHADOW_FAILED_METRIC = "mercato_iam_authz_shadow_failed_total";

    private static final Logger log = LoggerFactory.getLogger(AccountAuthorizationFilter.class);

    private enum Mismatch { EMAIL_NOT_VERIFIED, ACCOUNT_MISSING, ACCOUNT_NOT_ACTIVE, PERMISSIONS }

    private final AuthorizationSource source;
    private final AccountAuthorizationResolver resolver;
    private final ObjectMapper objectMapper;
    private final Map<Mismatch, Counter> mismatchCounters = new EnumMap<>(Mismatch.class);
    private final Counter shadowFailedCounter;
    private final RequestAttributeSecurityContextRepository securityContextRepository =
            new RequestAttributeSecurityContextRepository();

    AccountAuthorizationFilter(
            AuthorizationSource source,
            AccountAuthorizationResolver resolver,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry
    ) {
        this.source = source;
        this.resolver = resolver;
        this.objectMapper = objectMapper;
        for (Mismatch mismatch : Mismatch.values()) {
            mismatchCounters.put(mismatch, Counter.builder(SHADOW_MISMATCH_METRIC)
                    .description("Requests whose token permissions differ from the database")
                    .tag("reason", mismatch.name().toLowerCase(Locale.ROOT))
                    .register(meterRegistry));
        }
        this.shadowFailedCounter = Counter.builder(SHADOW_FAILED_METRIC)
                .description("Shadow comparisons that could not be completed")
                .register(meterRegistry);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken authentication
                && authentication.getDetails() instanceof AuthenticatedActor actor
                && IamSecurityConfiguration.requiredRealm(request).filter(actor.realm()::equals).isPresent()) {
            if (source == AuthorizationSource.SHADOW) {
                compareSafely(authentication.getToken(), actor);
            } else {
                Optional<AccountAuthorization> account;
                try {
                    account = findAccount(authentication.getToken(), actor);
                } catch (RuntimeException ex) {
                    writeUnavailable(request, response, ex);
                    return;
                }
                if (account.isPresent()) {
                    applyAccount(request, response, authentication.getToken(), actor, account.get());
                }
                // Without an account the caller keeps no permissions, so the path rules answer 403 FORBIDDEN.
            }
        }
        filterChain.doFilter(request, response);
    }

    private Optional<AccountAuthorization> findAccount(Jwt jwt, AuthenticatedActor actor) {
        if (!isEmailVerified(jwt, actor)) {
            log.info("Buyer email is not verified (correlation_id={})", LogSanitizer.sanitize(actor.correlationId()));
            return Optional.empty();
        }
        return resolver.resolve(actor, jwt.getClaimAsString("email"), jwt.getClaimAsString("name"));
    }

    private void applyAccount(
            HttpServletRequest request,
            HttpServletResponse response,
            Jwt jwt,
            AuthenticatedActor actor,
            AccountAuthorization account
    ) {
        Set<String> permissions = account.isActive() ? account.permissions() : Set.of();
        AuthenticatedActor resolved = new AuthenticatedActor(
                actor.subjectId(),
                actor.realm(),
                Set.of(),
                permissions,
                actor.correlationId(),
                actor.traceId(),
                account.roleCodes(),
                account.isActive() ? account.sellerPermissions() : Map.of(),
                account.displayName()
        );
        JwtAuthenticationToken authentication = new JwtAuthenticationToken(
                jwt, permissions.stream().map(SimpleGrantedAuthority::new).toList(), actor.subjectId());
        authentication.setDetails(resolved);

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        // Async and error dispatches skip this filter and reload the context from the request.
        securityContextRepository.saveContext(context, request, response);

        if (!account.isActive()) {
            throw new AccountNotActiveException();
        }
    }

    private void compareSafely(Jwt jwt, AuthenticatedActor actor) {
        try {
            compare(jwt, actor);
        } catch (RuntimeException ex) {
            shadowFailedCounter.increment();
            log.error("Shadow authorization failed, the token still decides (correlation_id={})",
                    LogSanitizer.sanitize(actor.correlationId()), ex);
        }
    }

    private void compare(Jwt jwt, AuthenticatedActor actor) {
        Optional<AccountAuthorization> account = findAccount(jwt, actor);
        Set<String> granted = account.filter(AccountAuthorization::isActive)
                .map(AccountAuthorization::permissions)
                .orElse(Set.of());
        Mismatch mismatch;
        if (!isEmailVerified(jwt, actor)) {
            mismatch = Mismatch.EMAIL_NOT_VERIFIED;
        } else if (account.isEmpty()) {
            mismatch = Mismatch.ACCOUNT_MISSING;
        } else if (!account.get().isActive()) {
            mismatch = Mismatch.ACCOUNT_NOT_ACTIVE;
        } else if (!granted.equals(actor.permissions())) {
            mismatch = Mismatch.PERMISSIONS;
        } else {
            return;
        }
        mismatchCounters.get(mismatch).increment();
        log.warn(
                "Shadow authorization mismatch: reason={}, realm={}, account={}, only_in_token={}, only_in_database={}, correlation_id={}",
                mismatch,
                actor.realm(),
                LogSanitizer.sanitize(actor.accountId()),
                difference(actor.permissions(), granted),
                difference(granted, actor.permissions()),
                LogSanitizer.sanitize(actor.correlationId())
        );
    }

    private static Set<String> difference(Set<String> left, Set<String> right) {
        Set<String> result = new TreeSet<>(left);
        result.removeAll(right);
        return result;
    }

    private static boolean isEmailVerified(Jwt jwt, AuthenticatedActor actor) {
        return actor.realm() == ActorRealm.STAFF || Boolean.TRUE.equals(jwt.getClaims().get("email_verified"));
    }

    private void writeUnavailable(HttpServletRequest request, HttpServletResponse response, RuntimeException cause)
            throws IOException {
        String correlationId = CorrelationIdFilter.resolve(request);
        log.error("Account permissions unavailable (fail-closed 503): method={}, path={}, correlation_id={}",
                LogSanitizer.sanitize(request.getMethod()),
                LogSanitizer.sanitize(request.getRequestURI()),
                LogSanitizer.sanitize(correlationId),
                cause);
        response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(), ProblemDetails.of(
                HttpStatus.SERVICE_UNAVAILABLE,
                "SERVICE_UNAVAILABLE",
                "Service Unavailable",
                "Account permissions are currently unavailable",
                correlationId
        ));
    }
}
