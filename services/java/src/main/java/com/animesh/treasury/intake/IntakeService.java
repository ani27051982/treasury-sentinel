// Author: Animesh Kumar Dubey
package com.animesh.treasury.intake;

import com.animesh.treasury.accounts.Positions;
import com.animesh.treasury.accounts.Positions.Position;
import com.animesh.treasury.audit.AuditTrail;
import com.animesh.treasury.config.Problem;
import com.animesh.treasury.config.TreasuryProperties;
import com.animesh.treasury.market.MarketData;
import com.animesh.treasury.outbox.Outbox;
import com.animesh.treasury.screening.ScreeningSignal;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Takes payment and balance events, from the API and from the feeds alike. The same event sent again
 * gets the first answer; the same key with another content is refused.
 */
@Service
public class IntakeService {
    private final PaymentStore payments;
    private final Remembered remembered;
    private final Positions positions;
    private final MarketData market;
    private final Masking masking;
    private final Outbox outbox;
    private final ScreeningSignal screening;
    private final TransactionTemplate transaction;
    private final JdbcClient sql;
    private final TreasuryProperties.Intake settings;
    private final Clock clock;

    public IntakeService(PaymentStore payments, Remembered remembered, Positions positions, MarketData market,
            Masking masking, Outbox outbox, ScreeningSignal screening, TransactionTemplate transaction, JdbcClient sql,
            TreasuryProperties properties, Clock clock) {
        this.payments = payments;
        this.remembered = remembered;
        this.positions = positions;
        this.market = market;
        this.masking = masking;
        this.outbox = outbox;
        this.screening = screening;
        this.transaction = transaction;
        this.sql = sql;
        this.settings = properties.intake();
        this.clock = clock;
    }

    /** @param repeated true when this event had been taken before */
    public record Accepted(UUID id, boolean repeated) {
    }

    /** What the stream processor and the analytics get to see of a payment. */
    public record PaymentTaken(UUID paymentId, String accountId, String beneficiaryKey, String rail, BigDecimal amount,
            String currency, BigDecimal amountEur, String beneficiaryCountry, Instant requestedAt) {
    }

    public record BalanceTaken(String accountId, String currency, BigDecimal balance, BigDecimal creditLimit,
            Instant asOf) {
    }

    public Accepted payment(String tenant, String source, String key, PaymentRequest request) {
        String hash = hash(request.accountId(), request.rail(), request.amount().stripTrailingZeros().toPlainString(),
                request.currency(), request.beneficiaryAccount(), request.beneficiaryCountry(), request.purpose(),
                request.requestedAt());
        Optional<Remembered.Seen> seen = remembered.find(tenant, key);
        if (seen.isPresent()) {
            return repeat(seen.get().paymentId(), seen.get().bodyHash(), hash);
        }
        Instant now = clock.instant();
        notAhead(request.requestedAt(), now);
        Payment payment = new Payment(UUID.randomUUID(), tenant, key, hash, source, request.accountId(), request.rail(),
                request.amount(), request.currency(), market.rate(request.currency()).toEur(request.amount()),
                request.beneficiaryAccount(), request.beneficiaryCountry(), request.purpose(), request.requestedAt(),
                now, Payment.Status.RECEIVED, null, null, null, null, null);
        boolean added = Boolean.TRUE.equals(transaction.execute(tx -> {
            if (!payments.add(payment)) {
                return false;
            }
            outbox.add(Outbox.PAYMENTS, tenant + ":" + payment.accountId(), "payment.taken", tenant, new PaymentTaken(
                    payment.id(), payment.accountId(), masking.key(tenant, payment.beneficiaryAccount()),
                    payment.rail().name(), payment.amount(), payment.currency(), payment.amountEur(),
                    payment.beneficiaryCountry(), payment.requestedAt()));
            return true;
        }));
        if (!added) {
            Payment first = payments.byKey(tenant, key).orElseThrow();
            return repeat(first.id(), first.bodyHash(), hash);
        }
        remembered.add(tenant, key, payment.id(), hash);
        screening.ring();
        return new Accepted(payment.id(), false);
    }

    private static Accepted repeat(UUID id, String before, String now) {
        if (!before.equals(now)) {
            throw Problem.conflict("This key was used before for a different event");
        }
        return new Accepted(id, true);
    }

    /** Stores a booked balance; a late event is kept for the history and does not replace a newer balance. */
    public Accepted balance(String tenant, String key, BalanceRequest request) {
        BigDecimal limit = request.creditLimit() == null ? BigDecimal.ZERO : request.creditLimit();
        String hash = hash(request.accountId(), request.currency(), request.balance().stripTrailingZeros().toPlainString(),
                limit.stripTrailingZeros().toPlainString(), request.asOf());
        notAhead(request.asOf(), clock.instant());
        market.rate(request.currency());
        UUID id = UUID.randomUUID();
        boolean added = Boolean.TRUE.equals(transaction.execute(tx -> {
            if (sql.sql("INSERT INTO balance_event (id, tenant, event_key, body_hash, account_id, currency, balance, "
                    + "credit_limit, as_of, received_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING")
                    .params(id, tenant, key, hash, request.accountId(), request.currency(), request.balance(), limit,
                            Outbox.utc(request.asOf()), Outbox.utc(clock.instant())).update() == 0) {
                return false;
            }
            outbox.add(Outbox.POSITIONS, tenant + ":" + request.accountId(), "balance.taken", tenant,
                    new BalanceTaken(request.accountId(), request.currency(), request.balance(), limit, request.asOf()));
            return true;
        }));
        if (!added) {
            StoredBalance first = sql.sql("SELECT id, body_hash FROM balance_event WHERE tenant = ? AND event_key = ?")
                    .params(tenant, key).query(StoredBalance.class).single();
            return repeat(first.id(), first.bodyHash(), hash);
        }
        positions.remember(tenant, new Position(request.accountId(), request.currency(), request.balance(), limit,
                request.asOf()));
        return new Accepted(id, false);
    }

    private record StoredBalance(UUID id, String bodyHash) {
    }

    private void notAhead(Instant when, Instant now) {
        if (when.isAfter(now.plus(settings.mayBeAhead()))) {
            throw Problem.unusable("The event lies in the future");
        }
    }

    private static String hash(Object... parts) {
        StringBuilder text = new StringBuilder();
        for (Object part : parts) {
            text.append(part).append('\n');
        }
        return AuditTrail.sha256(text.toString());
    }
}
