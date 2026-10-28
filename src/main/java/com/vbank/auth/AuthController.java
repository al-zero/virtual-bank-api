package com.vbank.auth;

import com.vbank.auth.AuthDtos.*;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    private final AuthService auth;
    private final ActivationService activation;

    public AuthController(AuthService auth, ActivationService activation) {
        this.auth = auth;
        this.activation = activation;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public RegisterResponse register(@Valid @RequestBody RegisterRequest r) {
        return auth.register(r);
    }

    @GetMapping("/verify-email")
    public MessageResponse verifyEmail(@RequestParam String token) {
        activation.verifyEmail(token);
        return new MessageResponse("Email verified");
    }

    /** Link from the SMS. */
    @GetMapping("/verify-mobile")
    public MessageResponse verifyMobileLink(@RequestParam String token) {
        activation.verifyMobileLink(token);
        return new MessageResponse("Mobile number verified");
    }

    /** Six-digit code typed in the app. */
    @PostMapping("/verify-mobile")
    public MessageResponse verifyMobileCode(@Valid @RequestBody VerifyMobileRequest r) {
        activation.verifyMobileCode(r.email(), r.code());
        return new MessageResponse("Mobile number verified");
    }

    @PostMapping("/resend-activation")
    public ResponseEntity<MessageResponse> resend(@Valid @RequestBody ResendRequest r) {
        activation.resend(r.email(), r.channel());
        return ResponseEntity.accepted().body(new MessageResponse("If the account exists and is not yet verified, a new message was sent"));
    }

    @PostMapping("/login")
    public TokenResponse login(@Valid @RequestBody LoginRequest r) {
        return auth.login(r);
    }

    @PostMapping("/refresh")
    public TokenResponse refresh(@Valid @RequestBody RefreshRequest r) {
        return auth.refresh(r.refreshToken());
    }

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(@Valid @RequestBody RefreshRequest r) {
        auth.logout(r.refreshToken());
    }

    @PostMapping("/forgot-password")
    public ResponseEntity<MessageResponse> forgot(@Valid @RequestBody ForgotPasswordRequest r) {
        auth.forgotPassword(r.email());
        return ResponseEntity.accepted().body(new MessageResponse("If that email is registered, a reset link was sent"));
    }

    @PostMapping("/reset-password")
    public MessageResponse reset(@Valid @RequestBody ResetPasswordRequest r) {
        auth.resetPassword(r.token(), r.newPassword());
        return new MessageResponse("Password updated. Sign in with your new password.");
    }
}
