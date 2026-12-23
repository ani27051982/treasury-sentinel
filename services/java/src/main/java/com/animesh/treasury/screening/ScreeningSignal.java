// Author: Animesh Kumar Dubey
package com.animesh.treasury.screening;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** Wakes the screening loop as soon as a payment arrives, so it need not ask the database all the time. */
@Component
public class ScreeningSignal {
    private final Semaphore bell = new Semaphore(0);

    public void ring() {
        bell.release();
    }

    /** Returns at the next ring, or after {@code longest}. */
    void await(Duration longest) throws InterruptedException {
        if (bell.tryAcquire(longest.toMillis(), TimeUnit.MILLISECONDS)) {
            bell.drainPermits(); // one batch takes everything that waits
        }
    }
}
