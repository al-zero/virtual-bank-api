package com.vbank.rail;

import com.vbank.common.ApiException;
import com.vbank.common.Currencies;
import com.vbank.config.AppProperties;
import com.vbank.rail.TopUpService.StartTopUp;
import com.vbank.rail.TopUpService.TopUpView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;
import java.net.URI;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

/**
 * Adding money from an external rail. The app starts a top-up, opens {@code approvalUrl} in a browser, and when
 * the user is back it calls {@code /capture} (or just reads the top-up: the return page already captured it).
 */
@RestController
@RequestMapping("/api/v1")
public class TopUpController {
    private final TopUpService topUps;
    private final PaymentRails rails;
    private final AppProperties props;

    public TopUpController(TopUpService topUps, PaymentRails rails, AppProperties props) {
        this.topUps = topUps;
        this.rails = rails;
        this.props = props;
    }

    /**
     * {@code payInMethod}: REDIRECT (approve on the provider's page) or PHONE (approve with a PIN on the phone; the
     * top-up needs {@code payer}). {@code payoutDestination}: what a withdrawal asks for, EMAIL, PHONE or TEXT.
     */
    public record RailInfo(String code, String name, boolean canPayIn, boolean canPayOut, Set<String> currencies,
                           boolean simulated, String payoutDestination, String payInMethod) {}

    /** {@code client} is WEB or MOBILE: after paying, the user is sent back to that app. */
    public record StartRequest(
            @NotBlank @Pattern(regexp = "^\\d{10}$", message = "must be 10 digits") String accountNumber,
            @NotNull @DecimalMin("1.00") @Digits(integer = 15, fraction = 2) BigDecimal amount,
            @NotBlank String rail,
            @Pattern(regexp = "(?i)^(web|mobile)$", message = "must be WEB or MOBILE") String client,
            @jakarta.validation.constraints.Size(max = 20) String payer) {}

    /** Rails this server can use right now, so clients only offer working ones. */
    @GetMapping("/rails")
    public List<RailInfo> rails() {
        return rails.all().stream()
                .map(r -> new RailInfo(r.code(), r.displayName(), r.canPayIn(), r.canPayOut(), r.currencies(), r.simulated(),
                        r.canPayOut() ? r.payoutDestination().name() : null,
                        r.canPayIn() ? r.payInMethod().name() : null))
                .sorted((a, b) -> Boolean.compare(a.simulated(), b.simulated()))
                .toList();
    }

    /** Optional Idempotency-Key: a retried request returns the first top-up instead of starting another. */
    @PostMapping("/topups")
    @ResponseStatus(HttpStatus.CREATED)
    public TopUpView start(@AuthenticationPrincipal Long userId, @Valid @RequestBody StartRequest r,
                           @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        if (idempotencyKey != null && (idempotencyKey.isBlank() || idempotencyKey.length() > 64)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be 1 to 64 characters");
        }
        return topUps.start(userId, new StartTopUp(r.accountNumber(), r.amount(), r.rail(), TopUpClient.parse(r.client()),
                r.payer()), idempotencyKey);
    }

    @GetMapping("/topups")
    public List<TopUpView> recent(@AuthenticationPrincipal Long userId) {
        return topUps.recent(userId);
    }

    @GetMapping("/topups/{id}")
    public TopUpView get(@AuthenticationPrincipal Long userId, @PathVariable String id) {
        return topUps.get(userId, id);
    }

    /** Finishes an approved top-up. Safe to call repeatedly; returns the current state. */
    @PostMapping("/topups/{id}/capture")
    public TopUpView capture(@AuthenticationPrincipal Long userId, @PathVariable String id) {
        return topUps.capture(userId, id);
    }

    // The provider redirects the user's browser here, so these are public. With a client in the path the user is
    // forwarded to that app (only to the addresses in app.clients); without one a small page is shown.

