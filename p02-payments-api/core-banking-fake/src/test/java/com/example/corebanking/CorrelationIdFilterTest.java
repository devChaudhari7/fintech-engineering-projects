package com.example.corebanking;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class CorrelationIdFilterTest {

    private final CorrelationIdFilter filter = new CorrelationIdFilter();

    @Test
    void putsAWellFormedIdInTheLoggingContextForTheRequestOnly() throws Exception {
        AtomicReference<String> seen = new AtomicReference<>();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(CorrelationIdFilter.HEADER, "6f1c2e0a-1b2c-4d5e-8f90-123456789abc");

        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> seen.set(MDC.get("correlationId")));

        assertThat(seen.get()).isEqualTo("6f1c2e0a-1b2c-4d5e-8f90-123456789abc");
        assertThat(MDC.get("correlationId")).isNull();
    }

    @Test
    void ignoresAnIdThatCouldForgeLogLines() throws Exception {
        AtomicReference<String> seen = new AtomicReference<>("not called");
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(CorrelationIdFilter.HEADER, "abc\nERROR fake line");

        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> seen.set(MDC.get("correlationId")));

        assertThat(seen.get()).isNull();
    }
}
