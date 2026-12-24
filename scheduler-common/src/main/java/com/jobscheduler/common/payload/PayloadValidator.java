package com.jobscheduler.common.payload;

import com.jobscheduler.common.domain.JobType;
import jakarta.validation.Validator;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

public class PayloadValidator {

    /** Strict, so that a misspelled field is reported instead of being ignored. */
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();

    private final Validator validator;

    public PayloadValidator(Validator validator) {
        this.validator = validator;
    }

    /** @return every problem found, or an empty list if the payload is valid for the type */
    public List<PayloadProblem> validate(JobType type, JsonNode payload) {
        if (payload == null || !payload.isObject()) {
            return List.of(new PayloadProblem("", "must be a JSON object"));
        }
        if (!isStorable(payload)) {
            return List.of(new PayloadProblem("", "contains a null character or invalid Unicode"));
        }
        JobPayload typed;
        try {
            typed = MAPPER.treeToValue(payload, classFor(type));
        } catch (JacksonException e) {
            return List.of(new PayloadProblem(path(e), "is unknown or has an invalid value"));
        }
        List<PayloadProblem> problems = new ArrayList<>();
        validator.validate(typed).forEach(violation ->
                problems.add(new PayloadProblem(violation.getPropertyPath().toString(), violation.getMessage())));
        problems.addAll(typed.furtherProblems());
        problems.sort(Comparator.comparing(PayloadProblem::field).thenComparing(PayloadProblem::message));
        return problems;
    }

    /** Reads a stored payload, which may have become invalid if the rules changed after it was submitted. */
    public JobPayload parse(JobType type, String payload) throws InvalidPayloadException {
        JsonNode json = MAPPER.readTree(payload);
        List<PayloadProblem> problems = validate(type, json);
        if (!problems.isEmpty()) {
            throw new InvalidPayloadException(problems);
        }
        return MAPPER.treeToValue(json, classFor(type));
    }

    private static Class<? extends JobPayload> classFor(JobType type) {
        return switch (type) {
            case HTTP_REQUEST -> HttpRequestPayload.class;
            case REPORT_GENERATION -> ReportGenerationPayload.class;
            case DATA_PROCESSING -> DataProcessingPayload.class;
            case SIMULATED -> SimulatedPayload.class;
        };
    }

    private static String path(JacksonException e) {
        return e.getPath().stream()
                .map(reference -> reference.getPropertyName() == null
                        ? String.valueOf(reference.getIndex()) : reference.getPropertyName())
                .collect(Collectors.joining("."));
    }

    /** PostgreSQL rejects null characters and unpaired surrogates in jsonb. */
    private static boolean isStorable(JsonNode node) {
        CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder();
        if (node.isString()) {
            return isStorable(node.stringValue(), encoder);
        }
        return node.propertyNames().stream().allMatch(name -> isStorable(name, encoder))
                && node.values().stream().allMatch(PayloadValidator::isStorable);
    }

    private static boolean isStorable(String text, CharsetEncoder encoder) {
        return text.indexOf('\0') < 0 && encoder.canEncode(text);
    }
}