    @GetMapping(value = {"/topups/return/{rail}", "/topups/return/{rail}/{client}"}, produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> returned(@PathVariable String rail, @PathVariable(required = false) String client,
                                           @RequestParam String token) {
        TopUpView v;
        try {
            v = topUps.handleReturn(rail, token);
        } catch (ApiException e) {
            return ResponseEntity.ok(page("Something went wrong", "Open the app to check your top-up."));
        }
        ResponseEntity<String> forward = forward(TopUpClient.parse(client), v);
        if (forward != null) {
            return forward;
        }
        return ResponseEntity.ok(switch (v.status()) {
            case COMPLETED -> page("Money added", v.currency() + " " + Currencies.plain(v.amount(), v.currency())
                    + " is in your account.");
            case CREATED -> page("Almost done", "We're waiting for " + v.railName() + " to confirm. Check the app in a minute.");
            default -> page("Top-up failed", "No money was taken. You can try again in the app.");
        });
    }

    @GetMapping(value = {"/topups/cancel/{rail}", "/topups/cancel/{rail}/{client}"}, produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> cancelled(@PathVariable String rail, @PathVariable(required = false) String client,
                                            @RequestParam String token) {
        try {
            ResponseEntity<String> forward = forward(TopUpClient.parse(client), topUps.handleCancel(rail, token));
            if (forward != null) {
                return forward;
            }
        } catch (ApiException ignored) {
            // Unknown reference: show the same page.
        }
        return ResponseEntity.ok(page("Top-up cancelled", "No money was taken."));
    }

    /** Back to the app that started the top-up, which then shows the result. Null when there is none. */
    private ResponseEntity<String> forward(TopUpClient client, TopUpView v) {
        boolean move = v.onwardRail() != null; // a move goes back to the move screen, not Add money
        if (client == TopUpClient.WEB) {
            URI target = URI.create(props.clients().webUrl() + (move ? "/move?move=" : "/add-money?topup=") + v.id());
            return ResponseEntity.status(HttpStatus.FOUND).location(target).build();
        }
        if (client == TopUpClient.MOBILE) {
            // Browsers only open an app link from a page, so this page opens it and offers a button as a fallback.
            // The configured link ends in ".../topup/"; a move opens ".../move/" instead.
            String base = props.clients().mobileDeepLink();
            String link = (move ? base.replaceFirst("topup/?$", "move/") : base) + v.id();
            String title = v.status() == RailTransferStatus.COMPLETED && !move ? "Money added" : "Back to Virtual Bank";
            return ResponseEntity.ok(appPage(title, link));
        }
        return null;
    }

    private static String appPage(String title, String link) {
        String t = HtmlUtils.htmlEscape(title);
        String l = HtmlUtils.htmlEscape(link);
        return """
                <!doctype html><html><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1"><title>%s</title>
                <style>body{font-family:system-ui,sans-serif;margin:0;min-height:100vh;display:grid;place-items:center;
                background:#f4f6fb;color:#111}main{max-width:420px;padding:32px;text-align:center}
                h1{font-size:24px;margin:0 0 16px}a{display:inline-block;background:#1d4ed8;color:#fff;padding:14px 22px;
                border-radius:12px;text-decoration:none;font-weight:600}</style></head>
                <body><main><h1>%s</h1><a href="%s">Open Virtual Bank</a></main>
                <script>location.replace(%s);</script></body></html>
                """.formatted(t, t, l, jsString(link));
    }

    /** A JavaScript string literal that cannot break out of the script tag. */
    private static String jsString(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (Character.isLetterOrDigit(c) || "-_.:/".indexOf(c) >= 0) b.append(c);
            else b.append(String.format("\\u%04x", (int) c));
        }
        return b.append('"').toString();
    }

    private static String page(String title, String message) {
        return """
                <!doctype html><html><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1"><title>%s</title>
                <style>body{font-family:system-ui,sans-serif;margin:0;min-height:100vh;display:grid;place-items:center;
                background:#f4f6fb;color:#111}main{max-width:420px;padding:32px;text-align:center}
                h1{font-size:24px;margin:0 0 8px}p{color:#555;margin:0 0 4px}</style></head>
                <body><main><h1>%s</h1><p>%s</p><p>You can close this window and return to the app.</p></main></body></html>
                """.formatted(HtmlUtils.htmlEscape(title), HtmlUtils.htmlEscape(title), HtmlUtils.htmlEscape(message));
    }
}
