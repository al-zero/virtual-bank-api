package com.vbank.rail;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** A verified webhook, stored once per provider event id. */
@Entity
@Table(name = "provider_events")
@Getter
@Setter
@NoArgsConstructor
public class ProviderEvent {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String provider;
    private String eventId;
    private String eventType;
    private String payload;
    private Instant receivedAt;
    private Instant processedAt;
}
