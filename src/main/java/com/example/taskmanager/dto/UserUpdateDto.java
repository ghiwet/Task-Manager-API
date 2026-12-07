package com.example.taskmanager.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Self-service user update. Only the password is bindable — no {@code roles} field, so a caller
 * can't escalate their own privileges. A null password leaves it unchanged. Changing your own
 * password requires {@code currentPassword} (threat #12); an admin resetting another user's doesn't.
 */
public record UserUpdateDto(
        @Size(max = MaxUtf8Bytes.BCRYPT)
        @MaxUtf8Bytes(MaxUtf8Bytes.BCRYPT) // checked against the stored hash: same 72-byte limit
        String currentPassword,
        @Size(min = 8, max = MaxUtf8Bytes.BCRYPT) // chars <= bytes, so this bounds the input before the byte check
        @MaxUtf8Bytes(MaxUtf8Bytes.BCRYPT) // BCrypt's input limit; longer would be a 500 from the encoder
        @Pattern(
                regexp = "^(?=.*[a-z])(?=.*[A-Z])(?=.*\\d)(?=.*[^a-zA-Z0-9]).+$",
                message = "Password must contain an uppercase letter, a lowercase letter, a digit and a special character"
        )
        String password) {
}
