package com.example.taskmanager.exception;

// Self-service password change without the correct current password (threat #12).
public class CurrentPasswordMismatchException extends RuntimeException {
    public CurrentPasswordMismatchException() {
        super("Current password is missing or incorrect");
    }
}
