// Author: Animesh Kumar Dubey
package com.animesh.treasury.overview;

import com.animesh.treasury.audit.AuditArchive;
import com.animesh.treasury.command.CommandRunner;
import com.animesh.treasury.liquidity.Liquidity;
import com.animesh.treasury.outbox.OutboxRelay;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Everything that runs by the clock. Off in tests, which call the work directly. */
@Component
@ConditionalOnProperty(name = "treasury.background", havingValue = "true", matchIfMissing = true)
public class Background {
    private final OutboxRelay outbox;
    private final CommandRunner commands;
    private final AuditArchive archive;
    private final Liquidity liquidity;
    private final Gauges gauges;

    public Background(OutboxRelay outbox, CommandRunner commands, AuditArchive archive, Liquidity liquidity,
            Gauges gauges) {
        this.outbox = outbox;
        this.commands = commands;
        this.archive = archive;
        this.liquidity = liquidity;
        this.gauges = gauges;
    }

    @Scheduled(fixedDelayString = "${treasury.every.relay:PT0.5S}")
    public void relay() {
        while (outbox.relay() > 0) {
            // keep going until nothing is due
        }
    }

    @Scheduled(fixedDelayString = "${treasury.every.expiry:PT10S}")
    public void expire() {
        commands.expire();
    }

    @Scheduled(fixedDelayString = "${treasury.every.sweep:PT1M}", initialDelayString = "${treasury.every.sweep:PT1M}")
    public void sweep() {
        commands.sweep();
    }

    @Scheduled(fixedDelayString = "${treasury.every.archive:PT5M}")
    public void archive() {
        archive.archive();
    }

    @Scheduled(fixedDelayString = "${treasury.every.forecast:PT15M}", initialDelayString = "${treasury.every.forecast-delay:PT1M}")
    public void forecast() {
        liquidity.refreshAll();
    }

    @Scheduled(fixedDelayString = "${treasury.every.gauges:PT10S}")
    public void measure() {
        gauges.refresh();
    }

    @Scheduled(fixedDelayString = "${treasury.every.clean-up:PT1H}")
    public void cleanUp() {
        outbox.cleanUp();
    }
}
