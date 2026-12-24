package com.jobscheduler.controlplane.monitoring;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class CorrelationIdFilterTest {

    @Test
    void keepsAValidIdAndClearsItAfterwards() throws Exception {
        assertThat(filter("order-42")).isEqualTo("order-42");
        assertThat(MDC.get(CorrelationIdFilter.MDC_KEY)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "two words", "line\nbreak", "<script>"})
    void replacesAnUnsafeId(String supplied) throws Exception {
        assertThat(filter(supplied)).hasSize(36).isNotEqualTo(supplied);
    }

    @Test
    void createsAnIdWhenNoneIsSupplied() throws Exception {
        assertThat(filter(null)).hasSize(36);
    }

    /** Returns the ID seen inside the request, after checking that the response carries the same one. */
    private static String filter(String supplied) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (supplied != null) {
            request.addHeader(CorrelationIdFilter.HEADER, supplied);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> seen = new AtomicReference<>();
        new CorrelationIdFilter().doFilter(request, response,
                (req, res) -> seen.set(MDC.get(CorrelationIdFilter.MDC_KEY)));
        assertThat(response.getHeader(CorrelationIdFilter.HEADER)).isEqualTo(seen.get());
        return seen.get();
    }
}
