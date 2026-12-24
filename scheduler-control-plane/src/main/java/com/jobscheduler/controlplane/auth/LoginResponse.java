package com.jobscheduler.controlplane.auth;

import java.time.Instant;

record LoginResponse(String accessToken, String tokenType, Instant expiresAt) {

    /** Spring logs response bodies at DEBUG level. */
    @Override
    public String toString() {
        return "LoginResponse[accessToken=***, expiresAt=" + expiresAt + "]";
    }
}
