package com.vbank.ledger;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface LedgerTransactionRepository extends JpaRepository<LedgerTransaction, Long> {
    Optional<LedgerTransaction> findByInitiatedByAndIdempotencyKey(Long initiatedBy, String idempotencyKey);

    List<LedgerTransaction> findByIdIn(Collection<Long> ids);

    @Query("select coalesce(sum(t.amount), 0) from LedgerTransaction t "
            + "where t.sourceAccountId = :accountId and t.type = :type and t.createdAt >= :since")
    BigDecimal sumOutgoingSince(Long accountId, TransactionType type, Instant since);

    @Query("select coalesce(sum(t.amount), 0) from LedgerTransaction t "
            + "where t.destinationAccountId = :accountId and t.type = :type and t.createdAt >= :since")
    BigDecimal sumIncomingSince(Long accountId, TransactionType type, Instant since);
}
