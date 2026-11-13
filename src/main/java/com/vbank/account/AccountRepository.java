package com.vbank.account;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AccountRepository extends JpaRepository<Account, Long> {
    Optional<Account> findFirstByUserIdOrderByIdAsc(Long userId);
    List<Account> findByUserIdOrderByIdAsc(Long userId);
    Optional<Account> findByAccountNumber(String accountNumber);
    Optional<Account> findBySystemCodeAndCurrency(String systemCode, String currency);
    List<Account> findByIdIn(Collection<Long> ids);
    boolean existsByAccountNumber(String accountNumber);
    boolean existsByUserIdAndCurrency(Long userId, String currency);
}
