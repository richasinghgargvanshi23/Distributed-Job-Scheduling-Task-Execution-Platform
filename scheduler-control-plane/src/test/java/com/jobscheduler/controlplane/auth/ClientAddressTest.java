package com.jobscheduler.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

class ClientAddressTest {

    private static final String PROXY = "172.30.250.2";

    private final ClientAddress behindProxy = new ClientAddress(PROXY);

    @ParameterizedTest
    @CsvSource({
        "203.0.113.9,          203.0.113.9",
        "::ffff:203.0.113.9,   203.0.113.9",
        "2001:db8:1:2:3:4:5:6, 2001:db8:1:2:0:0:0:0/64",
        "2001:db8:1:2::ffff,   2001:db8:1:2:0:0:0:0/64",
        "2001:db8:1:3::1,      2001:db8:1:3:0:0:0:0/64"})
    void readsTheVisitorFromTheTrustedProxy(String header, String expected) {
        assertThat(behindProxy.of(request(PROXY, header))).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"172.30.250.1", "172.30.250.3", "172.30.250.20", "172.19.0.1", "127.0.0.1", "203.0.113.50"})
    void ignoresTheHeaderFromEveryoneElse(String connection) {
        assertThat(behindProxy.of(request(connection, "203.0.113.9"))).isEqualTo(connection);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "localhost", "abc", "1234", "999.1.1.1", "203.0.113.9, 198.51.100.1", "1:2", ":::",
        "203.0.113.9:x", "fe80::1%eth0", "203.0.113.9\u0000"})
    void fallsBackToTheProxyForAnythingThatIsNotOneAddress(String header) {
        assertThat(behindProxy.of(request(PROXY, header))).isEqualTo(PROXY);
    }

    @Test
    void fallsBackToTheProxyIfTheHeaderIsMissingOrRepeated() {
        assertThat(behindProxy.of(request(PROXY))).isEqualTo(PROXY);
        assertThat(behindProxy.of(request(PROXY, "203.0.113.9", "198.51.100.1"))).isEqualTo(PROXY);
    }

    @Test
    void neverReadsOtherForwardingHeaders() {
        MockHttpServletRequest request = request(PROXY);
        for (String name : new String[] {"X-Forwarded-For", "X-Real-IP", "Forwarded", "True-Client-IP"}) {
            request.addHeader(name, "198.51.100.1");
        }

        assertThat(behindProxy.of(request)).isEqualTo(PROXY);
    }

    @Test
    void trustsNobodyByDefault() {
        assertThat(new ClientAddress("").of(request(PROXY, "203.0.113.9"))).isEqualTo(PROXY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"172.16.0.0/12", "0.0.0.0/0", "*", "cloudflared", "172.30.250.2,172.30.250.3"})
    void refusesToTrustMoreThanOneAddress(String trusted) {
        assertThatIllegalArgumentException().isThrownBy(() -> new ClientAddress(trusted));
    }

    private static MockHttpServletRequest request(String connection, String... header) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(connection);
        for (String value : header) {
            request.addHeader(ClientAddress.HEADER, value);
        }
        return request;
    }
}
