package com.jobscheduler.controlplane.config;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.media.ArraySchema;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import java.util.List;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Lets Swagger UI send an access token, and documents the error responses. Operations are secured unless they declare
 * otherwise.
 */
@Configuration(proxyBeanMethods = false)
@OpenAPIDefinition(
        info = @Info(title = "Distributed Job Scheduler API", version = "v1"),
        security = @SecurityRequirement(name = "accessToken"))
@SecurityScheme(name = "accessToken", type = SecuritySchemeType.HTTP, scheme = "bearer", bearerFormat = "JWT")
class OpenApiConfiguration {

    private static final String PROBLEM = "Problem";

    private static final List<String> ADMIN_PATHS =
            List.of("/api/v1/dead-letters", "/api/v1/workers", "/api/v1/queues", "/api/v1/stats");

    /** Adds the errors that follow from the shape of an operation. The controllers declare the others themselves. */
    @Bean
    OpenApiCustomizer errorResponses() {
        return api -> {
            api.getComponents().addSchemas(PROBLEM, problemSchema());
            api.getPaths().forEach((path, item) -> item.readOperationsMap().forEach((method, operation) ->
                    addErrors(path, method, operation)));
        };
    }

    private static void addErrors(String path, PathItem.HttpMethod method, Operation operation) {
        ApiResponses responses = operation.getResponses();
        boolean hasBody = operation.getRequestBody() != null;
        boolean hasParameters = operation.getParameters() != null && !operation.getParameters().isEmpty();
        boolean hasId = path.contains("{id}");
        boolean readsDeleted = hasParameters && operation.getParameters().stream()
                .anyMatch(parameter -> parameter.getName().equals("includeDeleted"));
        if (hasBody || hasParameters) {
            add(responses, "400", "The request is invalid");
        }
        if (!path.startsWith("/api/v1/auth/") || path.endsWith("/me")) {
            add(responses, "401", "The access token is missing, invalid or expired");
        }
        if (ADMIN_PATHS.stream().anyMatch(path::startsWith)) {
            add(responses, "403", "Only administrators may do this");
        } else if (hasId && method != PathItem.HttpMethod.GET) {
            add(responses, "403", "Only the owner may do this");
        } else if (readsDeleted) {
            add(responses, "403", "Only administrators can read deleted jobs");
        }
        if (hasId) {
            add(responses, "404", "It does not exist or belongs to someone else");
        }
        if (hasBody) {
            add(responses, "413", "The request or its payload is too large");
        }
        add(responses, "503", "The service is temporarily unavailable");
        responses.forEach((status, response) -> {
            if (status.startsWith("4") || status.startsWith("5")) {
                response.setContent(new Content().addMediaType("application/problem+json",
                        new MediaType().schema(new Schema<>().$ref("#/components/schemas/" + PROBLEM))));
            }
        });
    }

    private static void add(ApiResponses responses, String status, String description) {
        responses.putIfAbsent(status, new ApiResponse().description(description));
    }

    private static Schema<?> problemSchema() {
        return new ObjectSchema()
                .addProperty("title", new StringSchema())
                .addProperty("status", new IntegerSchema())
                .addProperty("detail", new StringSchema())
                .addProperty("code", new StringSchema().description("Identifies the error for programs"))
                .addProperty("correlationId", new StringSchema())
                .addProperty("errors", new ArraySchema()
                        .description("The invalid fields, if the code is VALIDATION_FAILED")
                        .items(new ObjectSchema()
                                .addProperty("field", new StringSchema())
                                .addProperty("message", new StringSchema())));
    }
}
