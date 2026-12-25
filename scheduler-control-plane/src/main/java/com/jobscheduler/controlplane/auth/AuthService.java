package com.jobscheduler.controlplane.auth;

import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import com.jobscheduler.common.repository.UserRepository;
import com.jobscheduler.controlplane.error.ApiException;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.hibernate.exception.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/** Not transactional, so that no database connection is held during the deliberately slow password hashing. */
@Service
class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final TokenService tokens;
    private final RateLimiter rateLimiter;
    private final RateLimitProperties limits;
    private final RegistrationProperties registration;
    private final String unknownUserHash;

    AuthService(UserRepository users, PasswordEncoder passwordEncoder, TokenService tokens,
            RateLimiter rateLimiter, RateLimitProperties limits, RegistrationProperties registration) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.tokens = tokens;
        this.rateLimiter = rateLimiter;
        this.limits = limits;
        this.registration = registration;
        this.unknownUserHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }

    UserResponse register(RegisterRequest request, String address) {
        // First, so that the answer is the same whether or not the name is taken.
        if (!registration.enabled()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "REGISTRATION_DISABLED", "Registration is disabled");
        }
        rateLimiter.check("register:" + address, limits.registrationPerAddress());
        User user = new User(request.username(), request.email(),
                passwordEncoder.encode(request.password()), Role.USER);
        try {
            User saved = users.save(user);
            log.info("Registered user {}", saved.getId());
            return UserResponse.from(saved);
        } catch (DataIntegrityViolationException e) {
            if (isDuplicateUser(e)) {
                // One message for both cases, so that it does not confirm which email addresses have accounts.
                throw new ApiException(HttpStatus.CONFLICT, "ACCOUNT_EXISTS",
                        "The username or email address is already registered");
            }
            throw e;
        }
    }

    LoginResponse login(LoginRequest request, String address) {
        String accountKey = "login:" + address + ":" + request.username().toLowerCase(Locale.ROOT);
        rateLimiter.check("login:" + address, limits.loginPerAddress());
        rateLimiter.check(accountKey, limits.loginPerAccount());

        Optional<User> user = users.findByUsername(request.username());
        // Hash even for an unknown user, so that response times do not reveal which usernames exist.
        String hash = user.map(User::getPasswordHash).orElse(unknownUserHash);
        boolean passwordMatches = passwordEncoder.matches(request.password(), hash);
        if (user.isEmpty() || !passwordMatches || !user.get().isEnabled()) {
            // The username is left out because people sometimes type their password there.
            log.warn("Rejected login from {}", address);
            throw ApiException.unauthorized("INVALID_CREDENTIALS", "Incorrect username or password");
        }
        rateLimiter.reset(accountKey);
        log.info("User {} logged in", user.get().getId());
        return tokens.issue(user.get());
    }

    UserResponse currentUser(CurrentUser currentUser) {
        return users.findById(currentUser.id())
                .filter(User::isEnabled)
                .map(UserResponse::from)
                .orElseThrow(() -> ApiException.unauthorized("INVALID_TOKEN", "The account is no longer active"));
    }

    static boolean isDuplicateUser(DataIntegrityViolationException e) {
        return e.getCause() instanceof ConstraintViolationException violation
                && violation.getConstraintName() != null
                && violation.getConstraintName().startsWith("uq_users_");
    }
}
