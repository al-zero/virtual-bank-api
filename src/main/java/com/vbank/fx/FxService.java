package com.vbank.fx;

import com.vbank.account.Account;
import com.vbank.account.AccountRepository;
import com.vbank.account.AccountService;
import com.vbank.account.AccountStatus;
import com.vbank.audit.AuditService;
import com.vbank.common.ApiException;
import com.vbank.common.Currencies;
import com.vbank.config.AppProperties;
import com.vbank.ledger.LedgerService;
import com.vbank.ledger.LedgerService.Posting;
import com.vbank.ledger.LedgerTransaction;
import com.vbank.ledger.TransactionType;
import com.vbank.pin.PinService;
import com.vbank.user.User;
import com.vbank.user.UserRepository;
import com.vbank.user.UserStatus;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Converts money between a customer's own accounts in different currencies, at the mid-market rate (minus the
 * configured spread, zero by default).
 *
 * <p>Two steps: {@link #quote} fixes the rate for {@code app.fx.quote-seconds}; {@link #convert} uses the quote
 * once, after the PIN. Using a quote again returns the same conversion, so a retried request never converts twice.
 */
@Service
public class FxService {
    private static final Logger log = LoggerFactory.getLogger(FxService.class);
    private static final int MAX_ATTEMPTS = 5;
    /** System account code for the bank's side of conversions, one per currency. */
    public static final String SYSTEM_CODE = "FX";

    private final FxQuoteRepository quotes;
    private final AccountRepository accounts;
    private final AccountService accountService;
    private final UserRepository users;
    private final LedgerService ledger;
    private final PinService pins;
    private final AuditService audit;
    private final FxRates rates;
    private final AppProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;

    public FxService(FxQuoteRepository quotes, AccountRepository accounts, AccountService accountService,
                     UserRepository users, LedgerService ledger, PinService pins, AuditService audit, FxRates rates,
                     AppProperties props, TransactionTemplate tx, Clock clock) {
        this.quotes = quotes;
        this.accounts = accounts;
        this.accountService = accountService;
        this.users = users;
        this.ledger = ledger;
        this.pins = pins;
        this.audit = audit;
        this.rates = rates;
        this.props = props;
        this.tx = tx;
        this.clock = clock;
    }

    public record QuoteRequest(String fromAccountNumber, String toAccountNumber, BigDecimal amount) {}

    /** A quote, or a finished conversion when {@code status} is COMPLETED. */
    public record ConversionView(String quoteId, String status, String fromAccountNumber, String toAccountNumber,
                                 String fromCurrency, String toCurrency, BigDecimal sellAmount, BigDecimal buyAmount,
                                 BigDecimal rate, BigDecimal marketRate, String rateSource, Instant expiresAt,
                                 Instant completedAt, BigDecimal fromBalance, BigDecimal toBalance) {}

    public record RateView(String from, String to, BigDecimal rate, BigDecimal marketRate, String source, Instant asOf) {}

    /** The rate a conversion would get now (for display; {@link #quote} fixes one). */
    public RateView currentRate(String from, String to) {
        String f = from.trim().toUpperCase();
        String t = to.trim().toUpperCase();
        requireConvertible(f, t);
        FxRates.Rate market = rates.rate(f, t);
        return new RateView(f, t, customerRate(market.rate()), market.rate(), market.source(), market.asOf());
    }

    // ------------------------------------------------------------------ quote

    public ConversionView quote(Long userId, QuoteRequest r) {
        requireActiveUser(userId);
        Account from = owned(userId, r.fromAccountNumber());
        Account to = owned(userId, r.toAccountNumber());
        if (from.getId().equals(to.getId()) || from.getCurrency().equals(to.getCurrency())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "FX_SAME_CURRENCY",
                    "Pick two accounts in different currencies");
        }
        requireConvertible(from.getCurrency(), to.getCurrency());
        requireActive(from);
        requireActive(to);

        BigDecimal sell = r.amount();
        if (sell == null || sell.signum() <= 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AMOUNT", "Enter an amount above zero");
        }
        Currencies.requirePrecision(sell, from.getCurrency());
        sell = sell.setScale(2, RoundingMode.UNNECESSARY);
        BigDecimal max = props.accounts().currencies().get(from.getCurrency()).perTransferMax();
        if (sell.compareTo(max) > 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "LIMIT_PER_TRANSFER",
                    "The most you can convert at once is " + Currencies.plain(max, from.getCurrency())
                            + " " + from.getCurrency(), Map.of("perTransferMax", max));
        }
        if (from.getBalance().compareTo(sell) < 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "INSUFFICIENT_FUNDS",
                    "Not enough money in the account", Map.of("available", from.getBalance()));
        }

        FxRates.Rate market = rates.rate(from.getCurrency(), to.getCurrency());
        BigDecimal rate = customerRate(market.rate());
        BigDecimal buy = buyAmount(sell, rate, to.getCurrency());
        if (buy.signum() <= 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "FX_AMOUNT_TOO_SMALL",
                    "That amount is too small to convert");
        }

        Instant now = clock.instant();
        FxQuote q = new FxQuote();
        q.setPublicId(UUID.randomUUID().toString());
        q.setUserId(userId);
        q.setFromAccountId(from.getId());
        q.setToAccountId(to.getId());
        q.setFromCurrency(from.getCurrency());
        q.setToCurrency(to.getCurrency());
        q.setSellAmount(sell);
        q.setBuyAmount(buy);
        q.setRate(rate);
        q.setMarketRate(market.rate());
        q.setRateSource(market.source());
        q.setStatus(FxQuote.QUOTED);
        q.setExpiresAt(now.plusSeconds(props.fx().quoteSeconds()));
        q.setCreatedAt(now);
        q = quotes.save(q);
        return view(q, from, to);
    }

    // ------------------------------------------------------------------ convert

    /** Checks the PIN in its own transaction (so wrong tries count), then converts in a second one. */
    public ConversionView convert(Long userId, String quoteId, String pin) {
        pins.verify(userId, pin);
        for (int attempt = 1; ; attempt++) {
            try {
                return tx.execute(s -> doConvert(userId, quoteId));
            } catch (OptimisticLockingFailureException | PessimisticLockingFailureException e) {
                if (attempt >= MAX_ATTEMPTS) {
                    throw new ApiException(HttpStatus.CONFLICT, "CONCURRENT_UPDATE",
                            "The account was busy. Check your balance and try again.");
                }
                log.info("Conversion retry {} for quote {} after {}", attempt, quoteId, e.getClass().getSimpleName());
                try {
                    Thread.sleep(ThreadLocalRandom.current().nextLong(10, 40L * attempt));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "INTERRUPTED", "Try again");
                }
            }
        }
    }

    private ConversionView doConvert(Long userId, String quoteId) {
        FxQuote q = quotes.findByPublicIdAndUserId(quoteId, userId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "FX_QUOTE_NOT_FOUND", "That quote does not exist"));
        Account from = accounts.findById(q.getFromAccountId()).orElseThrow();
        Account to = accounts.findById(q.getToAccountId()).orElseThrow();
        if (FxQuote.COMPLETED.equals(q.getStatus())) {
            return view(q, from, to);
        }
        if (!clock.instant().isBefore(q.getExpiresAt())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "FX_QUOTE_EXPIRED",
                    "The rate has expired. Get a new quote.");
        }
        requireActive(from);
        requireActive(to);

        Account fxSell = accountService.systemAccount(SYSTEM_CODE, q.getFromCurrency());
        Account fxBuy = accountService.systemAccount(SYSTEM_CODE, q.getToCurrency());
        String note = "Converted " + q.getFromCurrency() + " to " + q.getToCurrency() + " at "
                + q.getRate().stripTrailingZeros().toPlainString();
        // Each currency balances on its own: the customer pays the bank in one, the bank pays the customer in the other.
        LedgerTransaction sold = ledger.post(new Posting(TransactionType.FX, from, fxSell, q.getSellAmount(), note,
                userId, null));
        LedgerTransaction bought = ledger.post(new Posting(TransactionType.FX, fxBuy, to, q.getBuyAmount(), note,
                userId, null));

        Instant now = clock.instant();
        q.setStatus(FxQuote.COMPLETED);
        q.setSellTransactionId(sold.getId());
        q.setBuyTransactionId(bought.getId());
        q.setCompletedAt(now);
        quotes.save(q);
        accounts.flush(); // surface a version conflict here, inside the retry loop
        quotes.flush();
        audit.record(userId, "FX_CONVERTED", q.getPublicId() + " " + Currencies.plain(q.getSellAmount(), q.getFromCurrency()) + " "
                + q.getFromCurrency() + " -> " + Currencies.plain(q.getBuyAmount(), q.getToCurrency()) + " " + q.getToCurrency());
        return view(q, from, to);
    }

    // ------------------------------------------------------------------ helpers

    /** The customer's rate: the market rate less the spread (a percentage, 0 by default). */
    BigDecimal customerRate(BigDecimal market) {
        BigDecimal spread = props.fx().spreadPercent() == null ? BigDecimal.ZERO : props.fx().spreadPercent();
        BigDecimal factor = BigDecimal.ONE.subtract(spread.movePointLeft(2));
        return market.multiply(factor).setScale(8, RoundingMode.HALF_EVEN);
    }

    /** Rounded down to the currency's smallest unit (a cent, or a whole yen), so the bank never pays out more than the rate gives. */
    static BigDecimal buyAmount(BigDecimal sell, BigDecimal rate, String currency) {
        return sell.multiply(rate).setScale(Currencies.decimals(currency), RoundingMode.DOWN);
    }

    private void requireConvertible(String from, String to) {
        Set<String> allowed = props.fx().currencies();
        if (allowed == null || !allowed.contains(from) || !allowed.contains(to) || from.equals(to)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "FX_NOT_SUPPORTED",
                    "Converting " + from + " to " + to + " is not available",
                    Map.of("supported", allowed == null ? List.of() : List.copyOf(allowed)));
        }
    }

    private void requireActiveUser(Long userId) {
        User u = users.findById(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Unknown user"));
        if (u.getStatus() != UserStatus.ACTIVE) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ACCOUNT_NOT_ACTIVATED", "Activate your profile first");
        }
    }

    private Account owned(Long userId, String accountNumber) {
        return accounts.findByAccountNumber(accountNumber == null ? "" : accountNumber.trim())
                .filter(a -> userId.equals(a.getUserId()))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND",
                        "You have no account with that number"));
    }

    private static void requireActive(Account a) {
        if (a.getStatus() != AccountStatus.ACTIVE) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "ACCOUNT_NOT_ACTIVE",
                    "Your " + a.getCurrency() + " account cannot be used right now");
        }
    }

    private static ConversionView view(FxQuote q, Account from, Account to) {
        return new ConversionView(q.getPublicId(), q.getStatus(), from.getAccountNumber(), to.getAccountNumber(),
                q.getFromCurrency(), q.getToCurrency(), q.getSellAmount().setScale(2, RoundingMode.HALF_UP),
                q.getBuyAmount().setScale(2, RoundingMode.HALF_UP), q.getRate().stripTrailingZeros(),
                q.getMarketRate().stripTrailingZeros(), q.getRateSource(), q.getExpiresAt(), q.getCompletedAt(),
                from.getBalance().setScale(2, RoundingMode.HALF_UP), to.getBalance().setScale(2, RoundingMode.HALF_UP));
    }
}
