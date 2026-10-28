package com.vbank.account;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AccountRepository extends JpaRepository<Account, Long> {
    Optional<Account> findFirstByUserIdOrderByIdAsc(Long userId);
    boolean existsByAccountNumber(String accountNumber);
}
