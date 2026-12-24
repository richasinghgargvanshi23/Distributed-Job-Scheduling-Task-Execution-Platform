package com.jobscheduler.controlplane.error;

import com.jobscheduler.controlplane.monitoring.CorrelationIdFilter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import org.hibernate.TransactionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.jpa.JpaSystemException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.validation.FieldError;
import org.springframework.validation.method.ParameterErrors;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.databind.exc.InvalidFormatException;

/** Turns every failure, including those raised by the security filters, into a problem response. */
@RestControllerAdvice
class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler
    ResponseEntity<Object> handle(ApiException e) {
        return problem(e.status(), e.code(), e.getMessage(), e.headers());
    }

    @ExceptionHandler
    ResponseEntity<Object> handle(InvalidRequestException e) {
        return ResponseEntity.badRequest().body(invalid(e.problems()));
    }

    @ExceptionHandler
    ResponseEntity<Object> handle(AuthenticationException e) {
        // The reason a token was rejected is logged but not returned, because it helps an attacker more than a user.
        log.debug("Authentication failed: {}", e.getMessage());
        return e instanceof OAuth2AuthenticationException
                ? handle(ApiException.unauthorized("INVALID_TOKEN", "The access token is invalid or has expired"))
                : handle(ApiException.unauthorized("AUTHENTICATION_REQUIRED", "An access token is required"));
    }

    @ExceptionHandler
    ResponseEntity<Object> handle(AccessDeniedException e) {
        return problem(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Your role does not allow this", new HttpHeaders());
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, CannotCreateTransactionException.class})
    ResponseEntity<Object> handleDatabaseOutage(Exception e) {
        log.error("The database is unavailable", e);
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE",
                "The service is temporarily unavailable", new HttpHeaders());
    }

    /** A lost connection also makes the rollback fail, and that failure hides the original one. */
    @ExceptionHandler
    ResponseEntity<Object> handle(JpaSystemException e) {
        return e.getCause() instanceof TransactionException ? handleDatabaseOutage(e) : handleUnexpected(e);
    }

    @ExceptionHandler
    ResponseEntity<Object> handleUnexpected(Exception e) {
        log.error("Unhandled exception", e);
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                "An unexpected error occurred", new HttpHeaders());
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException e, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        return handleExceptionInternal(e, invalid(fieldProblems(e.getFieldErrors())), headers, status, request);
    }

    /** Raised instead of the above when a controller method also constrains simple parameters. */
    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(
            HandlerMethodValidationException e, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<FieldProblem> problems = new ArrayList<>();
        for (ParameterValidationResult result : e.getParameterValidationResults()) {
            if (result instanceof ParameterErrors errors) {
                problems.addAll(fieldProblems(errors.getFieldErrors()));
            } else {
                RequestHeader header = result.getMethodParameter().getParameterAnnotation(RequestHeader.class);
                String name = header == null ? result.getMethodParameter().getParameterName() : header.name();
                result.getResolvableErrors().forEach(error ->
                        problems.add(new FieldProblem(name, error.getDefaultMessage())));
            }
        }
        return handleExceptionInternal(e, invalid(problems), headers, status, request);
    }

    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(
            HttpMessageNotReadableException e, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        if (e.getCause() instanceof StreamConstraintsException) {
            return problem(HttpStatus.CONTENT_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                    "The request is too large or too deeply nested", headers);
        }
        // A value of the wrong type has a path; text that is not JSON at all does not.
        if (e.getCause() instanceof JacksonException cause && !cause.getPath().isEmpty()) {
            String field = cause.getPath().stream().map(JacksonException.Reference::getPropertyName)
                    .filter(Objects::nonNull).collect(Collectors.joining("."));
            return handleExceptionInternal(e, invalid(List.of(new FieldProblem(field, expectation(cause)))),
                    headers, status, request);
        }
        return super.handleHttpMessageNotReadable(e, headers, status, request);
    }

    private static String expectation(JacksonException e) {
        return e instanceof InvalidFormatException format && format.getTargetType().isEnum()
                ? "must be one of " + Arrays.toString(format.getTargetType().getEnumConstants())
                : "has an invalid value";
    }

    private static List<FieldProblem> fieldProblems(List<FieldError> errors) {
        // Field and message only: the rejected value may be a password.
        return errors.stream().map(error -> new FieldProblem(error.getField(), error.getDefaultMessage())).toList();
    }

    private static ProblemDetail invalid(List<FieldProblem> problems) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "The request is invalid");
        body.setProperty("code", "VALIDATION_FAILED");
        body.setProperty("errors", problems.stream()
                .sorted(Comparator.comparing(FieldProblem::field).thenComparing(FieldProblem::message)).toList());
        body.setProperty("correlationId", MDC.get(CorrelationIdFilter.MDC_KEY));
        return body;
    }

    /** Every exception that Spring MVC itself raises ends here. */
    @Override
    protected ResponseEntity<Object> createResponseEntity(
            Object body, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        if (body instanceof ProblemDetail problem) {
            if (problem.getProperties() == null || !problem.getProperties().containsKey("code")) {
                HttpStatus known = HttpStatus.resolve(status.value());
                problem.setProperty("code", known == null ? "ERROR" : known.name());
            }
            problem.setProperty("correlationId", MDC.get(CorrelationIdFilter.MDC_KEY));
        }
        return super.createResponseEntity(body, headers, status, request);
    }

    private ResponseEntity<Object> problem(HttpStatus status, String code, String detail, HttpHeaders headers) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        body.setProperty("correlationId", MDC.get(CorrelationIdFilter.MDC_KEY));
        ResponseEntity.BodyBuilder response = ResponseEntity.status(status).headers(headers);
        if (status == HttpStatus.UNAUTHORIZED) {
            response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        }
        return response.body(body);
    }
}
