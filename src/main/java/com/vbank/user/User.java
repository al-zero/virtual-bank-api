package com.vbank.user;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "users")
@Getter
@Setter
@NoArgsConstructor
public class User {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String fullName;
    private String email;
    private String mobile;
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    private UserStatus status = UserStatus.PENDING;

    private int failedAttempts;
    private Instant lockedUntil;
    private Instant emailVerifiedAt;
    private Instant mobileVerifiedAt;

    private String tier = "BASIC";

    // Transaction PIN, with its own failed counter and lock (see PinAttemptPolicy).
    private String pinHash;
    private int pinFailedAttempts;
    private Instant pinLockedUntil;

    private Instant createdAt;
}
