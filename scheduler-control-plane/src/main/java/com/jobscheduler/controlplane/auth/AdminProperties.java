package com.jobscheduler.controlplane.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** The first administrator. All values are blank when none should be created. */
@ConfigurationProperties("jobscheduler.security.admin")
public record AdminProperties(String username, String email, String password) {

    @Override
    public String toString() {
        return "AdminProperties[username=" + username + ", email=***, password=***]";
    }
}
