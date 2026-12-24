package com.jobscheduler.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class JwtPropertiesTest {

    private static final Duration LIFETIME = Duration.ofMinutes(30);

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "${JWT_SECRET}", "0123456789012345678901234567890"})
    void rejectsAMissingOrShortSecretWithoutPrintingIt(String secret) {
        assertThatThrownBy(() -> new JwtProperties(secret, "issuer", LIFETIME))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("JWT_SECRET must be set to at least 32 bytes");
    }

    @Test
    void rejectsANonPositiveLifetime() {
        assertThatThrownBy(() -> new JwtProperties("s".repeat(32), "issuer", Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sensitiveTypesDoNotPrintTheirSecrets() {
        assertThat(new JwtProperties("s".repeat(32), "issuer", LIFETIME).toString()).doesNotContain("sss");
        assertThat(new AdminProperties("root", "root@example.com", "topsecret").toString())
                .doesNotContain("topsecret");
        assertThat(new RegisterRequest("asha", "asha@example.com", "topsecret").toString())
                .doesNotContain("topsecret");
        assertThat(new LoginRequest("asha", "topsecret").toString()).doesNotContain("topsecret");
        assertThat(new LoginResponse("topsecret", "Bearer", null).toString()).doesNotContain("topsecret");
    }
}
