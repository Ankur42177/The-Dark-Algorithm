package com.pulse.content.auth;

import com.pulse.content.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The failed-login counter must ALWAYS carry an expiry: a counter without a TTL would lock that IP out of admin
 * login forever. INCR and EXPIRE now run as one atomic Lua script on a real Redis.
 */
class LoginThrottleIT extends IntegrationTestBase {

    @Autowired LoginThrottle throttle;
    @Autowired StringRedisTemplate redis;

    @Test
    void everyCountedFailureHasTheFifteenMinuteWindow() {
        String ip = "203.0.113." + (UUID.randomUUID().hashCode() & 0xff);
        redis.delete(LoginThrottle.key(ip));

        throttle.recordFailure(ip);
        throttle.recordFailure(ip);

        assertThat(redis.opsForValue().get(LoginThrottle.key(ip))).isEqualTo("2");
        Long ttl = redis.getExpire(LoginThrottle.key(ip), TimeUnit.SECONDS);
        assertThat(ttl).isBetween(LoginThrottle.WINDOW.toSeconds() - 5, LoginThrottle.WINDOW.toSeconds());
        redis.delete(LoginThrottle.key(ip));
    }

    @Test
    void aCounterLeftWithoutExpiryByTheOldCodeIsHealedOnTheNextFailure() {
        String ip = "198.51.100.7";
        redis.opsForValue().set(LoginThrottle.key(ip), String.valueOf(LoginThrottle.MAX_FAILURES));   // no TTL!
        assertThat(redis.getExpire(LoginThrottle.key(ip))).isEqualTo(-1L);
        assertThat(throttle.isBlocked(ip)).isTrue();

        throttle.recordFailure(ip);

        assertThat(redis.getExpire(LoginThrottle.key(ip), TimeUnit.SECONDS)).isPositive();    // the lock-out will end
        redis.delete(LoginThrottle.key(ip));
    }
}
