package com.vbank.fx;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.vbank.account.Account;
import com.vbank.account.AccountKind;
import com.vbank.account.AccountRepository;
import com.vbank.account.AccountService;
import com.vbank.account.AccountStatus;
import com.vbank.audit.AuditService;
import com.vbank.common.ApiException;
import com.vbank.config.AppProperties;
import com.vbank.fx.FxService.ConversionView;
import com.vbank.fx.FxService.QuoteRequest;
import com.vbank.ledger.LedgerEntryRepository;
import com.vbank.ledger.LedgerService;
import com.vbank.ledger.LedgerTransaction;
import com.vbank.ledger.LedgerTransactionRepository;
import com.vbank.ledger.TransactionType;
import com.vbank.pin.PinService;
import com.vbank.user.User;
import com.vbank.user.UserRepository;
import com.vbank.user.UserStatus;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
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
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

class FxServiceTest {
    private static final long USER = 7L;
    private static final String FEED = "https://rates.example/latest/USD";
    private static final String RATES = """
            {"result":"success","base_code":"USD","time_last_update_unix":1796083200,
             "rates":{"USD":1,"AED":3.6725,"EUR":0.92,"JPY":161.649079,"ZAR":17.745549}}""";

    /** A clock the tests can move forward. */
    static class MovableClock extends Clock {
        Instant now = Instant.parse("2026-12-01T10:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private final MovableClock clock = new MovableClock();
    private final Map<Long, Account> accountRows = new HashMap<>();
    private final Map<Long, FxQuote> quoteRows = new HashMap<>();
    private final List<LedgerTransaction> postings = new ArrayList<>();
    private final AtomicLong ids = new AtomicLong(100);
    private final PinService pins = mock(PinService.class);
    private MockRestServiceServer server;
    private FxService fx;
    private Account aed;
    private Account usd;

    @BeforeEach
    void setUp() {
        aed = account(1L, AccountKind.CUSTOMER, USER, "AED", "500.00", "1000000001");
        usd = account(2L, AccountKind.CUSTOMER, USER, "USD", "10.00", "1000000002");

        AccountRepository accounts = mock(AccountRepository.class);
        when(accounts.findById(any())).thenAnswer(i -> Optional.ofNullable(accountRows.get((Long) i.getArgument(0))));
        when(accounts.findByAccountNumber(any())).thenAnswer(i -> accountRows.values().stream()
                .filter(a -> i.getArgument(0).equals(a.getAccountNumber())).findFirst());
        AccountService accountService = mock(AccountService.class);
        when(accountService.systemAccount(any(), any())).thenAnswer(i -> accountRows.values().stream()
                .filter(a -> i.getArgument(0).equals(a.getSystemCode()) && i.getArgument(1).equals(a.getCurrency()))
                .findFirst()
                .orElseGet(() -> {
                    Account a = account(ids.incrementAndGet(), AccountKind.SYSTEM, null, i.getArgument(1), "0", null);
                    a.setSystemCode(i.getArgument(0));
                    return a;
                }));

        FxQuoteRepository quotes = mock(FxQuoteRepository.class);
        when(quotes.save(any())).thenAnswer(i -> {
            FxQuote q = i.getArgument(0);
            if (q.getId() == null) q.setId(ids.incrementAndGet());
            quoteRows.put(q.getId(), q);
            return q;
        });
        when(quotes.findByPublicIdAndUserId(any(), eq(USER))).thenAnswer(i -> quoteRows.values().stream()
                .filter(q -> q.getPublicId().equals(i.getArgument(0))).findFirst());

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
        LedgerEntryRepository entries = mock(LedgerEntryRepository.class);
        when(entries.save(any())).thenAnswer(i -> i.getArgument(0));

        AppProperties props = props(BigDecimal.ZERO);
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        FxRates rates = new FxRates(props, builder, clock);

        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        fx = new FxService(quotes, accounts, accountService, users, new LedgerService(ledgerTx, entries, clock), pins,
                mock(AuditService.class), rates, props, new TransactionTemplate(tm), clock);
    }

    private static AppProperties props(BigDecimal spread) {
        return new AppProperties(null, null, null, null, null, null,
                new AppProperties.Accounts("USD", Map.of(
                        "USD", new AppProperties.CurrencyLimits(new BigDecimal("1000"), new BigDecimal("5000")),
                        "AED", new AppProperties.CurrencyLimits(new BigDecimal("3500"), new BigDecimal("18000")),
                        "JPY", new AppProperties.CurrencyLimits(new BigDecimal("160000"), new BigDecimal("800000")),
                        "ZAR", new AppProperties.CurrencyLimits(new BigDecimal("18000"), new BigDecimal("90000")))),
                null, null, null, null,
                new AppProperties.Fx(Set.of("USD", "AED", "JPY", "ZAR"), FEED, 60, 60, spread, Map.of("AED", new BigDecimal("3.6725"))));
    }

    private Account account(Long id, AccountKind kind, Long userId, String currency, String balance, String number) {
        Account a = new Account();
        a.setId(id);
        a.setKind(kind);
        a.setUserId(userId);
        a.setCurrency(currency);
        a.setBalance(new BigDecimal(balance));
        a.setAccountNumber(number);
        a.setStatus(AccountStatus.ACTIVE);
        accountRows.put(id, a);
        return a;
    }

    private void feedAnswers() {
        server.expect(ExpectedCount.manyTimes(), requestTo(FEED)).andRespond(withSuccess(RATES, MediaType.APPLICATION_JSON));
    }

    private ConversionView quote(String amount) {
        return fx.quote(USER, new QuoteRequest("1000000001", "1000000002", new BigDecimal(amount)));
    }

    private BigDecimal fxBalance(String currency) {
        return accountRows.values().stream()
                .filter(a -> "FX".equals(a.getSystemCode()) && currency.equals(a.getCurrency()))
                .map(Account::getBalance).findFirst().orElse(BigDecimal.ZERO);
    }

    @Test
    void quotesAedToUsdAtTheLiveMidMarketRate() {
        feedAnswers();

        ConversionView q = quote("100.00");

        assertEquals("QUOTED", q.status());
        assertEquals("LIVE", q.rateSource());
        assertEquals(0, q.rate().compareTo(new BigDecimal("0.27229408")));
        assertEquals(new BigDecimal("27.22"), q.buyAmount(), "27.229408 rounded down to the cent");
        assertEquals(clock.now.plusSeconds(60), q.expiresAt());
        assertTrue(postings.isEmpty(), "a quote moves nothing");
    }

    @Test
    void convertingPostsOneBalancedLegPerCurrency() {
        feedAnswers();
        ConversionView q = quote("100.00");

        ConversionView c = fx.convert(USER, q.quoteId(), "482915");

        assertEquals("COMPLETED", c.status());
        verify(pins).verify(USER, "482915");
        assertEquals(new BigDecimal("400.00"), c.fromBalance());
        assertEquals(0, usd.getBalance().compareTo(new BigDecimal("10.00").add(q.buyAmount())));
        assertEquals(2, postings.size());
        assertTrue(postings.stream().allMatch(p -> p.getType() == TransactionType.FX));
        assertEquals(Set.of("AED", "USD"), Set.of(postings.get(0).getCurrency(), postings.get(1).getCurrency()));
        // The bank received AED and paid out USD: each currency still sums to zero.
        assertEquals(0, fxBalance("AED").compareTo(new BigDecimal("100.00")));
        assertEquals(0, fxBalance("USD").compareTo(q.buyAmount().negate()));
    }

    @Test
    void usingAQuoteTwiceConvertsOnce() {
        feedAnswers();
        ConversionView q = quote("100.00");

        ConversionView first = fx.convert(USER, q.quoteId(), "482915");
        ConversionView again = fx.convert(USER, q.quoteId(), "482915");

        assertEquals(2, postings.size());
        assertEquals(first.buyAmount(), again.buyAmount());
        assertEquals(new BigDecimal("400.00"), aed.getBalance().setScale(2));
    }

    @Test
    void anExpiredQuoteIsRefused() {
        feedAnswers();
        ConversionView q = quote("100.00");
        clock.now = clock.now.plusSeconds(61);

        ApiException e = assertThrows(ApiException.class, () -> fx.convert(USER, q.quoteId(), "482915"));
        assertEquals("FX_QUOTE_EXPIRED", e.getCode());
        assertTrue(postings.isEmpty());
    }

    @Test
    void fallsBackToThePegWhenTheFeedIsDown() {
        server.expect(requestTo(FEED)).andRespond(withServerError());

        ConversionView q = quote("36.73");

        assertEquals("PEG", q.rateSource());
        assertEquals(new BigDecimal("10.00"), q.buyAmount());
    }

    @Test
    void refusesWhatItCannotDo() {
        feedAnswers();
        assertEquals("INSUFFICIENT_FUNDS", assertThrows(ApiException.class, () -> quote("500.01")).getCode());
        assertEquals("LIMIT_PER_TRANSFER", assertThrows(ApiException.class, () -> quote("3500.01")).getCode());
        assertEquals("INVALID_AMOUNT", assertThrows(ApiException.class, () -> quote("1.001")).getCode());
        assertEquals("FX_AMOUNT_TOO_SMALL", assertThrows(ApiException.class, () -> quote("0.01")).getCode());
        assertEquals("FX_SAME_CURRENCY", assertThrows(ApiException.class,
                () -> fx.quote(USER, new QuoteRequest("1000000001", "1000000001", BigDecimal.TEN))).getCode());
        account(3L, AccountKind.CUSTOMER, 99L, "USD", "0", "1000000003");
        assertEquals("ACCOUNT_NOT_FOUND", assertThrows(ApiException.class,
                () -> fx.quote(USER, new QuoteRequest("1000000001", "1000000003", BigDecimal.TEN))).getCode());
    }

    @Test
    void aSpreadIsTakenOffTheMarketRate() {
        FxService withSpread = new FxService(null, null, null, null, null, null, null, null,
                props(new BigDecimal("1.5")), null, clock);
        assertEquals(0, withSpread.customerRate(new BigDecimal("0.27229408")).compareTo(new BigDecimal("0.26820967")));
        assertEquals(new BigDecimal("26.82"), FxService.buyAmount(new BigDecimal("100.00"), new BigDecimal("0.26820967"), "USD"));
    }

    @Test
    void yenComesOutInWholeYen() {
        feedAnswers();
        account(4L, AccountKind.CUSTOMER, USER, "JPY", "0", "1000000004");

        ConversionView q = fx.quote(USER, new QuoteRequest("1000000002", "1000000004", new BigDecimal("9.99")));
        fx.convert(USER, q.quoteId(), "482915");

        assertEquals(0, q.buyAmount().compareTo(new BigDecimal("1614")), "1614.874... rounded down to a whole yen");
        assertEquals(0, fxBalance("JPY").compareTo(new BigDecimal("-1614")));
    }

    @Test
    void yenCannotBeSoldInFractions() {
        feedAnswers();
        account(4L, AccountKind.CUSTOMER, USER, "JPY", "5000", "1000000004");
        assertEquals("INVALID_AMOUNT", assertThrows(ApiException.class, () -> fx.quote(USER,
                new QuoteRequest("1000000004", "1000000002", new BigDecimal("1000.50")))).getCode());
        assertEquals(new BigDecimal("6.18"), fx.quote(USER,
                new QuoteRequest("1000000004", "1000000002", new BigDecimal("1000.00"))).buyAmount());
    }

    @Test
    void convertsBetweenTwoNonDollarCurrencies() {
        feedAnswers();
        account(5L, AccountKind.CUSTOMER, USER, "ZAR", "0", "1000000005");
        ConversionView q = fx.quote(USER, new QuoteRequest("1000000001", "1000000005", new BigDecimal("100.00")));
        assertEquals(new BigDecimal("483.20"), q.buyAmount());
    }
}
