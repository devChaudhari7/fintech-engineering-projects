package com.example.corebanking;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * Copies the caller's {@code X-Correlation-Id} header into the logging context, so a log search for one
 * id finds the payments service's lines AND this service's lines for the same payment.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationIdFilter extends OncePerRequestFilter {

    static final String HEADER = "X-Correlation-Id";
    static final String MDC_KEY = "correlationId";
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String id = request.getHeader(HEADER);
        // Only well-formed ids are logged: a header is user input, and a line break in it could forge log lines.
        boolean usable = id != null && SAFE.matcher(id).matches();
        if (usable) {
            MDC.put(MDC_KEY, id);
        }
        try {
            chain.doFilter(request, response);
        } finally {
            if (usable) {
                MDC.remove(MDC_KEY);
            }
        }
    }
}
