package com.jobscheduler.common.payload;

import java.util.List;
import java.util.stream.Collectors;

public class InvalidPayloadException extends Exception {

    private static final long serialVersionUID = 1L;

    InvalidPayloadException(List<PayloadProblem> problems) {
        super("Invalid payload: " + problems.stream()
                .map(problem -> (problem.field() + " " + problem.message()).strip())
                .collect(Collectors.joining(", ")));
    }
}
