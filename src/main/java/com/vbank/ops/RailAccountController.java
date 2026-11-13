package com.vbank.ops;

import com.vbank.account.Account;
import com.vbank.account.AccountRepository;
import com.vbank.common.ApiException;
import com.vbank.ledger.LedgerEntryRepository;
import com.vbank.rail.PaymentRails;
import com.vbank.rail.RailReporting;
import com.vbank.rail.RailReporting.ProviderBalance;
import com.vbank.rail.RailReporting.ProviderTransaction;
import com.vbank.rail.RailTransfer;
import com.vbank.rail.RailTransferRepository;
import com.vbank.rail.RailTransferStatus;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operators only: the bank's own account at a provider (balance and transactions, straight from the provider), set
 * against what our ledger says the provider should hold. Each provider transaction is matched to the top-up it paid
 * for through the custom id we send with every payment.
 */
@RestController
@RequestMapping("/api/v1/admin/rails")
public class RailAccountController {
    private final OperatorAccess operators;
    private final List<RailReporting> reporters;
    private final PaymentRails rails;
    private final AccountRepository accounts;
    private final RailTransferRepository transfers;
    private final LedgerEntryRepository entries;
    private final Clock clock;

    public RailAccountController(OperatorAccess operators, List<RailReporting> reporters, PaymentRails rails,
                                 AccountRepository accounts, RailTransferRepository transfers,
                                 LedgerEntryRepository entries, Clock clock) {
        this.operators = operators;
        this.reporters = reporters;
        this.rails = rails;
        this.accounts = accounts;
        this.transfers = transfers;
        this.entries = entries;
        this.clock = clock;
    }

    /** {@code matchedTopUp} is null for provider movements that are not one of our top-ups (e.g. a withdrawal). */
    public record TransactionRow(String id, String type, String status, BigDecimal amount, String currency, BigDecimal fee,
                                 String payerName, String payerEmail, Instant at, MatchedTopUp matchedTopUp) {}

    public record MatchedTopUp(String id, RailTransferStatus status, BigDecimal amount) {}

    /**
     * @param expected   what the provider should hold for us according to our ledger at {@code asOf}: everything
     *                   credited to customers through this rail by then (the rail's system account, sign flipped)
     * @param reported   what the provider says it held at {@code asOf}
     * @param asOf       the provider's report time; both figures are for this moment so the difference is real
     * @param expectedNow the ledger figure now, which includes payments the provider has not reported yet
     */
    public record LedgerCheck(String currency, BigDecimal expected, BigDecimal reported, BigDecimal difference,
                              Instant asOf, BigDecimal expectedNow) {}

    public record RailAccountView(String rail, String name, Instant asOf, int days, List<ProviderBalance> balances,
                                  List<TransactionRow> transactions, List<LedgerCheck> ledger, long openTopUps,
                                  List<String> warnings) {}

    @GetMapping("/{rail}/account")
    public RailAccountView account(@AuthenticationPrincipal Long userId, @PathVariable String rail,
                                   @RequestParam(defaultValue = "30") int days) {
        operators.require(userId);
        String code = rail.toUpperCase();
        RailReporting reporter = reporters.stream().filter(r -> r.code().equals(code)).findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RAIL_NOT_AVAILABLE",
                        "No account report for that payment method"));
        int window = Math.max(1, Math.min(days, 31)); // PayPal's limit per request
        Instant now = clock.instant();
        List<String> warnings = new ArrayList<>();

        List<ProviderBalance> balances = List.of();
        try {
            balances = reporter.balances();
        } catch (ApiException e) {
            warnings.add("Balance: " + e.getMessage());
        }
        List<ProviderTransaction> txs = List.of();
        try {
            txs = reporter.transactions(now.minus(Duration.ofDays(window)), now);
        } catch (ApiException e) {
            warnings.add("Transactions: " + e.getMessage());
        }

        Map<String, RailTransfer> byPublicId = transfers.findByPublicIdIn(txs.stream()
                        .map(ProviderTransaction::customId).filter(Objects::nonNull).toList())
                .stream().collect(Collectors.toMap(RailTransfer::getPublicId, Function.identity()));
        List<TransactionRow> rows = txs.stream().map(t -> {
            RailTransfer match = t.customId() == null ? null : byPublicId.get(t.customId());
            return new TransactionRow(t.id(), t.type(), t.status(), t.amount(), t.currency(), t.fee(), t.payerName(),
                    t.payerEmail(), t.at(), match == null ? null
                            : new MatchedTopUp(match.getPublicId(), match.getStatus(), match.getAmount()));
        }).toList();

        // Ledger vs provider, per currency the rail or the provider knows about.
        TreeSet<String> currencies = new TreeSet<>(rails.all().stream().filter(r -> r.code().equals(code))
                .flatMap(r -> r.currencies().stream()).toList());
        balances.forEach(b -> currencies.add(b.currency()));
        List<LedgerCheck> ledger = new ArrayList<>();
        for (String ccy : currencies) {
            Optional<Account> railAccount = accounts.findBySystemCodeAndCurrency(code, ccy);
            BigDecimal expectedNow = railAccount.map(Account::getBalance).map(BigDecimal::negate).orElse(BigDecimal.ZERO);
            Optional<ProviderBalance> reported = balances.stream().filter(b -> b.currency().equals(ccy)).findFirst();
            BigDecimal rep = reported.map(ProviderBalance::total).orElse(null);
            Instant asOf = reported.map(ProviderBalance::asOf).orElse(null);
            // Compare like with like: our ledger at the moment the provider's figures are from.
            BigDecimal expected = asOf == null || railAccount.isEmpty() ? expectedNow
                    : entries.sumForAccountUntil(railAccount.get().getId(), asOf).negate();
            ledger.add(new LedgerCheck(ccy, expected, rep, rep == null ? null : rep.subtract(expected), asOf, expectedNow));
        }
        Instant reportTime = balances.stream().map(ProviderBalance::asOf).filter(Objects::nonNull).findFirst().orElse(null);
        if (reportTime != null && Duration.between(reportTime, now).toMinutes() > 30) {
            warnings.add("PayPal's figures are from " + Duration.between(reportTime, now).toMinutes() / 60 + "h "
                    + Duration.between(reportTime, now).toMinutes() % 60 + "m ago; newer payments are not in them yet.");
        }

        return new RailAccountView(code, rails.displayName(code).orElse(code), now, window, balances, rows, ledger,
                transfers.countByRailAndDirectionAndStatus(code, com.vbank.rail.RailDirection.IN, RailTransferStatus.CREATED),
                warnings);
    }
}
