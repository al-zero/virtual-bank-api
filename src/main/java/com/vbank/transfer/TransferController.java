package com.vbank.transfer;

import com.vbank.common.ApiException;
import com.vbank.transfer.TransferDtos.TransferRequest;
import com.vbank.transfer.TransferDtos.TransferResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/transfers")
public class TransferController {
    private final TransferService transfers;

    public TransferController(TransferService transfers) {
        this.transfers = transfers;
    }

    /**
     * Send money to another customer's account in the same currency. An optional Idempotency-Key header
     * (any unique string per attempt, e.g. a UUID) makes a retried request return the first result instead
     * of sending the money twice.
     */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public TransferResponse send(@AuthenticationPrincipal Long userId, @Valid @RequestBody TransferRequest r,
                                 @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        if (idempotencyKey != null && (idempotencyKey.isBlank() || idempotencyKey.length() > 64)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be 1 to 64 characters");
        }
        return transfers.transfer(userId, r, idempotencyKey);
    }
}
