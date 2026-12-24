package com.jobscheduler.common.payload;

/**
 * @param field path within the payload, empty if the problem concerns the payload as a whole
 */
public record PayloadProblem(String field, String message) {
}
