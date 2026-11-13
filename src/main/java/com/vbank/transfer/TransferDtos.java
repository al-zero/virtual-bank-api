package com.vbank.transfer;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;

public final class TransferDtos {
    private TransferDtos() {}

    public record TransferRequest(
            @NotBlank @Pattern(regexp = "^\\d{10}$", message = "must be 10 digits") String fromAccountNumber,
            @NotBlank @Pattern(regexp = "^\\d{10}$", message = "must be 10 digits") String toAccountNumber,
            @NotNull @DecimalMin(value = "0.01") @Digits(integer = 15, fraction = 2) BigDecimal amount,
            @Size(max = 140) String description,
            @NotBlank @Pattern(regexp = "^\\d{6}$", message = "must be exactly 6 digits") String pin) {}

    public record TransferResponse(String reference, String status, String currency, BigDecimal amount,
                                   String fromAccountNumber, String toAccountNumber, String recipientName,
                                   String description, BigDecimal balanceAfter, Instant createdAt) {}
}
