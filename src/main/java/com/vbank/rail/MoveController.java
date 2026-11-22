package com.vbank.rail;

import com.vbank.common.ApiException;
import com.vbank.rail.MoveService.MoveView;
import com.vbank.rail.MoveService.StartMove;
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
 * Moving money between rails in one step (e.g. PayPal to EcoCash). Start it, then (like a top-up) approve at
 * {@code approvalUrl} or on the phone, and call {@code /refresh} until the status is final.
 */
@RestController
@RequestMapping("/api/v1/moves")
public class MoveController {
    private final MoveService moves;

    public MoveController(MoveService moves) {
        this.moves = moves;
    }

    /** {@code payer}: the number paying, for a PHONE source. {@code destination}: where it goes (email or number). */
    public record StartRequest(
            @NotBlank @Pattern(regexp = "^\\d{10}$", message = "must be 10 digits") String accountNumber,
            @NotNull @DecimalMin("1.00") @Digits(integer = 15, fraction = 2) BigDecimal amount,
            @NotBlank String fromRail,
            @Size(max = 20) String payer,
            @NotBlank String toRail,
            @NotBlank @Size(max = 200) String destination,
            @NotBlank @Pattern(regexp = "^\\d{6}$", message = "must be exactly 6 digits") String pin,
            @Pattern(regexp = "(?i)^(web|mobile)$", message = "must be WEB or MOBILE") String client) {}

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public MoveView start(@AuthenticationPrincipal Long userId, @Valid @RequestBody StartRequest r,
                          @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        if (idempotencyKey != null && (idempotencyKey.isBlank() || idempotencyKey.length() > 64)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be 1 to 64 characters");
        }
        return moves.start(userId, new StartMove(r.accountNumber(), r.amount(), r.fromRail(), r.payer(), r.toRail(),
                r.destination(), r.pin(), TopUpClient.parse(r.client())), idempotencyKey);
    }

    @GetMapping
    public List<MoveView> recent(@AuthenticationPrincipal Long userId) {
        return moves.recent(userId);
    }

    @GetMapping("/{id}")
    public MoveView get(@AuthenticationPrincipal Long userId, @PathVariable String id) {
        return moves.get(userId, id);
    }

    /** Checks the source payment and moves it along. Safe to repeat. */
    @PostMapping("/{id}/refresh")
    public MoveView refresh(@AuthenticationPrincipal Long userId, @PathVariable String id) {
        return moves.refresh(userId, id);
    }
}
