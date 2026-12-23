// Author: Animesh Kumar Dubey
package com.animesh.treasury.screening;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/** Screens payments one batch after another, on its own thread. Off in tests, which call it directly. */
@Component
@ConditionalOnProperty(name = "treasury.background", havingValue = "true", matchIfMissing = true)
public class ScreeningLoop implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(ScreeningLoop.class);
    private static final Duration PAUSE = Duration.ofSeconds(1);
    private final Screening screening;
    private final ScreeningSignal signal;
    private volatile Thread thread;

    public ScreeningLoop(Screening screening, ScreeningSignal signal) {
        this.screening = screening;
        this.signal = signal;
    }

    @Override
    public void start() {
        thread = Thread.ofVirtual().name("screening").start(this::run);
    }

    private void run() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    if (screening.batch() == 0) {
                        signal.await(PAUSE);
                    }
                } catch (RuntimeException error) {
                    LOG.error("Screening stopped for a moment; the payments wait at their rails", error);
                    Thread.sleep(PAUSE);
                }
            }
        } catch (InterruptedException stopped) {
            LOG.info("Screening ended");
        }
    }

    @Override
    public void stop() {
        thread.interrupt();
        try {
            thread.join(Duration.ofSeconds(5));
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
        thread = null;
    }

    @Override
    public boolean isRunning() {
        return thread != null;
    }
}
