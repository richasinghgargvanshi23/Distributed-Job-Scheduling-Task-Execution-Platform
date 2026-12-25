package com.jobscheduler.controlplane.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param enabled whether anyone may create an account; existing accounts work either way
 */
@ConfigurationProperties("jobscheduler.security.registration")
public record RegistrationProperties(@DefaultValue("true") boolean enabled) {
}
