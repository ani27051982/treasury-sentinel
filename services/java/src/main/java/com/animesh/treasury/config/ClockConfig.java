// Author: Animesh Kumar Dubey
package com.animesh.treasury.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
public class ClockConfig {
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /**
     * A thread for each timer in {@link com.animesh.treasury.overview.Background}. The usual single one would
     * stand still while the relay waits for a Kafka that is away, and held payments must expire in time.
     */
    @Bean
    ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(7);
        scheduler.setThreadNamePrefix("timer-");
        return scheduler;
    }
}
