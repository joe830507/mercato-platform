package io.github.joe830507.mercato.iam.internal.security;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.iam.internal.account.AccountAuthorizationResolver;
import io.github.joe830507.mercato.libs.outbox.OutboxFailedEventQuery;
import io.github.joe830507.mercato.libs.outbox.OutboxProperties;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * Spring Security 7 OAuth2 Resource Server configuration enforcing dual-realm Keycloak JWT
 * isolation, mandatory {@code aud} validation, fail-closed key verification, strict public path
 * allowlist, default-deny routing, and audited access denials.
 */
@Configuration
@EnableMethodSecurity
@EnableConfigurationProperties(IamSecurityProperties.class)
public class IamSecurityConfiguration {

    static final RequestMatcher ADMIN_API = PathPatternRequestMatcher.withDefaults().matcher("/api/v1/admin/**");
    private static final RequestMatcher BUYER_API = PathPatternRequestMatcher.withDefaults().matcher("/api/v1/**");
    /** Readable without logging in. HEAD answers like GET, without the body; no other method is public. */
    private static final RequestMatcher PUBLIC_API =
            readable("/api/v1/products/**", "/api/v1/search/**", "/api/v1/inventory/availability");
    private static final RequestMatcher PUBLIC_HEALTH = readable("/actuator/health", "/actuator/health/**");

    private static RequestMatcher readable(String... patterns) {
        PathPatternRequestMatcher.Builder paths = PathPatternRequestMatcher.withDefaults();
        return new OrRequestMatcher(Stream.of(HttpMethod.GET, HttpMethod.HEAD)
                .flatMap(method -> Stream.of(patterns).map(pattern -> paths.matcher(method, pattern)))
                .toArray(RequestMatcher[]::new));
    }

    @Bean
    @ConditionalOnMissingBean(OutboxFailedEventQuery.class)
    public OutboxFailedEventQuery outboxFailedEventQuery(
            NamedParameterJdbcTemplate jdbcTemplate,
            OutboxProperties outboxProperties
    ) {
        return new OutboxFailedEventQuery(jdbcTemplate, outboxProperties);
    }

    @Bean
    @ConditionalOnMissingBean(MercatoJwtDecoderRegistry.class)
    public MercatoJwtDecoderRegistry mercatoJwtDecoderRegistry(IamSecurityProperties properties, Clock clock) {
        JwtDecoder buyerDecoder = buildJwkSetDecoder(properties.getBuyer(), clock);
        JwtDecoder staffDecoder = buildJwkSetDecoder(properties.getStaff(), clock);

        Map<String, JwtDecoder> decoders = Map.of(
                properties.getBuyer().getIssuerUri(), buyerDecoder,
                properties.getStaff().getIssuerUri(), staffDecoder
        );
        return issuer -> Optional.ofNullable(decoders.get(issuer));
    }

    @Bean
    public JwtDecoder mercatoMultiIssuerJwtDecoder(MercatoJwtDecoderRegistry registry) {
        return new MultiIssuerJwtDecoder(registry);
    }

    @Bean
    public MercatoJwtAuthenticationConverter mercatoJwtAuthenticationConverter(IamSecurityProperties properties) {
        return new MercatoJwtAuthenticationConverter(properties);
    }

    @Bean
    public MercatoAuthenticationEntryPoint mercatoAuthenticationEntryPoint(
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry
    ) {
        return new MercatoAuthenticationEntryPoint(objectMapper, meterRegistry);
    }

