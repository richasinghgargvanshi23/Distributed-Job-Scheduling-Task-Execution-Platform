package com.jobscheduler.controlplane.auth;

import com.jobscheduler.common.domain.Role;
import java.util.UUID;

/** The authenticated caller. Controllers receive it through {@code @AuthenticationPrincipal}. */
public record CurrentUser(UUID id, String username, Role role) {

    public boolean isAdmin() {
        return role == Role.ADMIN;
    }
}
