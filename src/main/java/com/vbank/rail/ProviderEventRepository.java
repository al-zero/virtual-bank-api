package com.vbank.rail;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ProviderEventRepository extends JpaRepository<ProviderEvent, Long> {
    Optional<ProviderEvent> findByProviderAndEventId(String provider, String eventId);
}
