package com.vbank.fx;

import com.vbank.fx.FxService.ConversionView;
import com.vbank.fx.FxService.QuoteRequest;
import com.vbank.fx.FxService.RateView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Currency conversion between the signed-in user's own accounts. */
@RestController
@RequestMapping("/api/v1/fx")
public class FxController {
    private final FxService fx;

    public FxController(FxService fx) {
        this.fx = fx;
    }

    public record QuoteBody(@NotBlank String fromAccountNumber, @NotBlank String toAccountNumber,
                            @NotNull @DecimalMin(value = "0.01") @Digits(integer = 15, fraction = 2) BigDecimal amount) {}

    public record ConvertBody(@NotBlank String quoteId, @NotBlank @Pattern(regexp = "^\\d{6}$", message = "must be exactly 6 digits") String pin) {}

    /** Today's rate for a pair, e.g. ?from=AED&to=USD. For display; a quote fixes the rate. */
    @GetMapping("/rates")
    public RateView rate(@RequestParam String from, @RequestParam String to) {
        return fx.currentRate(from, to);
    }

    /** Fixes a rate for a short time (app.fx.quote-seconds). Nothing moves yet. */
    @PostMapping("/quotes")
    public ConversionView quote(@AuthenticationPrincipal Long userId, @Valid @RequestBody QuoteBody b) {
        return fx.quote(userId, new QuoteRequest(b.fromAccountNumber(), b.toAccountNumber(), b.amount()));
    }

    /** Converts at the quoted rate. Sending the same quote again returns the same conversion. */
    @PostMapping("/conversions")
    public ConversionView convert(@AuthenticationPrincipal Long userId, @Valid @RequestBody ConvertBody b) {
        return fx.convert(userId, b.quoteId(), b.pin());
    }
}
