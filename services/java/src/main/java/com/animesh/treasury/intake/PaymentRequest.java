// Author: Animesh Kumar Dubey
package com.animesh.treasury.intake;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;

/** A payment that waits at its rail until this service has looked at it. */
public record PaymentRequest(
        @NotBlank @Size(max = 64) String accountId,
        @NotNull Rail rail,
        @NotNull @DecimalMin("0.01") @Digits(integer = 16, fraction = 2) BigDecimal amount,
        @NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
        @NotBlank @Size(max = 64) String beneficiaryAccount,
        @NotNull @Pattern(regexp = "[A-Z]{2}") String beneficiaryCountry,
        @Size(max = 140) String purpose,
        @NotNull Instant requestedAt) {
}
