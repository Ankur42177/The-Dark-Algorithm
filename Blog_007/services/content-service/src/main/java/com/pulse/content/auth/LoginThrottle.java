package com.pulse.content.auth;

import com.pulse.content.cache.PostCache;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Brute-force protection: max 5 failed logins per IP per 15 minutes (PLAN §15), counted in Redis
 * ("fixed window" counter: INCR + EXPIRE, done atomically in one Lua script). The gateway (Phase 5) adds a second,
 * coarser limit. If Redis is down we fail OPEN (allow), logged — BCrypt's slowness still limits guessing speed.
 */
@Component
public class LoginThrottle {

    static final int MAX_FAILURES = 5;
    static final Duration WINDOW = Duration.ofMinutes(15);

    /**
     * INCR + EXPIRE as ONE atomic step. Redis runs a Lua script start-to-finish with nothing else in between, so the
     * counter can never exist WITHOUT an expiry. (Two separate calls — INCR, then EXPIRE when the count is 1 — leave
     * a key with no TTL if the process dies or Redis hiccups in between: that IP would be locked out of admin login
     * FOREVER.) {@code PTTL < 0} also heals such a key left behind by the old code: it gets its expiry on the next
     * failure. KEYS[1] = the counter, ARGV[1] = the window in milliseconds. Returns the new count.
     */
    static final RedisScript<Long> INCR_WITH_WINDOW = RedisScript.of("""
            local n = redis.call('INCR', KEYS[1])
            if n == 1 or redis.call('PTTL', KEYS[1]) < 0 then
              redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return n
            """, Long.class);

    private final StringRedisTemplate redis;
    private final PostCache breaker;

    public LoginThrottle(StringRedisTemplate redis, PostCache breaker) {
        this.redis = redis;
        this.breaker = breaker;
    }

    public boolean isBlocked(String ip) {
        if (!breaker.redisUsable()) {
            return false;
        }
        try {
            String v = redis.opsForValue().get(key(ip));
            return v != null && Integer.parseInt(v) >= MAX_FAILURES;
        } catch (RuntimeException e) {
            breaker.tripBreaker(e);
            return false;
        }
    }

    public void recordFailure(String ip) {
        if (!breaker.redisUsable()) {
            return;
        }
        try {
            // the window starts at the first failure; one round-trip, atomic (see INCR_WITH_WINDOW)
            redis.execute(INCR_WITH_WINDOW, List.of(key(ip)), String.valueOf(WINDOW.toMillis()));
        } catch (RuntimeException e) {
            breaker.tripBreaker(e);
        }
    }

    public void reset(String ip) {
        if (breaker.redisUsable()) {
            try {
                redis.delete(key(ip));
            } catch (RuntimeException e) {
                breaker.tripBreaker(e);
            }
        }
    }

    static String key(String ip) {
        return "auth:fail:" + ip;
    }
}
