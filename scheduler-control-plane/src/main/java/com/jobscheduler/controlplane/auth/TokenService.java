package com.jobscheduler.controlplane.auth;

import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.stereotype.Service;

/** Issues access tokens and turns verified ones back into the user they were issued to. */
@Service
public class TokenService implements Converter<Jwt, AbstractAuthenticationToken> {

    private static final String USERNAME = "username";
    private static final String ROLE = "role";

    private final JwtEncoder encoder;
    private final JwtProperties properties;
    private final Clock clock;

    public TokenService(JwtEncoder encoder, JwtProperties properties, Clock clock) {
        this.encoder = encoder;
        this.properties = properties;
        this.clock = clock;
    }

    LoginResponse issue(User user) {
        // Tokens carry whole seconds, so the reported expiry must too.
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        Instant expiresAt = now.plus(properties.accessTokenLifetime());
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .id(UUID.randomUUID().toString())
                .issuer(properties.issuer())
                .subject(user.getId().toString())
                .issuedAt(now)
                .expiresAt(expiresAt)
                .claim(USERNAME, user.getUsername())
                .claim(ROLE, user.getRole().name())
                .build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        String token = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new LoginResponse(token, "Bearer", expiresAt);
    }

    /** Called only after the signature, issuer and expiry have been verified. */
    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
        CurrentUser user = readUser(jwt);
        return UsernamePasswordAuthenticationToken.authenticated(
                user, null, List.of(new SimpleGrantedAuthority("ROLE_" + user.role().name())));
    }

    private static CurrentUser readUser(Jwt jwt) {
        String username = jwt.getClaimAsString(USERNAME);
        if (username == null || jwt.getSubject() == null || jwt.getClaimAsString(ROLE) == null) {
            throw new InvalidBearerTokenException("A required claim is missing");
        }
        try {
            return new CurrentUser(
                    UUID.fromString(jwt.getSubject()), username, Role.valueOf(jwt.getClaimAsString(ROLE)));
        } catch (IllegalArgumentException e) {
            throw new InvalidBearerTokenException("A claim has an invalid value", e);
        }
    }
}
