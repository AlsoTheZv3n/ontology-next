package com.nexoai.ontology.adapters.in.graphql;

import com.nexoai.ontology.adapters.in.rest.GlobalExceptionHandler;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import graphql.GraphQLError;
import graphql.GraphqlErrorBuilder;
import graphql.schema.DataFetchingEnvironment;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter;
import org.springframework.graphql.execution.ErrorType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Gives GraphQL errors the same codes as REST problem responses, in {@code extensions.code}. */
@Component
@Slf4j
public class GraphQlErrorResolver extends DataFetcherExceptionResolverAdapter {

    @Override
    protected GraphQLError resolveToSingleError(Throwable ex, DataFetchingEnvironment env) {
        return switch (ex) {
            case OntologyException e -> error(env, e.code(), e.getMessage(), e.details());
            case AccessDeniedException e ->
                    error(env, ErrorCode.FORBIDDEN, "You do not have permission to do this", List.of());
            case AuthenticationException e ->
                    error(env, ErrorCode.UNAUTHENTICATED, "Authentication required", List.of());
            case DataIntegrityViolationException e -> {
                log.warn("Integrity violation: {}", e.getMostSpecificCause().getMessage());
                ErrorCode code = GlobalExceptionHandler.codeOf(e);
                yield error(env, code, GlobalExceptionHandler.messageOf(code), List.of());
            }
            default -> {
                log.error("Unhandled error in GraphQL field {}", env.getExecutionStepInfo().getPath(), ex);
                yield error(env, ErrorCode.INTERNAL, "Unexpected error", List.of());
            }
        };
    }

    private static GraphQLError error(DataFetchingEnvironment env, ErrorCode code, String message, List<?> details) {
        Map<String, Object> extensions = new LinkedHashMap<>();
        extensions.put("code", code.name());
        if (MDC.get("requestId") != null) extensions.put("requestId", MDC.get("requestId"));
        if (!details.isEmpty()) extensions.put("errors", details);
        return GraphqlErrorBuilder.newError(env).message(message).errorType(type(code)).extensions(extensions).build();
    }

    private static ErrorType type(ErrorCode code) {
        return switch (code) {
            case UNAUTHENTICATED -> ErrorType.UNAUTHORIZED;
            case FORBIDDEN -> ErrorType.FORBIDDEN;
            case NOT_FOUND -> ErrorType.NOT_FOUND;
            case INTERNAL, UNAVAILABLE, UPSTREAM_FAILED -> ErrorType.INTERNAL_ERROR;
            default -> ErrorType.BAD_REQUEST;
        };
    }
}
