package com.jobscheduler.controlplane.error;

/** One invalid input. The rejected value is left out because it may be sensitive. */
public record FieldProblem(String field, String message) {
}
