package com.jobscheduler.controlplane.auth;

import com.jobscheduler.controlplane.error.ApiException;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Counts attempts in fixed windows shared by all control-plane instances. If Redis is unavailable, attempts are
 * allowed, so that an outage of an auxiliary service does not lock everyone out.
 */
@Component
class RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);

    /** One script, so that a crash between the two commands cannot leave a counter that never expires. */
    private static final RedisScript<Long> COUNT = RedisScript.of("""
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[2]) end
            if count > tonumber(ARGV[1]) then return redis.call('PTTL', KEYS[1]) end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;

    RateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Counts an attempt before it is carried out, so that parallel attempts cannot exceed the limit. */
    void check(String key, RateLimitProperties.Limit limit) {
        long blockedForMillis;
        try {
            blockedForMillis = redis.execute(COUNT, List.of(redisKey(key)),
                    String.valueOf(limit.attempts()), String.valueOf(limit.window().toMillis()));
        } catch (DataAccessException e) {
            log.warn("Rate limiting is inactive because Redis is unavailable: {}", e.getMessage());
            return;
        }
        if (blockedForMillis > 0) {
            throw ApiException.tooManyRequests(Duration.ofMillis(blockedForMillis));
        }
    }

    void reset(String key) {
        try {
            redis.delete(redisKey(key));
        } catch (DataAccessException e) {
            log.warn("Could not reset a rate limit because Redis is unavailable: {}", e.getMessage());
        }
    }

    private static String redisKey(String key) {
        return "jobscheduler:rate-limit:" + key;
    }
}
