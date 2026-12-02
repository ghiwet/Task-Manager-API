package com.example.taskmanager.exception;

// Too many wrong current passwords for this account; self-service changes are paused (threat #12).
public class PasswordChangeLockedException extends RuntimeException {
    public PasswordChangeLockedException() {
        super("Too many incorrect current passwords; try again later");
    }
}
