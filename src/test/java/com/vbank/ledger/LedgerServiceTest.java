package com.vbank.ledger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.vbank.account.Account;
import com.vbank.account.AccountKind;
import com.vbank.common.ApiException;
import com.vbank.ledger.LedgerService.Posting;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LedgerServiceTest {
    private final LedgerTransactionRepository transactions = mock(LedgerTransactionRepository.class);
    private final LedgerEntryRepository entries = mock(LedgerEntryRepository.class);
    private final List<LedgerEntry> saved = new ArrayList<>();
    private LedgerService ledger;

    @BeforeEach
    void setUp() {
        when(transactions.save(any())).thenAnswer(i -> {
            LedgerTransaction t = i.getArgument(0);
            t.setId(99L);
            return t;
        });
        when(entries.save(any())).thenAnswer(i -> {
            saved.add(i.getArgument(0));
            return i.getArgument(0);
        });
        ledger = new LedgerService(transactions, entries,
                Clock.fixed(Instant.parse("2026-10-30T10:00:00Z"), ZoneOffset.UTC));
    }

    private static Account account(long id, AccountKind kind, String currency, String balance) {
        Account a = new Account();
        a.setId(id);
        a.setKind(kind);
        a.setCurrency(currency);
        a.setBalance(new BigDecimal(balance));
        return a;
    }

    private static Posting transfer(Account from, Account to, String amount) {
        return new Posting(TransactionType.TRANSFER, from, to, new BigDecimal(amount), null, 1L, null);
    }

    @Test
    void writesBalancedEntriesAndUpdatesBothBalances() {
        Account a = account(1, AccountKind.CUSTOMER, "USD", "100.00");
        Account b = account(2, AccountKind.CUSTOMER, "USD", "5.00");

        LedgerTransaction t = ledger.post(transfer(a, b, "40.25"));

        assertEquals(2, saved.size());
        assertEquals(0, saved.stream().map(LedgerEntry::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add).signum());
        assertEquals(new BigDecimal("59.75"), a.getBalance());
        assertEquals(new BigDecimal("45.25"), b.getBalance());
        assertEquals(new BigDecimal("59.75"), saved.get(0).getBalanceAfter());
        assertEquals(new BigDecimal("45.25"), saved.get(1).getBalanceAfter());
        assertTrue(t.getReference().matches("VB261030[2-9A-Z]{8}"));
    }

    @Test
    void refusesToOverdrawCustomer() {
        Account a = account(1, AccountKind.CUSTOMER, "USD", "10.00");
        Account b = account(2, AccountKind.CUSTOMER, "USD", "0");

        ApiException e = assertThrows(ApiException.class, () -> ledger.post(transfer(a, b, "10.01")));
        assertEquals("INSUFFICIENT_FUNDS", e.getCode());
        assertEquals(new BigDecimal("10.00"), a.getBalance());
        assertTrue(saved.isEmpty());
        verifyNoInteractions(transactions);
    }

    @Test
    void exactBalanceCanBeSent() {
        Account a = account(1, AccountKind.CUSTOMER, "USD", "10.00");
        Account b = account(2, AccountKind.CUSTOMER, "USD", "0");
        ledger.post(transfer(a, b, "10.00"));
        assertEquals(0, a.getBalance().signum());
    }

    @Test
    void systemAccountMayGoNegative() {
        Account funding = account(1, AccountKind.SYSTEM, "USD", "0");
        Account b = account(2, AccountKind.CUSTOMER, "USD", "0");
        ledger.post(new Posting(TransactionType.FUNDING, funding, b, new BigDecimal("500"), null, null, null));
        assertEquals(new BigDecimal("-500"), funding.getBalance());
    }

    @Test
    void rejectsCurrencyMismatchSameAccountAndBadAmounts() {
        Account usd = account(1, AccountKind.CUSTOMER, "USD", "100");
        Account zwg = account(2, AccountKind.CUSTOMER, "ZWG", "100");
        assertThrows(IllegalArgumentException.class, () -> ledger.post(transfer(usd, zwg, "1")));
        assertThrows(IllegalArgumentException.class, () -> ledger.post(transfer(usd, usd, "1")));
        Account other = account(3, AccountKind.CUSTOMER, "USD", "0");
        assertThrows(IllegalArgumentException.class, () -> ledger.post(transfer(usd, other, "0")));
        assertThrows(IllegalArgumentException.class, () -> ledger.post(transfer(usd, other, "-1")));
        assertTrue(saved.isEmpty());
    }
}
