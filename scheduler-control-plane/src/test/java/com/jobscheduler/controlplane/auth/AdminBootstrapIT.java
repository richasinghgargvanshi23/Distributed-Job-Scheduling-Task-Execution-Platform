package com.jobscheduler.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class AdminBootstrapIT extends ApiIntegrationTest {

    @Autowired
    private Validator validator;

    @Test
    void createsOneAdministratorWhoCanLogIn() {
        run("root", PASSWORD);
        run("second", PASSWORD);

        assertThat(users.findAll()).extracting(User::getUsername, User::getRole)
                .containsExactly(tuple("root", Role.ADMIN));
        assertThat(login("root", PASSWORD).getStatus()).isEqualTo(200);
    }

    @Test
    void doesNothingWhenNotConfigured() {
        run("", "");

        assertThat(users.count()).isZero();
    }

    @Test
    void neverPromotesAnExistingUser() {
        user("root", Role.USER);

        run("root", "another long password");

        assertThat(users.findAll()).singleElement().extracting(User::getRole).isEqualTo(Role.USER);
        assertThat(login("root", PASSWORD).getStatus()).isEqualTo(200);
    }

    @Test
    void rejectsAWeakPasswordWithoutPrintingIt() {
        assertThatThrownBy(() -> run("root", "weakpass")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("password").hasMessageNotContaining("weakpass");
    }

    private void run(String username, String password) {
        new AdminBootstrap(new AdminProperties(username, username + "@example.com", password),
                users, passwordEncoder, validator).run(null);
    }
}
