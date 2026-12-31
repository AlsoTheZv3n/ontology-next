package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/**
 * Turns every failure into a problem response (RFC 9457) with the fields {@code code},
 * {@code requestId} and, where available, {@code errors}.
 */
@RestControllerAdvice
@Slf4j
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    public static final String REQUEST_ID = "requestId";

    @ExceptionHandler(OntologyException.class)
    public ResponseEntity<Object> handleExpected(OntologyException ex) {
        return problem(ex.code(), ex.getMessage(), ex.details());
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Object> handleDenied(AccessDeniedException ex) {
        return problem(ErrorCode.FORBIDDEN, "You do not have permission to do this", List.of());
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<Object> handleUnauthenticated(AuthenticationException ex) {
        return problem(ErrorCode.UNAUTHENTICATED, "Authentication required", List.of());
    }

    /** Constraint names and values stay in the log; the caller learns only that there is a conflict. */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<Object> handleIntegrity(DataIntegrityViolationException ex) {
        log.warn("Integrity violation: {}", ex.getMostSpecificCause().getMessage());
        ErrorCode code = codeOf(ex);
        return problem(code, messageOf(code), List.of());
    }

    /** A missing or malformed value is the caller's mistake; everything else collides with other data. */
    public static ErrorCode codeOf(DataIntegrityViolationException ex) {
        String state = ex.getMostSpecificCause() instanceof SQLException sql ? sql.getSQLState() : null;
        boolean invalid = state != null && (state.startsWith("22") || state.equals("23502") || state.equals("23514"));
        return invalid ? ErrorCode.VALIDATION_FAILED : ErrorCode.CONFLICT;
    }

    public static String messageOf(ErrorCode code) {
        return code == ErrorCode.CONFLICT ? "The change conflicts with existing data" : "A value is missing or not allowed";
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleUnexpected(Exception ex) {
        log.error("Unhandled error", ex);
        return problem(ErrorCode.INTERNAL, "Unexpected error", List.of());
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<Map<String, Object>> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(e -> Map.<String, Object>of("field", e.getField(), "message", String.valueOf(e.getDefaultMessage())))
                .toList();
        return problem(ErrorCode.VALIDATION_FAILED, "The request contains invalid fields", errors);
    }

    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(
            HttpMessageNotReadableException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        // What a request object finds wrong with itself while it is read
        for (Throwable cause = ex.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof OntologyException e) return problem(e.code(), e.getMessage(), e.details());
        }
        return problem(ErrorCode.INVALID_REQUEST, "The request body is missing or cannot be read", List.of());
    }

    /** Everything Spring MVC maps itself, such as an unknown path or a wrong method. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception ex, Object body, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail detail = body instanceof ProblemDetail p ? p : ProblemDetail.forStatus(status);
        ErrorCode code = status.value() == 404 ? ErrorCode.NOT_FOUND
                : status.is5xxServerError() ? ErrorCode.INTERNAL : ErrorCode.INVALID_REQUEST;
        return ResponseEntity.status(status).headers(headers).body(extend(detail, code, List.of()));
    }

    static ResponseEntity<Object> problem(ErrorCode code, String message, List<?> errors) {
        ProblemDetail detail = ProblemDetail.forStatusAndDetail(HttpStatusCode.valueOf(code.status()), message);
        return ResponseEntity.status(code.status()).body(extend(detail, code, errors));
    }

    private static ProblemDetail extend(ProblemDetail detail, ErrorCode code, List<?> errors) {
        detail.setProperty("code", code.name());
        String requestId = MDC.get(REQUEST_ID);
        if (requestId != null) detail.setProperty(REQUEST_ID, requestId);
        if (!errors.isEmpty()) detail.setProperty("errors", errors);
        return detail;
    }
}
