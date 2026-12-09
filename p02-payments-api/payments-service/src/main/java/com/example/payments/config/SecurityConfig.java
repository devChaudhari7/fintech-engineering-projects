package com.example.payments.config;

import com.example.payments.api.SecurityProblemHandler;
import jakarta.servlet.DispatcherType;
import org.springframework.boot.actuate.autoconfigure.security.servlet.EndpointRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.security.oauth2.resource.OAuth2ResourceServerProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

import java.util.List;

/**
 * Who may call what.
 *
 * <p>The service is an OAuth2 <b>resource server</b>: it never sees passwords. A client first gets an
 * access token from Keycloak (the authorization server), then sends it with every request as
 * "Authorization: Bearer &lt;token&gt;". The token is a JWT signed by Keycloak; this service checks it
 * locally with Keycloak's public keys (fetched once from the JWK set URL, then cached), so no call to
 * Keycloak is needed per request.
 *
 * <p>Rules, first match wins, and anything not listed is denied ("deny by default": a new endpoint is
 * closed until someone opens it on purpose):
 * <ul>
 *   <li>health, info and prometheus on the management port: open, so probes and Prometheus need no token;</li>
 *   <li>POST /payments: scope payments:write; GET /payments/{id}: scope payments:read.</li>
 * </ul>
 *
 * <p>Only in the web application: the end-of-day batch process (profile "eod") runs the same code without
 * a web server, so it has no requests to protect (and Spring Boot then provides no HttpSecurity).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SecurityConfig {

    /** Spring turns each scope in the token's "scope" claim into an authority with this prefix. */
    public static final String READ = "SCOPE_payments:read";
    public static final String WRITE = "SCOPE_payments:write";

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, SecurityProblemHandler problems) throws Exception {
        http
                // CSRF attacks ride on cookies a browser sends by itself. This API uses no cookies and no
                // sessions; a bearer token must be attached on purpose, so CSRF protection has nothing to do.
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // Spring's own error page: let it render, the original request was already checked.
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(EndpointRequest.to("health", "info", "prometheus")).permitAll()
                        .requestMatchers(HttpMethod.POST, "/payments").hasAuthority(WRITE)
                        .requestMatchers(HttpMethod.GET, "/payments/*").hasAuthority(READ)
                        .anyRequest().denyAll())
                .oauth2ResourceServer(resourceServer -> resourceServer
                        .jwt(Customizer.withDefaults())
                        // 401 and 403 as RFC 9457 problem details, like every other error of this API.
                        .authenticationEntryPoint(problems)
                        .accessDeniedHandler(problems))
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(problems)
                        .accessDeniedHandler(problems));
        return http.build();
    }

    /**
     * Checks every token's signature against the issuer's public keys, then {@link #tokenValidator}.
     * The keys are fetched from the JWK set URL the first time a token arrives, not at startup, so the
     * service starts even while Keycloak is still booting.
     */
    @Bean
    JwtDecoder jwtDecoder(OAuth2ResourceServerProperties properties) {
        OAuth2ResourceServerProperties.Jwt jwt = properties.getJwt();
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwt.getJwkSetUri()).build();
        decoder.setJwtValidator(tokenValidator(jwt.getIssuerUri(), jwt.getAudiences()));
        return decoder;
    }

    /**
     * What a correctly signed token must also satisfy. Public so tests can check the same rules.
     * <ul>
     *   <li>not expired and already valid (exp, nbf, with 60 seconds of tolerance for clock drift);</li>
     *   <li>issued by our Keycloak realm (iss);</li>
     *   <li>issued FOR this API (aud contains payments-api). Without this check, a token a user got for
     *       some other application of the same realm would be accepted here too;</li>
     *   <li>names the client that asked for it (azp): payments belong to that client.</li>
     * </ul>
     */
    public static OAuth2TokenValidator<Jwt> tokenValidator(String issuer, List<String> audiences) {
        if (issuer == null || audiences == null || audiences.isEmpty()) {
            throw new IllegalStateException("spring.security.oauth2.resourceserver.jwt.issuer-uri and .audiences must be set");
        }
        return new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(issuer),
                new JwtClaimValidator<List<String>>(JwtClaimNames.AUD,
                        aud -> aud != null && aud.stream().anyMatch(audiences::contains)),
                new JwtClaimValidator<String>("azp", azp -> azp != null && !azp.isBlank()));
    }
}
