package com.vbank.rail;

import com.vbank.common.ApiException;
import com.vbank.rail.WithdrawalService.StartWithdrawal;
import com.vbank.rail.WithdrawalService.WithdrawalView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Withdrawing money to a payment rail (PayPal email, or a simulated payout). The money is taken from the account
 * at once and held; status CREATED means the rail is still sending it, COMPLETED that it was sent, FAILED that it
 * came back to the account.
 */
@RestController
@RequestMapping("/api/v1/withdrawals")
public class WithdrawalController {
    private final WithdrawalService withdrawals;

    public WithdrawalController(WithdrawalService withdrawals) {
        this.withdrawals = withdrawals;
    }

    /** {@code destination}: a PayPal email for PAYPAL, free text (e.g. an EcoCash number) for SIMULATED. */
    public record StartRequest(
            @NotBlank @Pattern(regexp = "^\\d{10}$", message = "must be 10 digits") String accountNumber,
            @NotNull @DecimalMin("1.00") @Digits(integer = 15, fraction = 2) BigDecimal amount,
            @NotBlank String rail,
            @NotBlank @Size(max = 200) String destination,
            @NotBlank @Pattern(regexp = "^\\d{6}$", message = "must be exactly 6 digits") String pin) {}

    /** Optional Idempotency-Key: a retried request returns the first withdrawal instead of sending money twice. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public WithdrawalView start(@AuthenticationPrincipal Long userId, @Valid @RequestBody StartRequest r,
                                @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        if (idempotencyKey != null && (idempotencyKey.isBlank() || idempotencyKey.length() > 64)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be 1 to 64 characters");
        }
        return withdrawals.start(userId, new StartWithdrawal(r.accountNumber(), r.amount(), r.rail(), r.destination(), r.pin()),
                idempotencyKey);
    }

    @GetMapping
    public List<WithdrawalView> recent(@AuthenticationPrincipal Long userId) {
        return withdrawals.recent(userId);
    }

    @GetMapping("/{id}")
    public WithdrawalView get(@AuthenticationPrincipal Long userId, @PathVariable String id) {
        return withdrawals.get(userId, id);
    }

    /** Asks the rail for news on a withdrawal that is still being sent. Safe to repeat. */
    @PostMapping("/{id}/refresh")
    public WithdrawalView refresh(@AuthenticationPrincipal Long userId, @PathVariable String id) {
        return withdrawals.refresh(userId, id);
    }
}
