-- T38: Kafka delivers at least once. Each consumer records the outbox event ids it has handled,
-- so a redelivered event is skipped instead of acted on twice.
CREATE TABLE processed_events (
    id            BIGINT IDENTITY(1,1) PRIMARY KEY,
    consumer      VARCHAR(60)  NOT NULL,
    event_id      BIGINT       NOT NULL,
    processed_at  DATETIME2    NOT NULL,
    CONSTRAINT uq_processed_events UNIQUE (consumer, event_id)
);
