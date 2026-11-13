package com.vbank.rail;

import com.vbank.rail.PaymentRailAdapter.WebhookRejectedException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Provider callbacks, e.g. POST /api/v1/webhooks/paypal. Public, but nothing is acted on until the adapter has
 * verified the signature. 200 tells the provider to stop; any 5xx makes it deliver again later.
 */
@RestController
@RequestMapping("/api/v1/webhooks")
public class WebhookController {
    private static final Logger log = LoggerFactory.getLogger(WebhookController.class);

    private final TopUpService topUps;

    public WebhookController(TopUpService topUps) {
        this.topUps = topUps;
    }

    /** The body is taken as the exact string received, because the signature covers those bytes. */
    @PostMapping("/{rail}")
    public ResponseEntity<Void> receive(@PathVariable String rail, @RequestBody String body, HttpServletRequest request) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (String name : Collections.list(request.getHeaderNames())) {
            headers.put(name, request.getHeader(name));
        }
        try {
            topUps.handleWebhook(rail, headers, body);
            return ResponseEntity.ok().build();
        } catch (WebhookRejectedException e) {
            log.warn("Rejected {} webhook: {}", rail, e.getMessage());
            return ResponseEntity.badRequest().build();
        }
    }
}
