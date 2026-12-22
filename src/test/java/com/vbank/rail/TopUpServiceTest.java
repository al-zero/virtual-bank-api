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
import com.vbank.rail.PaymentRailAdapter.CaptureResult;
import com.vbank.rail.PaymentRailAdapter.CaptureStatus;
import com.vbank.rail.PaymentRailAdapter.EventKind;
import com.vbank.rail.PaymentRailAdapter.Money;
import com.vbank.rail.PaymentRailAdapter.PayInSession;
import com.vbank.rail.PaymentRailAdapter.RailEvent;
import com.vbank.rail.TopUpService.StartTopUp;
import com.vbank.rail.TopUpService.TopUpView;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class TopUpServiceTest {
    private static final long USER = 7L;

    /** A rail whose answers each test sets. */
    static class FakeRail implements PaymentRailAdapter {
        CaptureResult nextCapture;
        RuntimeException startFails;
        RailEvent nextEvent;
        int captures;
        String lastReturnUrl;

        @Override public String code() { return "FAKE"; }
        @Override public String displayName() { return "Fake Pay"; }
        @Override public boolean canPayIn() { return true; }
        @Override public boolean canPayOut() { return false; }
        @Override public Set<String> currencies() { return Set.of("USD"); }

        @Override
        public PayInSession startPayIn(String requestId, Money amount, String returnUrl, String cancelUrl) {
            if (startFails != null) throw startFails;
            lastReturnUrl = returnUrl;
            return new PayInSession("ORDER-" + requestId.substring(0, 8), "https://pay.example/approve");
        }

        @Override
        public CaptureResult capturePayIn(String providerReference, Money expected) {
            captures++;
            return nextCapture;
        }

        @Override
        public Optional<RailEvent> verifyWebhook(Map<String, String> headers, String rawBody) {
            return Optional.ofNullable(nextEvent);
        }
    }

    /** A rail like EcoCash: approved with a PIN on the phone, no web page. */
    static class FakePhoneRail extends FakeRail {
        String payer;

        @Override public String code() { return "PHONEPAY"; }
        @Override public String displayName() { return "PhonePay"; }
        @Override public PayInMethod payInMethod() { return PayInMethod.PHONE; }

        @Override
        public PayInSession startPayIn(String requestId, Money amount, String returnUrl, String cancelUrl, String payer) {
            this.payer = payer;
            return new PayInSession(requestId, null);
        }

        @Override
        public CaptureResult capturePayIn(String providerReference, Money expected, String payer) {
            captures++;
            return nextCapture;
        }
    }

    private final FakeRail rail = new FakeRail();
    private final FakePhoneRail phoneRail = new FakePhoneRail();
    private final Map<Long, RailTransfer> railRows = new HashMap<>();
    private final Map<Long, Account> accountRows = new HashMap<>();
    private final Map<Long, LedgerTransaction> postings = new HashMap<>();
    private final List<ProviderEvent> eventRows = new ArrayList<>();
    private final AtomicLong ids = new AtomicLong(100);
    private final EventPublisher events = mock(EventPublisher.class);
    private final WithdrawalService withdrawals = mock(WithdrawalService.class);
    private Account customer;
    private Account zwg;
    private TopUpService service;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(Instant.parse("2026-11-13T10:00:00Z"), ZoneOffset.UTC);

        RailTransferRepository transfers = mock(RailTransferRepository.class);
        when(transfers.saveAndFlush(any())).thenAnswer(i -> store(i.getArgument(0)));
        when(transfers.save(any())).thenAnswer(i -> store(i.getArgument(0)));
        when(transfers.findById(any())).thenAnswer(i -> Optional.ofNullable(railRows.get((Long) i.getArgument(0))));
        when(transfers.findByUserIdAndIdempotencyKey(any(), any())).thenAnswer(i -> railRows.values().stream()
                .filter(t -> t.getUserId().equals(i.getArgument(0)) && i.getArgument(1).equals(t.getIdempotencyKey())).findFirst());
        when(transfers.findByPublicIdAndUserId(any(), any())).thenAnswer(i -> railRows.values().stream()
                .filter(t -> t.getPublicId().equals(i.getArgument(0)) && t.getUserId().equals(i.getArgument(1))).findFirst());
        when(transfers.findByRailAndProviderReference(any(), any())).thenAnswer(i -> railRows.values().stream()
                .filter(t -> t.getRail().equals(i.getArgument(0)) && i.getArgument(1).equals(t.getProviderReference())).findFirst());

        ProviderEventRepository providerEvents = mock(ProviderEventRepository.class);
        when(providerEvents.findByProviderAndEventId(any(), any())).thenAnswer(i -> eventRows.stream()
                .filter(e -> e.getProvider().equals(i.getArgument(0)) && e.getEventId().equals(i.getArgument(1))).findFirst());
        when(providerEvents.saveAndFlush(any())).thenAnswer(i -> {
            ProviderEvent e = i.getArgument(0);
            e.setId(ids.incrementAndGet());
            eventRows.add(e);
            return e;
        });
        when(providerEvents.findById(any())).thenAnswer(i -> eventRows.stream().filter(e -> e.getId().equals(i.getArgument(0))).findFirst());

        customer = account(1L, AccountKind.CUSTOMER, USER, "USD", "5.00", "1000234567");
        zwg = account(2L, AccountKind.CUSTOMER, USER, "ZWG", "0", "1000876543");
        AccountRepository accounts = mock(AccountRepository.class);
        when(accounts.findById(any())).thenAnswer(i -> Optional.ofNullable(accountRows.get((Long) i.getArgument(0))));
        when(accounts.findByAccountNumber(any())).thenAnswer(i -> accountRows.values().stream()
                .filter(a -> a.getAccountNumber().equals(i.getArgument(0))).findFirst());

        AccountService accountService = mock(AccountService.class);
        when(accountService.systemAccount(any(), any())).thenAnswer(i -> accountRows.values().stream()
                .filter(a -> i.getArgument(0).equals(a.getSystemCode()) && a.getCurrency().equals(i.getArgument(1)))
                .findFirst()
                .orElseGet(() -> {
                    Account a = account(ids.incrementAndGet(), AccountKind.SYSTEM, null, i.getArgument(1), "0", "9" + ids.get());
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
            postings.put(t.getId(), t);
            return t;
        });
        when(ledgerTx.findById(any())).thenAnswer(i -> Optional.ofNullable(postings.get((Long) i.getArgument(0))));
        LedgerEntryRepository entries = mock(LedgerEntryRepository.class);
        when(entries.save(any())).thenAnswer(i -> i.getArgument(0));
        LedgerService ledger = new LedgerService(ledgerTx, entries, clock);

        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        AppProperties props = new AppProperties("https://bank.example", null, null, null, null, null,
                new AppProperties.Accounts("USD", Map.of(
                        "USD", new AppProperties.CurrencyLimits(new BigDecimal("1000"), new BigDecimal("5000")),
                        "ZWG", new AppProperties.CurrencyLimits(new BigDecimal("25000"), new BigDecimal("100000")))),
                null, null, new AppProperties.Clients("http://web.example", "http://phone.example", "vbank://app/topup/"), null, null);

        service = new TopUpService(transfers, providerEvents, accounts, accountService, users, ledger, ledgerTx,
                new PaymentRails(List.of(rail, phoneRail)), mock(AuditService.class), events, props, new TransactionTemplate(tm), clock,
                withdrawals);
    }

    private RailTransfer store(RailTransfer t) {
        if (t.getId() == null) t.setId(ids.incrementAndGet());
        railRows.put(t.getId(), t);
        return t;
    }

    private Account account(Long id, AccountKind kind, Long userId, String ccy, String balance, String number) {
        Account a = new Account();
        a.setId(id);
        a.setKind(kind);
        a.setUserId(userId);
        a.setCurrency(ccy);
        a.setBalance(new BigDecimal(balance));
        a.setAccountNumber(number);
        a.setStatus(AccountStatus.ACTIVE);
        accountRows.put(id, a);
        return a;
    }

    private TopUpView start(String amount, String key) {
        return service.start(USER, new StartTopUp("1000234567", new BigDecimal(amount), "fake", null), key);
    }

    private static CaptureResult captured(String amount) {
        return new CaptureResult(CaptureStatus.COMPLETED, "CAP-1", new Money(new BigDecimal(amount), "USD"), null);
    }

    private Account railAccount() {
        return accountRows.values().stream().filter(a -> "FAKE".equals(a.getSystemCode())).findFirst().orElseThrow();
    }

    @Test
    void startCreatesAnAttemptWithTheProvidersApprovalLink() {
        TopUpView v = start("10.00", "k1");

        assertEquals(RailTransferStatus.CREATED, v.status());
        assertEquals("https://pay.example/approve", v.approvalUrl());
        assertEquals("https://bank.example/api/v1/topups/return/FAKE", rail.lastReturnUrl);
        assertEquals(0, customer.getBalance().compareTo(new BigDecimal("5.00")), "nothing moves before capture");
    }

    @Test
    void aPhoneRailNeedsAValidNumberAndCompletesWithoutAWebPage() {
        ApiException bad = assertThrows(ApiException.class, () -> service.start(USER,
                new StartTopUp("1000234567", BigDecimal.TEN, "PHONEPAY", null, "12345"), null));
        assertEquals("INVALID_PAYER", bad.getCode());

        phoneRail.nextCapture = new CaptureResult(CaptureStatus.COMPLETED, "EC-1", new Money(BigDecimal.TEN, "USD"), null);
        TopUpView v = service.start(USER, new StartTopUp("1000234567", BigDecimal.TEN, "PHONEPAY", null, "077 200 0001"), null);

        assertEquals("263772000001", phoneRail.payer, "number normalised before it reaches the rail");
        assertEquals(RailTransferStatus.COMPLETED, v.status());
        assertNull(v.approvalUrl());
        assertEquals(0, customer.getBalance().compareTo(new BigDecimal("15.00")));
    }

    @Test
    void aPhoneTopUpTheCustomerHasNotApprovedYetStaysOpen() {
        phoneRail.nextCapture = new CaptureResult(CaptureStatus.PENDING, null, null, null);

        TopUpView v = service.start(USER, new StartTopUp("1000234567", BigDecimal.TEN, "PHONEPAY", null, "0772000001"), null);

        assertEquals(RailTransferStatus.CREATED, v.status());
        assertTrue(postings.isEmpty());
    }

    @Test
    void appsGetAReturnAddressTheyCanReach() {
        service.start(USER, new StartTopUp("1000234567", BigDecimal.TEN, "FAKE", TopUpClient.MOBILE), null);
        assertEquals("http://phone.example/api/v1/topups/return/FAKE/mobile", rail.lastReturnUrl);

        service.start(USER, new StartTopUp("1000234567", BigDecimal.ONE, "FAKE", TopUpClient.WEB), null);
        assertEquals("https://bank.example/api/v1/topups/return/FAKE/web", rail.lastReturnUrl);
    }

    @Test
    void theSameIdempotencyKeyReturnsTheSameTopUpAndRefusesADifferentOne() {
        TopUpView first = start("10.00", "k1");
        assertEquals(first.id(), start("10.00", "k1").id());
        assertEquals(1, railRows.size());

        ApiException e = assertThrows(ApiException.class, () -> start("11.00", "k1"));
        assertEquals("IDEMPOTENCY_KEY_REUSED", e.getCode());
    }

    @Test
    void captureCreditsTheAccountFromTheRailAccountExactlyOnce() {
        TopUpView v = start("10.00", null);
        rail.nextCapture = captured("10.00");

        TopUpView done = service.capture(USER, v.id());
        assertEquals(RailTransferStatus.COMPLETED, done.status());
        assertNotNull(done.reference());
        assertEquals(0, customer.getBalance().compareTo(new BigDecimal("15.00")));
        assertEquals(0, railAccount().getBalance().compareTo(new BigDecimal("-10.00")), "the rail owes us what it holds");
        assertEquals(TransactionType.PAYIN, postings.values().iterator().next().getType());

        // The app asking again, or the return page, must not credit twice.
        service.capture(USER, v.id());
        service.handleReturn("FAKE", railRows.values().iterator().next().getProviderReference());
        assertEquals(0, customer.getBalance().compareTo(new BigDecimal("15.00")));
        assertEquals(1, postings.size());
        assertEquals(1, rail.captures, "a finished top-up is not sent to the provider again");
        verify(events, times(1)).publish(eq("payin.completed"), any(), any());
    }

    @Test
    void aWebhookAfterTheCaptureChangesNothingAndARedeliveryIsIgnored() {
        TopUpView v = start("10.00", null);
        rail.nextCapture = captured("10.00");
        service.capture(USER, v.id());
        String order = railRows.values().iterator().next().getProviderReference();

        rail.nextEvent = new RailEvent("EVT-1", "PAYMENT.CAPTURE.COMPLETED", EventKind.PAYIN_COMPLETED, order, "CAP-1",
                new Money(new BigDecimal("10.00"), "USD"));
        service.handleWebhook("fake", Map.of(), "{}");
        service.handleWebhook("fake", Map.of(), "{}");

        assertEquals(0, customer.getBalance().compareTo(new BigDecimal("15.00")));
        assertEquals(1, postings.size());
        assertEquals(1, eventRows.size());
        assertNotNull(eventRows.get(0).getProcessedAt());
    }

    @Test
    void aWebhookCompletesATopUpTheUserNeverCameBackFrom() {
        start("10.00", null);
        String order = railRows.values().iterator().next().getProviderReference();
        rail.nextEvent = new RailEvent("EVT-2", "PAYMENT.CAPTURE.COMPLETED", EventKind.PAYIN_COMPLETED, order, "CAP-2",
                new Money(new BigDecimal("10.00"), "USD"));

        service.handleWebhook("fake", Map.of(), "{}");

        assertEquals(RailTransferStatus.COMPLETED, railRows.values().iterator().next().getStatus());
        assertEquals(0, customer.getBalance().compareTo(new BigDecimal("15.00")));
    }

    @Test
    void aCaptureForADifferentAmountIsNeverCredited() {
        TopUpView v = start("10.00", null);
        rail.nextCapture = captured("1.00");

        TopUpView after = service.capture(USER, v.id());

        assertEquals(RailTransferStatus.FAILED, after.status());
        assertEquals(0, customer.getBalance().compareTo(new BigDecimal("5.00")));
        assertTrue(postings.isEmpty());
    }

    @Test
    void anUnapprovedTopUpStaysOpen() {
        TopUpView v = start("10.00", null);
        rail.nextCapture = new CaptureResult(CaptureStatus.PENDING, null, null, null);

        assertEquals(RailTransferStatus.CREATED, service.capture(USER, v.id()).status());
        assertTrue(postings.isEmpty());
    }

    @Test
    void cancellingClosesTheAttemptWithoutMovingMoney() {
        start("10.00", null);
        String order = railRows.values().iterator().next().getProviderReference();

        assertEquals(RailTransferStatus.CANCELLED, service.handleCancel("FAKE", order).status());
        assertTrue(postings.isEmpty());
    }

    @Test
    void aProviderFailureAtStartMarksTheAttemptFailed() {
        rail.startFails = new ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "RAIL_UNAVAILABLE", "down");

        assertThrows(ApiException.class, () -> start("10.00", null));
        assertEquals(RailTransferStatus.FAILED, railRows.values().iterator().next().getStatus());
    }

    @Test
    void refusesCurrenciesTheRailCannotMoveAndAmountsOverTheLimit() {
        ApiException ccy = assertThrows(ApiException.class,
                () -> service.start(USER, new StartTopUp(zwg.getAccountNumber(), BigDecimal.TEN, "FAKE", null), null));
        assertEquals("RAIL_CURRENCY", ccy.getCode());

        ApiException max = assertThrows(ApiException.class, () -> start("1000.01", null));
        assertEquals("TOPUP_LIMIT", max.getCode());

        ApiException unknown = assertThrows(ApiException.class,
                () -> service.start(USER, new StartTopUp("1000234567", BigDecimal.TEN, "NOPE", null), null));
        assertEquals("RAIL_NOT_AVAILABLE", unknown.getCode());
        assertTrue(railRows.isEmpty());
    }

    // ------------------------------------------------------------------ moves

    private TopUpView startMove() {
        return service.start(USER, new StartTopUp("1000234567", BigDecimal.TEN, "PHONEPAY", null, "0772000001",
                "paypal", "me@example.com"), "m1");
    }

    @Test
    void aMoveSendsTheMoneyOnOnceItArrivesAndOnlyOnce() {
        when(withdrawals.startOnward(any())).thenAnswer(i -> {
            RailTransfer in = i.getArgument(0);
            in.setOnwardTransferId(999L);
            return in;
        });
        phoneRail.nextCapture = new CaptureResult(CaptureStatus.PENDING, null, null, null);
        TopUpView v = startMove();
        verify(withdrawals, never()).startOnward(any()); // nothing goes out before the money is in

        phoneRail.nextCapture = new CaptureResult(CaptureStatus.COMPLETED, "EC-1", new Money(BigDecimal.TEN, "USD"), null);
        service.capture(USER, v.id());
        service.capture(USER, v.id());
        service.sweepMoves();

        verify(withdrawals, times(1)).startOnward(any());
        RailTransfer row = railRows.values().iterator().next();
        assertEquals("PAYPAL", row.getOnwardRail());
        assertEquals("PAYPAL", service.get(USER, v.id()).onwardRail());
    }

    @Test
    void aMoveThatCannotBeSentOnKeepsTheMoneyAndSaysWhy() {
        when(withdrawals.startOnward(any())).thenThrow(new ApiException(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,
                "LIMIT_DAILY", "This would take you over today's limit"));
        phoneRail.nextCapture = new CaptureResult(CaptureStatus.COMPLETED, "EC-1", new Money(BigDecimal.TEN, "USD"), null);

        TopUpView v = startMove();
        service.capture(USER, v.id());

        RailTransfer row = railRows.values().iterator().next();
        assertEquals(RailTransferStatus.COMPLETED, row.getStatus());
        assertEquals("This would take you over today's limit", row.getOnwardNote());
        assertEquals(0, customer.getBalance().compareTo(new BigDecimal("15.00")), "the money stays in the account");
        verify(withdrawals, times(1)).startOnward(any()); // not retried once the note is written
    }

    @Test
    void aFailedSourcePaymentNeverSendsAnything() {
        phoneRail.nextCapture = new CaptureResult(CaptureStatus.FAILED, null, null, "Insufficient funds");

        startMove();

        verify(withdrawals, never()).startOnward(any());
        assertTrue(postings.isEmpty());
    }
}
