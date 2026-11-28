package com.example.distributed_rate_limiter.ratelimiter;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

public final class RedisLuaExecutor {
    private final StringRedisTemplate redisTemplate;
    private final Timer timer;

    public RedisLuaExecutor(StringRedisTemplate redisTemplate, MeterRegistry registry, String algorithm) {
        this.redisTemplate = redisTemplate;
        timer = registry == null ? null : Timer.builder("rate.limiter.redis.lua")
                .description("Client-observed duration of a Redis Lua script invocation")
                .tag("algorithm", algorithm)
                .register(registry);
    }

    public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
        if (timer == null) {
            return redisTemplate.execute(script, keys, args);
        }
        return timer.record(() -> redisTemplate.execute(script, keys, args));
    }
}
