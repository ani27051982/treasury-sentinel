// Author: Animesh Kumar Dubey
package com.animesh.treasury.intake;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;

/** The booked balance of one account at one moment, from the ledger. */
public record BalanceRequest(
        @NotBlank @Size(max = 64) String accountId,
        @NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
        @NotNull @Digits(integer = 16, fraction = 2) BigDecimal balance,
        @PositiveOrZero @Digits(integer = 16, fraction = 2) BigDecimal creditLimit,
        @NotNull Instant asOf) {
}
