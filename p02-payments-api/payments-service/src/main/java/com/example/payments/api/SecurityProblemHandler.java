package com.example.payments.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.security.oauth2.server.resource.web.access.BearerTokenAccessDeniedHandler;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;

/**
 * 401 and 403 as problem details.
 *
 * <p>Spring Security rejects a request before any controller runs, so {@link ApiExceptionHandler} never
 * sees these errors. Spring's bearer-token handlers still do the standard part first: the status and the
 * {@code WWW-Authenticate} header that OAuth2 clients read (RFC 6750), for example
 * {@code Bearer error="invalid_token", error_description="Jwt expired at ..."}. This class then adds the
 * same JSON body every other error of the API has.
 */
@Component
public class SecurityProblemHandler implements AuthenticationEntryPoint, AccessDeniedHandler {

    private static final Logger log = LoggerFactory.getLogger(SecurityProblemHandler.class);

    private final AuthenticationEntryPoint bearerEntryPoint = new BearerTokenAuthenticationEntryPoint();
    private final AccessDeniedHandler bearerAccessDenied = new BearerTokenAccessDeniedHandler();
    private final ObjectMapper objectMapper;

    public SecurityProblemHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** No valid token: missing, expired, wrong issuer or audience, bad signature. */
    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException e)
            throws IOException, jakarta.servlet.ServletException {
        bearerEntryPoint.commence(request, response, e);
        boolean tokenSent = e instanceof OAuth2AuthenticationException;
        ProblemDetail problem;
        if (response.getStatus() == HttpStatus.UNAUTHORIZED.value()) {
            problem = Problem.UNAUTHENTICATED.toProblemDetail(tokenSent
                    ? "The bearer token was rejected: expired, not issued for this API, or not signed by the trusted issuer."
                    : "This API needs an OAuth2 bearer token in the Authorization header.");
        } else {
            // 400 "invalid_request": for example two Authorization headers at once.
            problem = ProblemDetail.forStatusAndDetail(HttpStatus.valueOf(response.getStatus()),
                    "The Authorization header is malformed.");
            problem.setProperty("code", "PAY-" + response.getStatus() + "-AUTHORIZATION-HEADER");
        }
        // The reason goes to the log (never the token itself): "expired" vs "wrong audience" is the first
        // question when a client team reports 401s.
        log.info("authentication failed for {} {}: {}", request.getMethod(), request.getRequestURI(), e.getMessage());
        write(request, response, problem);
    }

    /** A valid token, but without the scope this operation needs. */
    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, AccessDeniedException e)
            throws IOException, jakarta.servlet.ServletException {
        bearerAccessDenied.handle(request, response, e);
        log.info("access denied for {} {}", request.getMethod(), request.getRequestURI());
        write(request, response, Problem.FORBIDDEN.toProblemDetail(
                "The token is valid but lacks the scope for this operation: payments:write to submit, payments:read to read."));
    }

    private void write(HttpServletRequest request, HttpServletResponse response, ProblemDetail problem) throws IOException {
        try {
            problem.setInstance(URI.create(request.getRequestURI()));
        } catch (IllegalArgumentException ignored) {
            // a request URI that is not a valid URI: leave "instance" out rather than fail
        }
        String correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
        if (correlationId != null) {
            problem.setProperty("correlationId", correlationId);
        }
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        objectMapper.writeValue(response.getOutputStream(), problem);
    }
}
