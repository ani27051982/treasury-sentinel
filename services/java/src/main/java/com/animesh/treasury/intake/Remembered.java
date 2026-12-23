// Author: Animesh Kumar Dubey
package com.animesh.treasury.intake;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Answers a repeated event from Redis without asking the database. It only makes repeats cheap: the
 * unique key in PostgreSQL is what prevents a second payment, also while Redis is away.
 */
@Component
public class Remembered {
    private static final Logger LOG = LoggerFactory.getLogger(Remembered.class);
    private static final Duration FOR = Duration.ofHours(24);
    private final StringRedisTemplate redis;

    public Remembered(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public record Seen(UUID paymentId, String bodyHash) {
    }

    private static String key(String tenant, String eventKey) {
        return "seen:" + tenant + ":" + eventKey;
    }

    Optional<Seen> find(String tenant, String eventKey) {
        try {
            return Optional.ofNullable(redis.opsForValue().get(key(tenant, eventKey)))
                    .map(value -> new Seen(UUID.fromString(value.substring(0, 36)), value.substring(37)));
        } catch (DataAccessException away) {
            LOG.warn("Redis is away, so the database checks for repeats: {}", away.getMessage());
            return Optional.empty();
        }
    }

    void add(String tenant, String eventKey, UUID paymentId, String bodyHash) {
        try {
            redis.opsForValue().set(key(tenant, eventKey), paymentId + ":" + bodyHash, FOR);
        } catch (DataAccessException away) {
            LOG.warn("Redis did not remember an event: {}", away.getMessage());
        }
    }

    /** True the first time in {@code window}, so one burst of held payments sends one notice. */
    public boolean first(String what, Duration window) {
        try {
            return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent("alert:" + what, "1", window));
        } catch (DataAccessException away) {
            return true; // two notices are better than none
        }
    }
}
