package com.jobscheduler.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import com.jobscheduler.common.repository.UserRepository;
import com.jobscheduler.controlplane.error.ApiException;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

class AuthServiceTest {

    private static final RegisterRequest REQUEST =
            new RegisterRequest("asha", "asha@example.com", "correct horse battery");

    private final UserRepository users = mock();
    private final PasswordEncoder passwordEncoder = mock();
    private final RateLimiter rateLimiter = mock();

    @Test
    void disabledRegistrationEndsBeforeAnythingElseHappens() {
        AuthService service = service(false);
        // The constructor hashes a password for unknown users.
        clearInvocations(passwordEncoder);

        assertThatThrownBy(() -> service.register(REQUEST, "127.0.0.1"))
                .isInstanceOf(ApiException.class).hasMessage("Registration is disabled");

        verifyNoInteractions(users, passwordEncoder, rateLimiter);
    }

    @Test
    void enabledRegistrationCreatesAUser() {
        when(passwordEncoder.encode(anyString())).thenReturn("hash");
        when(users.save(any(User.class))).thenAnswer(call -> call.getArgument(0));

        UserResponse created = service(true).register(REQUEST, "127.0.0.1");

        assertThat(created.username()).isEqualTo("asha");
        assertThat(created.role()).isEqualTo(Role.USER);
    }

    private AuthService service(boolean registrationEnabled) {
        RateLimitProperties.Limit limit = new RateLimitProperties.Limit(5, Duration.ofMinutes(1));
        return new AuthService(users, passwordEncoder, mock(), rateLimiter,
                new RateLimitProperties(limit, limit, limit), new RegistrationProperties(registrationEnabled));
    }
}
