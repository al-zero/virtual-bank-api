package com.vbank.auth;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface VerificationTokenRepository extends JpaRepository<VerificationToken, Long> {
    Optional<VerificationToken> findByTokenHashAndType(String tokenHash, TokenType type);

    List<VerificationToken> findByUserIdAndTypeAndUsedAtIsNull(Long userId, TokenType type);

    long countByUserIdAndTypeInAndCreatedAtAfter(Long userId, Collection<TokenType> types, Instant after);
}
