package com.jobscheduler.controlplane.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

record LoginRequest(
        @NotNull
        @Pattern(regexp = RegisterRequest.USERNAME_PATTERN, message = RegisterRequest.USERNAME_MESSAGE)
        String username,
        @NotBlank @MaxUtf8Bytes(RegisterRequest.MAX_PASSWORD_BYTES) String password) {

    /** Spring logs request bodies at DEBUG level. */
    @Override
    public String toString() {
        return "LoginRequest[username=" + username + ", password=***]";
    }
}