    @Bean
    public MercatoAccessDeniedHandler mercatoAccessDeniedHandler(
            AuditLogWriter auditLogWriter,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry
    ) {
        return new MercatoAccessDeniedHandler(auditLogWriter, objectMapper, meterRegistry);
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public RequestRejectedHandler mercatoRequestRejectedHandler(ObjectMapper objectMapper) {
        return new MercatoRequestRejectedHandler(objectMapper);
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public SecurityFilterChain mercatoSecurityFilterChain(
            HttpSecurity http,
            JwtDecoder mercatoMultiIssuerJwtDecoder,
            MercatoJwtAuthenticationConverter jwtAuthenticationConverter,
            MercatoAuthenticationEntryPoint authenticationEntryPoint,
            MercatoAccessDeniedHandler accessDeniedHandler,
            IamSecurityProperties properties,
            AccountAuthorizationResolver accountAuthorizationResolver,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry,
            Environment environment
    ) throws Exception {
        boolean localProfileActive = environment.acceptsProfiles(Profiles.of("local"));

        if (properties.getAuthorizationSource() != AuthorizationSource.TOKEN) {
            // Inside ExceptionTranslationFilter, so AccountNotActiveException becomes a 403.
            http.addFilterBefore(
                    new AccountAuthorizationFilter(
                            properties.getAuthorizationSource(),
                            accountAuthorizationResolver,
                            objectMapper,
                            meterRegistry
                    ),
                    AuthorizationFilter.class
            );
        }

        return http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new CorrelationIdFilter(), SecurityContextHolderFilter.class)
                .addFilterBefore(
                        authenticationServiceExceptionFilter(authenticationEntryPoint),
                        BearerTokenAuthenticationFilter.class
                )
                .authorizeHttpRequests(auth -> {
                    // Only the container dispatches here, to report a request that already failed (see
                    // ProblemErrorController). Requesting /error directly is still denied.
                    auth.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll();
                    auth.requestMatchers(PUBLIC_HEALTH, PUBLIC_API).permitAll();
                    if (localProfileActive) {
                        auth.requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll();
                    }
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/admin/outbox/events")
                            .hasAuthority(Permissions.OUTBOX_EVENT_READ);
                    auth.requestMatchers("/api/v1/admin/outbox/**").hasAuthority(Permissions.OUTBOX_EVENT_REPLAY);
                    auth.requestMatchers(ADMIN_API).access(anyPermissionIn(ActorRealm.STAFF));
                    auth.requestMatchers(BUYER_API).access(anyPermissionIn(ActorRealm.BUYER));
                    auth.anyRequest().denyAll();
                })
                .oauth2ResourceServer(oauth2 -> oauth2
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler)
                        .jwt(jwt -> jwt
                                .decoder(mercatoMultiIssuerJwtDecoder)
                                .jwtAuthenticationConverter(jwtAuthenticationConverter)
                        )
                )
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler)
                )
                .build();
    }

    /**
     * The realm a request needs, or empty if it needs no account: public and unmapped paths.
     */
    static Optional<ActorRealm> requiredRealm(HttpServletRequest request) {
        if (PUBLIC_API.matches(request)) {
            return Optional.empty();
        }
        if (ADMIN_API.matches(request)) {
            return Optional.of(ActorRealm.STAFF);
        }
        return BUYER_API.matches(request) ? Optional.of(ActorRealm.BUYER) : Optional.empty();
    }

    /**
     * Keeps each realm on its own paths. No permission can do this, because both realms hold
     * {@code iam:self:read}. The permission an endpoint needs is checked on its controller method.
     *
     * <p>{@code permissions()} is {@code PLATFORM}-scoped, so an account with only {@code SELLER}-scoped
     * permissions is denied here. P0 has no such account; revisit this rule when seller features are built.
     */
    private static AuthorizationManager<RequestAuthorizationContext> anyPermissionIn(ActorRealm realm) {
        return (authentication, context) -> new AuthorizationDecision(
                authentication.get() instanceof Authentication current
                        && current.isAuthenticated()
                        && current.getDetails() instanceof AuthenticatedActor actor
                        && actor.realm() == realm
                        && !actor.permissions().isEmpty()
        );
    }

    public static OAuth2TokenValidator<Jwt> buildTokenValidator(
            String issuerUri,
            String expectedAudience,
            Clock clock
    ) {
        if (issuerUri == null || issuerUri.isBlank()) {
            throw new IllegalStateException("issuerUri must be configured for JWT validation");
        }
        if (expectedAudience == null || expectedAudience.isBlank()) {
            throw new IllegalStateException("expectedAudience must be configured for JWT validation");
        }

        JwtTimestampValidator timestampValidator = new JwtTimestampValidator(Duration.ofSeconds(30));
        timestampValidator.setClock(clock);

        OAuth2TokenValidator<Jwt> audienceValidator = jwt -> {
            List<String> audiences = jwt.getAudience();
            if (audiences != null && audiences.contains(expectedAudience)) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_token", "Token audience mismatch", null)
            );
        };

        return new DelegatingOAuth2TokenValidator<>(
                List.of(timestampValidator, new JwtIssuerValidator(issuerUri), audienceValidator)
        );
    }

    private static OncePerRequestFilter authenticationServiceExceptionFilter(
            MercatoAuthenticationEntryPoint entryPoint
    ) {
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(
                    HttpServletRequest request,
                    HttpServletResponse response,
                    FilterChain filterChain
            ) throws ServletException, IOException {
                try {
                    filterChain.doFilter(request, response);
                } catch (AuthenticationServiceException ex) {
                    if (!response.isCommitted()) {
                        entryPoint.commence(request, response, ex);
                    }
                }
            }
        };
    }

    private static JwtDecoder buildJwkSetDecoder(IamSecurityProperties.RealmProperties realm, Clock clock) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(realm.resolveJwkSetUri()).build();
        decoder.setJwtValidator(buildTokenValidator(realm.getIssuerUri(), realm.getExpectedAudience(), clock));
        return decoder;
    }
}
