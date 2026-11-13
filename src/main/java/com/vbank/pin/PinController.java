package com.vbank.pin;

import com.vbank.auth.AuthDtos.MessageResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/me/pin")
public class PinController {
    private final PinService pins;

    public PinController(PinService pins) {
        this.pins = pins;
    }

    public record SetPinRequest(@NotBlank String password,
                                @NotBlank @Pattern(regexp = "^\\d{6}$", message = "must be exactly 6 digits") String pin) {}

    /** Sets the PIN the first time and changes it afterwards. */
    @PutMapping
    public MessageResponse set(@AuthenticationPrincipal Long userId, @Valid @RequestBody SetPinRequest r) {
        pins.setPin(userId, r.password(), r.pin());
        return new MessageResponse("Transaction PIN saved");
    }
}
