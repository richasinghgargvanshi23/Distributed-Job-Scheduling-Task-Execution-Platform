package com.jobscheduler.common.payload;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.JobType;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class PayloadValidatorTest {

    private static final ValidatorFactory FACTORY = Validation.buildDefaultValidatorFactory();
    private final PayloadValidator validator = new PayloadValidator(FACTORY.getValidator());

    @AfterAll
    static void close() {
        FACTORY.close();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            SIMULATED         | {"durationMs": 0}
            SIMULATED         | {"durationMs": 900000, "failUntilAttempt": 3, "ignoreInterrupt": true}
            DATA_PROCESSING   | {"records": 1000000, "seed": -9223372036854775808}
            REPORT_GENERATION | {"from": "2026-12-01T00:00:00Z", "to": "2027-01-01T00:00:00Z"}
            HTTP_REQUEST      | {"method": "GET", "url": "https://example.com/a?b=c"}
            HTTP_REQUEST      | {"method": "POST", "url": "http://8.8.8.8:8080/", "headers": {"X-Key": "v"}, "body": "é"}
            """)
    void accepts(JobType type, String payload) {
        assertThat(validate(type, payload)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            SIMULATED         | []                                                | ``
            SIMULATED         | {}                                                | durationMs
            SIMULATED         | {"durationMs": -1}                                | durationMs
            SIMULATED         | {"durationMs": 900001}                            | durationMs
            SIMULATED         | {"durationMs": 1.5}                               | durationMs
            SIMULATED         | {"durationMs": "5"}                               | durationMs
            SIMULATED         | {"durationMs": 99999999999999}                    | durationMs
            SIMULATED         | {"durationMs": 5, "duration": 5}                  | duration
            DATA_PROCESSING   | {"records": 0, "seed": 1}                         | records
            DATA_PROCESSING   | {"records": 1}                                    | seed
            REPORT_GENERATION | {"from": "yesterday", "to": "2027-01-01T00:00:00Z"} | from
            REPORT_GENERATION | {"from": "2027-01-01T00:00:00Z", "to": "2027-01-01T00:00:00Z"} | to
            REPORT_GENERATION | {"from": "2025-01-01T00:00:00Z", "to": "2027-01-01T00:00:00Z"} | to
            REPORT_GENERATION | {"from": "-100000-01-01T00:00:00Z", "to": "2027-01-01T00:00:00Z"} | from
            HTTP_REQUEST      | {"method": "TRACE", "url": "https://example.com"} | method
            HTTP_REQUEST      | {"method": "GET", "url": "https://example.com", "body": "x"} | body
            HTTP_REQUEST      | {"method": "GET", "url": "https://example.com", "headers": {"Host": "x"}} | headers
            HTTP_REQUEST      | {"method": "GET", "url": "https://example.com", "headers": {"X": "a\\r\\nB: c"}} | headers
            HTTP_REQUEST      | {"method": "POST", "url": "https://example.com", "body": "a\\u0000b"} | ``
            HTTP_REQUEST      | {"method": "POST", "url": "https://example.com", "body": "\\ud800"} | ``
            """)
    void rejects(JobType type, String payload, String field) {
        assertThat(validate(type, payload)).extracting(PayloadProblem::field).containsExactly(field);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://example.com", "example.com", "/path", "https://", "https://user:pw@example.com",
            "http://localhost/", "http://app.localhost/", "http://127.0.0.1/", "http://127.1/", "http://2130706433/",
            "http://10.0.0.1/", "http://192.168.1.1/", "http://172.16.0.1/", "http://169.254.169.254/latest",
            "http://0.0.0.0/", "http://100.64.0.1/", "http://[::1]/", "http://[fd00::1]/", "http://[fe80::1]/",
            "http://[::ffff:10.0.0.1]/", "http://[2002:0a00:0001::1]/", "http://exa mple.com/"})
    void rejectsUrlsThatAreNotPublic(String url) {
        assertThat(validate(JobType.HTTP_REQUEST, "{\"method\": \"GET\", \"url\": \"" + url + "\"}"))
                .extracting(PayloadProblem::field).containsExactly("url");
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.53", "10.255.255.255", "172.18.0.2", "192.168.65.254", "169.254.169.254",
            "100.100.100.200", "192.0.0.192", "168.63.129.16", "192.0.2.1", "192.88.99.1", "198.18.0.1",
            "198.51.100.1", "203.0.113.1", "224.0.0.1", "255.255.255.255", "::", "::1", "::ffff:169.254.169.254",
            "::7f00:1", "64:ff9b::a9fe:a9fe", "fd00:ec2::254", "fe80::1", "ff02::1", "2001::7f00:1", "2001:db8::1",
            "2002:7f00:1::", "3fff::1"})
    void recognisesInternalAndReservedAddresses(String address) throws Exception {
        assertThat(PublicAddresses.isPublic(InetAddress.getByName(address))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"8.8.8.8", "100.63.255.255", "172.32.0.1", "168.63.129.17", "2606:4700:4700::1111",
            "2001:4860:4860::8888"})
    void recognisesPublicAddresses(String address) throws Exception {
        assertThat(PublicAddresses.isPublic(InetAddress.getByName(address))).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"0, false", "1, true", "65535, true", "65536, false", "99999, false"})
    void urlNeedsAPortThatExists(int port, boolean valid) {
        List<PayloadProblem> problems =
                validate(JobType.HTTP_REQUEST, "{\"method\": \"GET\", \"url\": \"http://example.com:" + port + "/\"}");

        assertThat(problems).isEqualTo(valid
                ? List.of() : List.of(new PayloadProblem("url", "must have a port from 1 to 65535")));
    }

    private List<PayloadProblem> validate(JobType type, String payload) {
        return validator.validate(type, JsonMapper.shared().readTree(payload));
    }
}
