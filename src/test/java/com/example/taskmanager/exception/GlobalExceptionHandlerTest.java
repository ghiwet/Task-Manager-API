package com.example.taskmanager.exception;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler(new SimpleMeterRegistry());

    @Test
    void generalHandlerReturnsGenericMessageAndDoesNotLeakInternals() {
        ProblemDetail problem = handler.handleGeneral(
                new RuntimeException("ERROR: duplicate key value violates unique constraint \"uk_users_secret\""));

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR.value(), problem.getStatus());
        assertEquals("Internal server error", problem.getDetail());
        assertFalse(String.valueOf(problem.getDetail()).contains("constraint"),
                "internal exception text must never leak to the client");
    }

    @Test
    void methodValidationFailureIsBadRequestWithoutEchoingTheValue() {
        ProblemDetail problem = handler.handleConstraintViolation(
                new jakarta.validation.ConstraintViolationException("search.q: size must be between 0 and 200 (secret-query)", java.util.Set.of()));

        assertEquals(HttpStatus.BAD_REQUEST.value(), problem.getStatus());
        assertFalse(String.valueOf(problem.getDetail()).contains("secret-query"));
    }

    @Test
    void optimisticLockFailureMapsToConflict() {
        ProblemDetail problem = handler.handleOptimisticLock(
                new ObjectOptimisticLockingFailureException("Task", 1L));

        assertEquals(HttpStatus.CONFLICT.value(), problem.getStatus());
        assertNotNull(problem.getDetail());
    }

    @Test
    void constraintViolationMapsToConflictWithoutLeakingSql() {
        ProblemDetail problem = handler.handleDataIntegrity(new DataIntegrityViolationException(
                "ERROR: new row violates check constraint \"chk_tasks_description_length\""));

        assertEquals(HttpStatus.CONFLICT.value(), problem.getStatus());
        assertFalse(String.valueOf(problem.getDetail()).contains("constraint"));
    }
}
