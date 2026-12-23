// Author: Animesh Kumar Dubey
package com.animesh.treasury.overview;

import com.animesh.treasury.audit.AuditArchive;
import com.animesh.treasury.audit.AuditTrail;
import com.animesh.treasury.cases.CaseStore;
import com.animesh.treasury.cases.RiskCase.Status;
import com.animesh.treasury.market.MarketData;
import com.animesh.treasury.outbox.Outbox;
import com.animesh.treasury.screening.Screening;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

/** The numbers that the alerts watch. */
@Component
public class Gauges {
    private static final Logger LOG = LoggerFactory.getLogger(Gauges.class);
    private static final Duration SOON = Duration.ofHours(4);
    private static final Duration SLOW = Duration.ofSeconds(30);

    private record Reading(String description, LongSupplier read) {
    }

    private final Map<String, Reading> readings;
    private final Map<String, AtomicLong> values;

    public Gauges(CaseStore cases, Outbox outbox, Screening screening, MarketData market, AuditTrail audit,
            AuditArchive archive, MeterRegistry meters, Clock clock) {
        this.readings = Map.of(
                "treasury.audit.unarchived.seconds", new Reading("Age of the oldest audit entry in no locked file yet",
                        archive::oldestWaiting),
                "treasury.cases.open", new Reading("Held payments that wait for a proposal",
                        () -> cases.count(Status.OPEN)),
                "treasury.cases.proposed", new Reading("Held payments that wait for a second person",
                        () -> cases.count(Status.PROPOSED)),
                "treasury.cases.checking", new Reading("Decided payments whose rail does not say what it did",
                        () -> cases.count(Status.CHECKING)),
                "treasury.cases.due.soon", new Reading("Held payments that will be rejected within 4 hours",
                        () -> cases.dueBefore(clock.instant().plus(SOON))),
                "treasury.payments.waiting", new Reading("Payments that wait for their screening for over 30 seconds",
                        () -> screening.waitingFor(SLOW)),
                "treasury.outbox.oldest.seconds", new Reading("Age of the oldest event that has not been sent",
                        outbox::oldestWaiting),
                "treasury.market.age.seconds", new Reading("Age of the newest exchange rate",
                        () -> market.age(clock.instant())),
                "treasury.audit.broken", new Reading("Companies whose audit trail does not fit together",
                        auditCheck(audit, clock)));
        this.values = readings.keySet().stream().collect(Collectors.toMap(name -> name, name -> new AtomicLong()));
        readings.forEach((name, reading) -> Gauge.builder(name, values.get(name), AtomicLong::get)
                .description(reading.description()).register(meters));
    }

    /** Reading a whole trail takes a while, so it is done once an hour. */
    private static LongSupplier auditCheck(AuditTrail audit, Clock clock) {
        AtomicLong broken = new AtomicLong();
        Instant[] next = {Instant.EPOCH};
        return () -> {
            if (!clock.instant().isBefore(next[0])) {
                broken.set(audit.tenants().stream().filter(tenant -> !audit.check(tenant).intact()).count());
                next[0] = clock.instant().plus(Duration.ofHours(1));
            }
            return broken.get();
        };
    }

    public void refresh() {
        try {
            readings.forEach((name, reading) -> values.get(name).set(reading.read().getAsLong()));
        } catch (DataAccessException | TransactionException away) {
            LOG.warn("The numbers for the alerts are old, because the database is away: {}", away.getMessage());
        }
    }

}
