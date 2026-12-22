package com.vbank.fx;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FxQuoteRepository extends JpaRepository<FxQuote, Long> {
    Optional<FxQuote> findByPublicIdAndUserId(String publicId, Long userId);
}
