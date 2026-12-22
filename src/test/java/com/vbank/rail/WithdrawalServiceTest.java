package com.vbank.rail;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.vbank.account.Account;
import com.vbank.account.AccountKind;
import com.vbank.account.AccountRepository;
import com.vbank.account.AccountService;
import com.vbank.account.AccountStatus;
import com.vbank.audit.AuditService;
import com.vbank.common.ApiException;
import com.vbank.config.AppProperties;
import com.vbank.events.EventPublisher;
import com.vbank.ledger.LedgerEntryRepository;
import com.vbank.ledger.LedgerService;
import com.vbank.ledger.LedgerTransaction;
import com.vbank.ledger.LedgerTransactionRepository;
import com.vbank.ledger.TransactionType;
import com.vbank.pin.PinService;
import com.vbank.rail.PaymentRailAdapter.PayoutDestination;
import com.vbank.rail.PaymentRailAdapter.PayoutResult;
import com.vbank.rail.PaymentRailAdapter.PayoutStatus;
import com.vbank.rail.WithdrawalService.StartWithdrawal;
import com.vbank.rail.WithdrawalService.WithdrawalView;
import com.vbank.transfer.TransferLimits;
import com.vbank.user.User;
import com.vbank.user.UserRepository;
import com.vbank.user.UserStatus;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class WithdrawalServiceTest {
    private static final long USER = 7L;

    /** A rail that pays out to an email; each test decides what it answers. */
    static class FakeRail implements PaymentRailAdapter {
        final List<String> requestIds = new ArrayList<>();
        PayoutResult nextPayout;
        RuntimeException payoutFails;
        PayoutResult nextStatus;

        @Override public String code() { return "FAKE"; }
        @Override public String displayName() { return "Fake Pay"; }
        @Override public boolean canPayIn() { return false; }
        @Override public boolean canPayOut() { return true; }
        @Override public Set<String> currencies() { return Set.of("USD"); }
        @Override public PayoutDestination payoutDestination() { return PayoutDestination.EMAIL; }
        @Override public PayInSession startPayIn(String r, Money a, String u, String c) { throw new UnsupportedOperationException(); }
        @Override public CaptureResult capturePayIn(String p, Money e) { throw new UnsupportedOperationException(); }
        @Override public Optional<RailEvent> verifyWebhook(Map<String, String> h, String b) { return Optional.empty(); }

        @Override
        public PayoutResult payOut(String requestId, Money amount, String destination, String note) {
            requestIds.add(requestId);
            if (payoutFails != null) {
                RuntimeException e = payoutFails;
                payoutFails = null; // only the first try
                throw e;
            }
            return nextPayout;
        }

        @Override
        public PayoutResult payoutStatus(String providerReference) {
            return nextStatus;
        }
    }

    private final FakeRail rail = new FakeRail();
    private final Map<Long, RailTransfer> rows = new HashMap<>();
    private final Map<Long, Account> accountRows = new HashMap<>();
    private final List<LedgerTransaction> postings = new ArrayList<>();
    private final AtomicLong ids = new AtomicLong(100);
    private final PinService pins = mock(PinService.class);
    private Account customer;
    private WithdrawalService service;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(Instant.parse("2026-11-13T10:00:00Z"), ZoneOffset.UTC);

        RailTransferRepository transfers = mock(RailTransferRepository.class);
        when(transfers.saveAndFlush(any())).thenAnswer(i -> store(i.getArgument(0)));
        when(transfers.save(any())).thenAnswer(i -> store(i.getArgument(0)));
        when(transfers.findById(any())).thenAnswer(i -> Optional.ofNullable(rows.get((Long) i.getArgument(0))));
        when(transfers.findByUserIdAndIdempotencyKey(any(), any())).thenAnswer(i -> rows.values().stream()
                .filter(t -> i.getArgument(1).equals(t.getIdempotencyKey())).findFirst());
        when(transfers.findByPublicIdAndUserId(any(), any())).thenAnswer(i -> rows.values().stream()
                .filter(t -> t.getPublicId().equals(i.getArgument(0))).findFirst());

        customer = account(1L, AccountKind.CUSTOMER, USER, "100.00", "1000234567");
        AccountRepository accounts = mock(AccountRepository.class);
        when(accounts.findById(any())).thenAnswer(i -> Optional.ofNullable(accountRows.get((Long) i.getArgument(0))));
        when(accounts.findByAccountNumber(any())).thenAnswer(i -> accountRows.values().stream()
                .filter(a -> i.getArgument(0).equals(a.getAccountNumber())).findFirst());
        AccountService accountService = mock(AccountService.class);
        when(accountService.systemAccount(any(), any())).thenAnswer(i -> accountRows.values().stream()
                .filter(a -> i.getArgument(0).equals(a.getSystemCode())).findFirst()
                .orElseGet(() -> {
                    Account a = account(ids.incrementAndGet(), AccountKind.SYSTEM, null, "0", null);
                    a.setSystemCode(i.getArgument(0));
                    return a;
                }));

        User user = new User();
        user.setId(USER);
        user.setStatus(UserStatus.ACTIVE);
        UserRepository users = mock(UserRepository.class);
        when(users.findById(USER)).thenReturn(Optional.of(user));

        LedgerTransactionRepository ledgerTx = mock(LedgerTransactionRepository.class);
        when(ledgerTx.save(any())).thenAnswer(i -> {
            LedgerTransaction t = i.getArgument(0);
            t.setId(ids.incrementAndGet());
            postings.add(t);
            return t;
        });
        when(ledgerTx.findById(any())).thenAnswer(i -> postings.stream().filter(p -> p.getId().equals(i.getArgument(0))).findFirst());
        when(ledgerTx.sumOutgoingSince(any(), any(), any())).thenAnswer(i -> postings.stream()
                .filter(p -> p.getSourceAccountId().equals(i.getArgument(0)) && p.getType() == i.getArgument(1))
                .map(LedgerTransaction::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add));
        when(ledgerTx.sumIncomingSince(any(), any(), any())).thenAnswer(i -> postings.stream()
                .filter(p -> p.getDestinationAccountId().equals(i.getArgument(0)) && p.getType() == i.getArgument(1))
                .map(LedgerTransaction::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add));
        LedgerEntryRepository entries = mock(LedgerEntryRepository.class);
        when(entries.save(any())).thenAnswer(i -> i.getArgument(0));

        AppProperties props = new AppProperties(null, null, null, null, null, null,
                new AppProperties.Accounts("USD", Map.of(
                        "USD", new AppProperties.CurrencyLimits(new BigDecimal("1000"), new BigDecimal("150")))),
                null, null, null, null, null);
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        service = new WithdrawalService(transfers, accounts, accountService, users, new LedgerService(ledgerTx, entries, clock),
                ledgerTx, new PaymentRails(List.of(rail)), new TransferLimits(props, ledgerTx, clock), pins,
                mock(AuditService.class), mock(EventPublisher.class), new TransactionTemplate(tm), clock);
    }

    private RailTransfer store(RailTransfer t) {
        if (t.getId() == null) t.setId(ids.incrementAndGet());
        rows.put(t.getId(), t);
        return t;
    }

    private Account account(Long id, AccountKind kind, Long userId, String balance, String number) {
        Account a = new Account();
        a.setId(id);
        a.setKind(kind);
        a.setUserId(userId);
        a.setCurrency("USD");
        a.setBalance(new BigDecimal(balance));
        a.setAccountNumber(number);
        a.setStatus(AccountStatus.ACTIVE);
        accountRows.put(id, a);
        return a;
    }

    private WithdrawalView withdraw(String amount, String key) {
        return service.start(USER, new StartWithdrawal("1000234567", new BigDecimal(amount), "FAKE",
                "Me@Example.com", "482915"), key);
    }

    private BigDecimal balanceOf(String systemCode) {
        return accountRows.values().stream().filter(a -> systemCode.equals(a.getSystemCode()))
                .map(Account::getBalance).findFirst().orElse(BigDecimal.ZERO);
    }

    private static PayoutResult result(PayoutStatus s, String providerStatus, String reason) {
        return new PayoutResult(s, "BATCH-1", providerStatus, reason);
    }

    @Test
    void aPaidWithdrawalLeavesTheAccountAndEndsAtTheRail() {
        rail.nextPayout = result(PayoutStatus.COMPLETED, "SUCCESS", null);

        WithdrawalView v = withdraw("30.00", null);

        assertEquals(RailTransferStatus.COMPLETED, v.status());
        assertEquals("me@example.com", v.destination());
        assertEquals(0, customer.getBalance().compareTo(new BigDecimal("70.00")));
        assertEquals(0, balanceOf(WithdrawalService.HOLD).signum(), "nothing left on hold");
        assertEquals(0, balanceOf("FAKE").compareTo(new BigDecimal("30.00")), "the rail account paid it out");
        assertEquals(List.of(TransactionType.PAYOUT, TransactionType.PAYOUT_SENT),
                postings.stream().map(LedgerTransaction::getType).toList());
        verify(pins).verify(USER, "482915");
    }

    @Test
    void aPendingPayoutKeepsTheMoneyHeldUntilTheRailDecides() {
        rail.nextPayout = result(PayoutStatus.PENDING, "PENDING", null);
        WithdrawalView v = withdraw("30.00", null);

        assertEquals(RailTransferStatus.CREATED, v.status());
        assertEquals(0, customer.getBalance().compareTo(new BigDecimal("70.00")));
        assertEquals(0, balanceOf(WithdrawalService.HOLD).compareTo(new BigDecimal("30.00")));

        rail.nextStatus = result(PayoutStatus.COMPLETED, "SUCCESS", null);
        assertEquals(RailTransferStatus.COMPLETED, service.refresh(USER, v.id()).status());
        assertEquals(0, balanceOf(WithdrawalService.HOLD).signum());

        service.refresh(USER, v.id()); // again: nothing more happens
        assertEquals(2, postings.size());
    }

    @Test
    void aRefusedPayoutGivesTheMoneyBack() {
        rail.nextPayout = result(PayoutStatus.FAILED, null, "PayPal payouts are paused");

        WithdrawalView v = withdraw("30.00", null);

        assertEquals(RailTransferStatus.FAILED, v.status());
        assertEquals("PayPal payouts are paused", v.failureReason());
        assertEquals(0, customer.getBalance().compareTo(new BigDecimal("100.00")));
        assertEquals(0, balanceOf(WithdrawalService.HOLD).signum());
        assertEquals(TransactionType.PAYOUT_RETURNED, postings.get(1).getType());
    }

    @Test
    void anUnclearAnswerNeverRefundsAndTheRetryUsesTheSameId() {
        rail.payoutFails = new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "RAIL_UNAVAILABLE", "timeout");

        WithdrawalView v = withdraw("30.00", null);
        assertEquals(RailTransferStatus.CREATED, v.status());
        assertEquals("SENDING", v.providerStatus());
        assertEquals(0, customer.getBalance().compareTo(new BigDecimal("70.00")), "held, not refunded");

        rail.nextPayout = result(PayoutStatus.COMPLETED, "SUCCESS", null);
        assertEquals(RailTransferStatus.COMPLETED, service.refresh(USER, v.id()).status());
        assertEquals(2, rail.requestIds.size());
        assertEquals(rail.requestIds.get(0), rail.requestIds.get(1), "same id, so the rail cannot pay twice");
    }

    @Test
    void theSameIdempotencyKeyDoesNotTakeTheMoneyTwice() {
        rail.nextPayout = result(PayoutStatus.PENDING, "PENDING", null);
        WithdrawalView first = withdraw("30.00", "k1");
        WithdrawalView again = withdraw("30.00", "k1");

        assertEquals(first.id(), again.id());
        assertEquals(0, customer.getBalance().compareTo(new BigDecimal("70.00")));
        assertEquals(1, rail.requestIds.size());
    }

    @Test
    void withdrawalsShareTheDailyLimitAndReturnedOnesDoNotCount() {
        rail.nextPayout = result(PayoutStatus.FAILED, null, "refused");
        withdraw("90.00", null); // returned: does not use the limit

        rail.nextPayout = result(PayoutStatus.COMPLETED, "SUCCESS", null);
        withdraw("90.00", null);

        ApiException e = assertThrows(ApiException.class, () -> withdraw("61.00", null));
        assertEquals("LIMIT_DAILY", e.getCode());
    }

    @Test
    void refusesBadInputBeforeAnyMoneyMoves() {
        ApiException email = assertThrows(ApiException.class, () -> service.start(USER,
                new StartWithdrawal("1000234567", BigDecimal.TEN, "FAKE", "not-an-email", "482915"), null));
        assertEquals("INVALID_DESTINATION", email.getCode());

        ApiException funds = assertThrows(ApiException.class, () -> withdraw("100.01", null));
        assertEquals("INSUFFICIENT_FUNDS", funds.getCode());

        doThrow(new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PIN", "Wrong PIN"))
                .when(pins).verify(USER, "482915");
        assertThrows(ApiException.class, () -> withdraw("10.00", null));

        assertTrue(postings.isEmpty());
        assertTrue(rows.isEmpty());
        assertTrue(rail.requestIds.isEmpty());
    }

    // ------------------------------------------------------------------ moves

    private RailTransfer arrivedMove(String amount) {
        RailTransfer in = new RailTransfer();
        in.setPublicId("3f2b8c1e-5d6a-4b7c-9e8f-0a1b2c3d4e5f");
        in.setUserId(USER);
        in.setAccountId(customer.getId());
        in.setRail("PAYPAL");
        in.setDirection(RailDirection.IN);
        in.setAmount(new BigDecimal(amount));
        in.setCurrency("USD");
        in.setStatus(RailTransferStatus.COMPLETED);
        in.setOnwardRail("FAKE");
        in.setOnwardDestination("me@example.com");
        return store(in);
    }

    @Test
    void aMovesOnwardLegIsSentOnceAndLinkedToItsTopUp() {
        rail.nextPayout = result(PayoutStatus.COMPLETED, "SUCCESS", null);
        RailTransfer in = arrivedMove("40.00");

        RailTransfer out = service.startOnward(in);
        RailTransfer again = service.startOnward(in);

        assertEquals(RailTransferStatus.COMPLETED, out.getStatus());
        assertEquals(out.getId(), in.getOnwardTransferId(), "the top-up points at its onward leg");
        assertEquals(out.getId(), again.getId());
        assertEquals(1, rail.requestIds.size(), "sent once however often the arrival is reported");
        assertEquals(0, customer.getBalance().compareTo(new BigDecimal("60.00")));
        verifyNoInteractions(pins); // the PIN was checked when the move started
    }

    @Test
    void aMoveOverTheLimitsIsRefusedUpFrontAndItsOnwardLegNeverHoldsMoney() {
        ApiException early = assertThrows(ApiException.class,
                () -> service.checkOnward(customer, "FAKE", "me@example.com", new BigDecimal("200.00")));
        assertEquals("LIMIT_DAILY", early.getCode());
        ApiException bad = assertThrows(ApiException.class,
                () -> service.checkOnward(customer, "FAKE", "not-an-email", BigDecimal.TEN));
        assertEquals("INVALID_DESTINATION", bad.getCode());
        assertEquals("me@example.com", service.checkOnward(customer, "FAKE", " Me@Example.com ", BigDecimal.TEN));

        ApiException late = assertThrows(ApiException.class, () -> service.startOnward(arrivedMove("200.00")));
        assertEquals("LIMIT_DAILY", late.getCode());
        assertTrue(postings.isEmpty());
        assertTrue(rail.requestIds.isEmpty());
    }
}
