package com.example.taskmanager.exception;

// The attempt limiter's store (Redis) is unreachable; password changes fail closed.
public class PasswordChangeUnavailableException extends RuntimeException {
    public PasswordChangeUnavailableException(Throwable cause) {
        super("Password changes are temporarily unavailable", cause);
    }
}
