// Author: Animesh Kumar Dubey
package com.animesh.treasury.intake;

import com.animesh.treasury.config.Problem;
import com.animesh.treasury.intake.IntakeService.Accepted;
import com.animesh.treasury.security.Caller;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** For systems that send events. The Idempotency-Key header names the event and must be the same on a repeat. */
@RestController
@RequestMapping("/api/v1")
public class IntakeController {
    static final String KEY = "Idempotency-Key";
    private final IntakeService intake;
    private final PaymentStore payments;

    public IntakeController(IntakeService intake, PaymentStore payments) {
        this.intake = intake;
        this.payments = payments;
    }

    public record Taken(UUID id, String key, boolean repeated) {
    }

    public record PaymentState(UUID id, String key, Payment.Status status) {
    }

    @PostMapping("/payment-events")
    ResponseEntity<Taken> payment(Caller caller, @RequestHeader(KEY) String key,
            @Valid @RequestBody PaymentRequest request) {
        Accepted taken = intake.payment(caller.tenant(), caller.name(), usable(key), request);
        return ResponseEntity.accepted().location(URI.create("/api/v1/payment-events/" + key))
                .body(new Taken(taken.id(), key, taken.repeated()));
    }

    @GetMapping("/payment-events/{key}")
    PaymentState state(Caller caller, @PathVariable String key) {
        Payment payment = payments.byKey(caller.tenant(), key).orElseThrow(() -> Problem.notFound("payment event"));
        return new PaymentState(payment.id(), key, payment.status());
    }

    @PostMapping("/balance-events")
    ResponseEntity<Taken> balance(Caller caller, @RequestHeader(KEY) String key,
            @Valid @RequestBody BalanceRequest request) {
        Accepted taken = intake.balance(caller.tenant(), usable(key), request);
        return ResponseEntity.accepted().body(new Taken(taken.id(), key, taken.repeated()));
    }

    static String usable(String key) {
        if (!key.matches("[A-Za-z0-9._-]{8,80}")) {
            throw Problem.unusable("The Idempotency-Key must have 8 to 80 letters, digits, dots, dashes or underscores");
        }
        return key;
    }
}
