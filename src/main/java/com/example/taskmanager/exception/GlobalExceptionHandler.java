package com.example.taskmanager.exception;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;

@RestControllerAdvice
public class GlobalExceptionHandler {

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

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail handleValidation(MethodArgumentNotValidException ex) {
        meterRegistry.counter("http.errors.total", "type", "MethodArgumentNotValidException", "status", "400").increment();
        Map<String, String> fieldErrors = new LinkedHashMap<>();
        for (FieldError error : ex.getBindingResult().getFieldErrors()) {
            fieldErrors.putIfAbsent(error.getField(), error.getDefaultMessage());
        }
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Validation failed");
        problem.setProperty("errors", fieldErrors);
        return problem;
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

    // Unmapped paths (e.g. an unversioned/old URL) should be a clean 404, not swallowed as a 500.
    @ExceptionHandler(NoResourceFoundException.class)
    public ProblemDetail handleNoResource(NoResourceFoundException ex) {
        meterRegistry.counter("http.errors.total", "type", "NoResourceFoundException", "status", "404").increment();
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "Resource not found");
    }

    // Concurrent modification of an @Version-guarded entity is a client-retriable conflict, not a 500.
    @ExceptionHandler(ObjectOptimisticLockingFailureException.class)
    public ProblemDetail handleOptimisticLock(ObjectOptimisticLockingFailureException ex) {
        meterRegistry.counter("http.errors.total", "type", "ObjectOptimisticLockingFailureException", "status", "409").increment();
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "The resource was modified by another request. Reload the latest version and retry.");
    }

    // A write that breaks a DB constraint is the client's conflict, not a server error; no SQL is echoed.
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ProblemDetail handleDataIntegrity(DataIntegrityViolationException ex) {
        meterRegistry.counter("http.errors.total", "type", "DataIntegrityViolationException", "status", "409").increment();
        // The cause can quote row values (threat #35), so only at debug.
        log.debug("Constraint violation", ex);
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "The request conflicts with existing data.");
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleGeneral(Exception ex) {
        meterRegistry.counter("http.errors.total", "type", "Exception", "status", "500").increment();
        // Log server-side; never echo internal exception text (SQL, class names) to the client.
        log.error("Unhandled exception", ex);
        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Internal server error");
    }
}
