// Author: Animesh Kumar Dubey
package com.animesh.treasury.intake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;

class RememberedTest {
    @Test
    void withoutRedisTheDatabaseHasToCheck() {
        StringRedisTemplate redis = mock();
        when(redis.opsForValue()).thenThrow(new RedisConnectionFailureException("away"));
        Remembered remembered = new Remembered(redis);
        remembered.add("t", "key", UUID.randomUUID(), "hash");
        assertThat(remembered.find("t", "key")).isEmpty();
    }
}
