package com.vbank.auth;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public final class AuthDtos {
    private AuthDtos() {}

    public record RegisterRequest(
            @NotBlank @Size(max = 120) String fullName,
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Pattern(regexp = "^\\+[1-9]\\d{7,14}$", message = "must be in international format, e.g. +263771234567") String mobile,
            @NotBlank @Size(min = 8, max = 72, message = "must be 8 to 72 characters")
            @Pattern(regexp = "^(?=.*[A-Za-z])(?=.*\\d).+$", message = "must contain a letter and a digit") String password) {}

    public record RegisterResponse(Long userId, String status, String message) {}

    public record LoginRequest(@NotBlank @Email String email, @NotBlank String password) {}

    public record TokenResponse(String accessToken, String refreshToken, long expiresInSeconds, String tokenType) {}

    public record RefreshRequest(@NotBlank String refreshToken) {}

    public record VerifyMobileRequest(@NotBlank @Email String email, @NotBlank @Pattern(regexp = "^\\d{6}$") String code) {}

    public record ResendRequest(@NotBlank @Email String email, @NotBlank @Pattern(regexp = "^(EMAIL|MOBILE)$") String channel) {}

    public record ForgotPasswordRequest(@NotBlank @Email String email) {}

    public record ResetPasswordRequest(
            @NotBlank String token,
            @NotBlank @Size(min = 8, max = 72, message = "must be 8 to 72 characters")
            @Pattern(regexp = "^(?=.*[A-Za-z])(?=.*\\d).+$", message = "must contain a letter and a digit") String newPassword) {}

    public record MessageResponse(String message) {}
}
