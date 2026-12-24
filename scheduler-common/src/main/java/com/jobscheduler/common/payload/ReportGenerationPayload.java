package com.jobscheduler.common.payload;

import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** A report on the owner's jobs created from {@code from} (inclusive) to {@code to} (exclusive). */
public record ReportGenerationPayload(@NotNull Instant from, @NotNull Instant to) implements JobPayload {

    private static final Duration LONGEST_PERIOD = Duration.ofDays(366);

    /** Far inside the range that PostgreSQL can represent. */
    private static final Instant EARLIEST = Instant.parse("2000-01-01T00:00:00Z");
    private static final Instant LATEST = Instant.parse("2100-01-01T00:00:00Z");

    @Override
    public List<PayloadProblem> furtherProblems() {
        if (from == null || to == null) {
            return List.of();
        }
        if (from.isBefore(EARLIEST) || to.isAfter(LATEST)) {
            return List.of(new PayloadProblem("from", "the period must lie between the years 2000 and 2100"));
        }
        if (!from.isBefore(to)) {
            return List.of(new PayloadProblem("to", "must be after from"));
        }
        if (Duration.between(from, to).compareTo(LONGEST_PERIOD) > 0) {
            return List.of(new PayloadProblem("to", "must be at most 366 days after from"));
        }
        return List.of();
    }
}
