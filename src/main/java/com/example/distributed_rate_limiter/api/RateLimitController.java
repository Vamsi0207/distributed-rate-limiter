package com.example.distributed_rate_limiter.api;

import com.example.distributed_rate_limiter.ratelimiter.RateLimitResult;
import com.example.distributed_rate_limiter.ratelimiter.RateLimiter;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/rate-limit")
public class RateLimitController {

    private final RateLimiter rateLimiter;

    private final Counter allowed;
    private final Counter rejected;

    public RateLimitController(
            RateLimiter rateLimiter,
            MeterRegistry registry
    ) {
        this.rateLimiter = rateLimiter;
        allowed = registry.counter("rate.limiter.decisions", "outcome", "allowed");
        rejected = registry.counter("rate.limiter.decisions", "outcome", "rejected");
    }

    @PostMapping("/check")
    public ResponseEntity<RateLimitResponse> check(
            @RequestBody RateLimitRequest request
    ) {

        RateLimitResult result =
                rateLimiter.tryAcquire(request.key());

        RateLimitResponse response =
                RateLimitResponse.from(result);

        /*
         * Request was allowed.
         */
        if (result.allowed()) {
            allowed.increment();
            return ResponseEntity
                    .ok()
                    .body(response);
        }

        /*
         * Request was rejected.
         *
         * Retry-After tells the client how many
         * seconds it should wait before retrying.
         */
        rejected.increment();
        return ResponseEntity
                .status(429)
                .header(
                        "Retry-After",
                        String.valueOf(
                                result.retryAfter()
                        )
                )
                .body(response);
    }
}