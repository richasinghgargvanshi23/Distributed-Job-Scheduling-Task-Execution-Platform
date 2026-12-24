package com.jobscheduler.controlplane.auth;

import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import com.jobscheduler.common.repository.UserRepository;
import jakarta.validation.Validator;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** Creates the first administrator, because registration only ever creates ordinary users. */
@Component
class AdminBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);

    private final AdminProperties admin;
    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final Validator validator;

    AdminBootstrap(AdminProperties admin, UserRepository users, PasswordEncoder passwordEncoder,
            Validator validator) {
        this.admin = admin;
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.validator = validator;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!StringUtils.hasText(admin.username()) || users.existsByRole(Role.ADMIN)) {
            return;
        }
        requireValid(new RegisterRequest(admin.username(), admin.email(), admin.password()));
        try {
            User created = users.save(new User(admin.username(), admin.email(),
                    passwordEncoder.encode(admin.password()), Role.ADMIN));
            log.info("Created the first administrator {}", created.getId());
        } catch (DataIntegrityViolationException e) {
            if (!AuthService.isDuplicateUser(e)) {
                throw e;
            }
            // Either another instance has just created it, or an ordinary user holds the name and is not promoted.
            log.warn("The administrator was not created: its username or email address is already registered");
        }
    }

    private void requireValid(RegisterRequest request) {
        String problems = validator.validate(request).stream()
                .map(violation -> violation.getPropertyPath() + " " + violation.getMessage())
                .sorted()
                .collect(Collectors.joining(", "));
        if (!problems.isEmpty()) {
            throw new IllegalStateException("The ADMIN_* settings are invalid: " + problems);
        }
    }
}
