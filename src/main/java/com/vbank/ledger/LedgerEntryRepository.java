package com.vbank.ledger;

import java.math.BigDecimal;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, Long> {
    Slice<LedgerEntry> findByAccountIdOrderByIdDesc(Long accountId, Pageable pageable);

    List<LedgerEntry> findByTransactionId(Long transactionId);

    @Query("select coalesce(sum(e.amount), 0) from LedgerEntry e where e.accountId = :accountId")
    BigDecimal sumForAccount(Long accountId);

    /** The account's balance as it stood at {@code until}, e.g. to compare with a provider report of that moment. */
    @Query("select coalesce(sum(e.amount), 0) from LedgerEntry e where e.accountId = :accountId and e.createdAt <= :until")
    BigDecimal sumForAccountUntil(Long accountId, java.time.Instant until);
}
