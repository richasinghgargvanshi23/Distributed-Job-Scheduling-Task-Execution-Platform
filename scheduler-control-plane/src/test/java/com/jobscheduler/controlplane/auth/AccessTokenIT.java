package com.jobscheduler.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.jwt.JwtEncoder;

class AccessTokenIT extends ApiIntegrationTest {

    private static final String ME = "/api/v1/auth/me";

    @Autowired
    private JwtProperties properties;

    @Autowired
    private JwtEncoder encoder;

    private User asha;

    @BeforeEach
    void createUser() {
        asha = user("asha", Role.USER);
    }

    @Test
    void acceptsATokenBuiltLikeOurs() throws Exception {
        // Shows that the rejections below come from the one thing each test changes.
        assertThat(get(ME, signed(claims -> { })).getStatus()).isEqualTo(200);
    }

    @Test
    void requiresAToken() throws Exception {
        MockHttpServletResponse response = get(ME, null);

        assertProblem(response, 401, "AUTHENTICATION_REQUIRED");
        assertThat(response.getHeader("WWW-Authenticate")).isEqualTo("Bearer");
    }

    @Test
    void rejectsAnExpiredToken() throws Exception {
        Clock past = Clock.fixed(Instant.now().minus(Duration.ofMinutes(32)), ZoneOffset.UTC);

        assertRejected(new TokenService(encoder, properties, past).issue(asha).accessToken());
    }

    @ParameterizedTest
    @ValueSource(strings = {"garbage", "a.b.c", "..", "eyJhbGciOiJIUzI1NiJ9.e30.", "bad token"})
    void rejectsMalformedTokens(String token) throws Exception {
        assertRejected(token);
    }

    @Test
    void rejectsAChangedPayload() throws Exception {
        String[] parts = token(asha).split("\\.");
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        String promoted = payload.replace("\"USER\"", "\"ADMIN\"");
        assertThat(promoted).isNotEqualTo(payload);
        parts[1] = Base64.getUrlEncoder().withoutPadding().encodeToString(promoted.getBytes(StandardCharsets.UTF_8));

        assertRejected(String.join(".", parts));
    }

    @Test
    void rejectsATokenSignedWithAnotherSecret() throws Exception {
        assertRejected(signed(JWSAlgorithm.HS256, "x".repeat(64).getBytes(StandardCharsets.UTF_8), claims -> { }));
    }

    @Test
    void rejectsUnsignedTokensAndOtherAlgorithms() throws Exception {
        assertRejected(new PlainJWT(claims(claims -> { })).serialize());
        assertRejected(signed(JWSAlgorithm.HS512, properties.secretBytes(), claims -> { }));
    }

    @Test
    void rejectsTokensWithMissingOrInvalidClaims() throws Exception {
        assertRejected(signed(claims -> claims.issuer("someone-else")));
        assertRejected(signed(claims -> claims.expirationTime(null)));
        assertRejected(signed(claims -> claims.subject(null)));
        assertRejected(signed(claims -> claims.subject("not-a-uuid")));
        assertRejected(signed(claims -> claims.claim("role", null)));
        assertRejected(signed(claims -> claims.claim("role", "ROOT")));
        assertRejected(signed(claims -> claims.claim("username", null)));
        assertRejected(signed(claims -> claims.notBeforeTime(Date.from(Instant.now().plusSeconds(600)))));
    }

    @Test
    void acceptsTokensOnlyInTheHeader() throws Exception {
        assertProblem(get(ME + "?access_token=" + token(asha), null), 401, "AUTHENTICATION_REQUIRED");
    }

    @Test
    void profileOfARemovedOrDisabledAccountIsUnavailable() throws Exception {
        String token = token(asha);
        jdbc.sql("UPDATE users SET enabled = false").update();
        assertProblem(get(ME, token), 401, "INVALID_TOKEN");

        jdbc.sql("DELETE FROM users").update();
        assertProblem(get(ME, token), 401, "INVALID_TOKEN");
    }

    private void assertRejected(String token) throws Exception {
        MockHttpServletResponse response = get(ME, token);
        assertProblem(response, 401, "INVALID_TOKEN");
        assertThat(body(response).path("detail").asString())
                .isEqualTo("The access token is invalid or has expired");
    }

    private String signed(Consumer<JWTClaimsSet.Builder> change) throws Exception {
        return signed(JWSAlgorithm.HS256, properties.secretBytes(), change);
    }

    private String signed(JWSAlgorithm algorithm, byte[] secret, Consumer<JWTClaimsSet.Builder> change)
            throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader(algorithm), claims(change));
        jwt.sign(new MACSigner(secret));
        return jwt.serialize();
    }

    private JWTClaimsSet claims(Consumer<JWTClaimsSet.Builder> change) {
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                .jwtID(UUID.randomUUID().toString())
                .issuer(properties.issuer())
                .subject(asha.getId().toString())
                .issueTime(new Date())
                .expirationTime(Date.from(Instant.now().plusSeconds(600)))
                .claim("username", "asha")
                .claim("role", "USER");
        change.accept(claims);
        return claims.build();
    }
}
