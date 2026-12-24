package com.jobscheduler.controlplane.auth;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

record RegisterRequest(
        @NotNull @Pattern(regexp = USERNAME_PATTERN, message = USERNAME_MESSAGE) String username,
        @NotBlank @Email @Size(max = 254) String email,
        @NotBlank @Size(min = MIN_PASSWORD_LENGTH) @MaxUtf8Bytes(MAX_PASSWORD_BYTES) String password) {

    static final String USERNAME_PATTERN = "[A-Za-z0-9._-]{3,50}";
    static final String USERNAME_MESSAGE = "must be 3 to 50 letters, digits, dots, underscores or hyphens";
    static final int MIN_PASSWORD_LENGTH = 12;
    static final int MAX_PASSWORD_BYTES = 72;

    /** Spring logs request bodies at DEBUG level. */
    @Override
    public String toString() {
        return "RegisterRequest[username=" + username + ", email=***, password=***]";
    }
}
