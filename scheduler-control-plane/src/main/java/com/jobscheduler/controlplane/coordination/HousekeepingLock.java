package com.jobscheduler.controlplane.coordination;

import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * A lock in Redis that expires by itself. It only saves work: it can expire while its holder is still running, and
 * Redis can lose it, so nothing may depend on it for correctness.
 */
@Component
class HousekeepingLock {

    private static final Logger log = LoggerFactory.getLogger(HousekeepingLock.class);

    enum Acquisition {
        ACQUIRED,
        HELD_BY_ANOTHER,
        REDIS_UNAVAILABLE
    }

    /** Checking and changing in one script, because the lock could pass to another holder between two commands. */
    private static final RedisScript<Long> RENEW = RedisScript.of("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('PEXPIRE', KEYS[1], ARGV[2]) end
            return 0
            """, Long.class);

    private static final RedisScript<Long> RELEASE = RedisScript.of("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;

    HousekeepingLock(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** @param holder unique for each acquisition */
    Acquisition acquire(String task, String holder, Duration duration) {
        try {
            return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key(task), holder, duration))
                    ? Acquisition.ACQUIRED : Acquisition.HELD_BY_ANOTHER;
        } catch (DataAccessException e) {
            log.debug("Could not acquire the lock", e);
            return Acquisition.REDIS_UNAVAILABLE;
        }
    }

    /** @return false if the lock has expired or belongs to another holder; true if that is unknown */
    boolean renew(String task, String holder, Duration duration) {
        try {
            return redis.execute(RENEW, List.of(key(task)), holder, String.valueOf(duration.toMillis())) == 1;
        } catch (DataAccessException e) {
            log.debug("Could not renew the lock", e);
            return true;
        }
    }

    /** Does nothing if the lock belongs to another holder by now. */
    void release(String task, String holder) {
        try {
            redis.execute(RELEASE, List.of(key(task)), holder);
        } catch (DataAccessException e) {
            log.debug("Could not release the lock, it will expire", e);
        }
    }

    static String key(String task) {
        return "jobscheduler:lock:" + task;
    }
}
