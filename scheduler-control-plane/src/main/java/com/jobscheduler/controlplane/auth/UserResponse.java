package com.jobscheduler.controlplane.auth;

import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import java.time.Instant;
import java.util.UUID;

record UserResponse(UUID id, String username, String email, Role role, Instant createdAt) {

    static UserResponse from(User user) {
        return new UserResponse(
                user.getId(), user.getUsername(), user.getEmail(), user.getRole(), user.getCreatedAt());
    }
}
