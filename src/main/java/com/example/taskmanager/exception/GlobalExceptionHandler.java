package com.example.taskmanager.exception;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.core.PropertyReferenceException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.FieldError;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Maps exceptions to RFC 9457 problem details. Spring MVC's own exceptions (unreadable body, wrong method
 * or content type, a path variable of the wrong type, unknown path...) go through
 * {@link ResponseEntityExceptionHandler}, so a request the client got wrong is a 4xx, not the catch-all
 * 500. Details never echo the request body or a rejected value (they can carry task text, threat #35).
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final MeterRegistry meterRegistry;

    public GlobalExceptionHandler(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @ExceptionHandler(TaskNotFoundException.class)
    public ProblemDetail handleTaskNotFound(TaskNotFoundException ex) {
        meterRegistry.counter("http.errors.total", "type", "TaskNotFoundException", "status", "404").increment();
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
    }

    @ExceptionHandler(AppUserNotFoundException.class)
    public ProblemDetail handleUserNotFound(AppUserNotFoundException ex) {
        meterRegistry.counter("http.errors.total", "type", "AppUserNotFoundException", "status", "404").increment();
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex, HttpHeaders headers,
                                                                  HttpStatusCode status, WebRequest request) {
        Map<String, String> fieldErrors = new LinkedHashMap<>();
        for (FieldError error : ex.getBindingResult().getFieldErrors()) {
            fieldErrors.putIfAbsent(error.getField(), error.getDefaultMessage());
        }
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Validation failed");
        problem.setProperty("errors", fieldErrors);
        return handleExceptionInternal(ex, problem, headers, status, request);
    }

    // Every Spring MVC exception lands here: count it and replace details that would echo the request.
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode statusCode, WebRequest request) {
        meterRegistry.counter("http.errors.total", "type", ex.getClass().getSimpleName(),
                "status", String.valueOf(statusCode.value())).increment();
        if (statusCode.is5xxServerError()) {
            // Class only: e.g. a JSON write failure's message can quote field values (threat #35).
            log.error("Request failed: {}", ex.getClass().getName());
        }
        // ErrorResponse exceptions (e.g. NoResourceFoundException) arrive without a body; resolve it as Spring would.
        if (body == null && ex instanceof ErrorResponse errorResponse) {
            body = errorResponse.updateAndGetBody(getMessageSource(), LocaleContextHolder.getLocale());
        }
        if (body instanceof ProblemDetail problem && statusCode.is4xxClientError()) {
            if (ex instanceof HttpMessageNotReadableException) {
                problem.setDetail("Malformed request body");
            } else if (ex instanceof TypeMismatchException mismatch) {
                problem.setDetail(mismatch.getPropertyName() == null ? "Invalid parameter value"
                        : "Invalid value for '" + mismatch.getPropertyName() + "'");
            } else if (ex instanceof NoResourceFoundException || ex instanceof NoHandlerFoundException) {
                problem.setDetail("Resource not found");
            }
        }
        return super.handleExceptionInternal(ex, body, headers, statusCode, request);
    }

    @ExceptionHandler(IllegalStateException.class)
    public ProblemDetail handleIllegalState(IllegalStateException ex) {
        meterRegistry.counter("http.errors.total", "type", "IllegalStateException", "status", "409").increment();
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
    }

    @ExceptionHandler(CurrentPasswordMismatchException.class)
    public ProblemDetail handleCurrentPasswordMismatch(CurrentPasswordMismatchException ex) {
        meterRegistry.counter("http.errors.total", "type", "CurrentPasswordMismatchException", "status", "403").increment();
        return ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, ex.getMessage());
    }

    @ExceptionHandler(PasswordChangeLockedException.class)
    public ProblemDetail handlePasswordChangeLocked(PasswordChangeLockedException ex) {
        meterRegistry.counter("http.errors.total", "type", "PasswordChangeLockedException", "status", "429").increment();
        return ProblemDetail.forStatusAndDetail(HttpStatus.TOO_MANY_REQUESTS, ex.getMessage());
    }

    @ExceptionHandler(PasswordChangeUnavailableException.class)
    public ProblemDetail handlePasswordChangeUnavailable(PasswordChangeUnavailableException ex) {
        log.warn("Password change refused: attempt limiter unavailable ({})", ex.getCause().getClass().getName());
        meterRegistry.counter("http.errors.total", "type", "PasswordChangeUnavailableException", "status", "503").increment();
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
    }

    // @PreAuthorize denials throw inside the method, so the catch-all would make them 500s, not 403s.
    @ExceptionHandler(AccessDeniedException.class)
    public ProblemDetail handleAccessDenied(AccessDeniedException ex) {
        meterRegistry.counter("http.errors.total", "type", "AccessDeniedException", "status", "403").increment();
        return ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, "Access denied");
    }

    // Concurrent modification of an @Version-guarded entity is a client-retriable conflict, not a 500.
    @ExceptionHandler(ObjectOptimisticLockingFailureException.class)
    public ProblemDetail handleOptimisticLock(ObjectOptimisticLockingFailureException ex) {
        meterRegistry.counter("http.errors.total", "type", "ObjectOptimisticLockingFailureException", "status", "409").increment();
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "The resource was modified by another request. Reload the latest version and retry.");
    }

    // ?sort= naming a property the entity doesn't have is a bad request, not a 500.
    @ExceptionHandler(PropertyReferenceException.class)
    public ProblemDetail handleUnknownSortProperty(PropertyReferenceException ex) {
        meterRegistry.counter("http.errors.total", "type", "PropertyReferenceException", "status", "400").increment();
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Unknown sort property");
    }

    // A write that breaks a DB constraint is the client's conflict, not a server error; no SQL is echoed.
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ProblemDetail handleDataIntegrity(DataIntegrityViolationException ex) {
        meterRegistry.counter("http.errors.total", "type", "DataIntegrityViolationException", "status", "409").increment();
        // The cause can quote row values (threat #35), so only at debug.
        log.debug("Constraint violation", ex);
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "The request conflicts with existing data.");
    }

    // Method validation via @Validated/AOP (Spring MVC's own path is HandlerMethodValidationException);
    // the detail never echoes the rejected value.
    @ExceptionHandler(ConstraintViolationException.class)
    public ProblemDetail handleConstraintViolation(ConstraintViolationException ex) {
        meterRegistry.counter("http.errors.total", "type", "ConstraintViolationException", "status", "400").increment();
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Invalid request parameter.");
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleGeneral(Exception ex) {
        meterRegistry.counter("http.errors.total", "type", "Exception", "status", "500").increment();
        // Log server-side; never echo internal exception text (SQL, class names) to the client.
        log.error("Unhandled exception", ex);
        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Internal server error");
    }
}
