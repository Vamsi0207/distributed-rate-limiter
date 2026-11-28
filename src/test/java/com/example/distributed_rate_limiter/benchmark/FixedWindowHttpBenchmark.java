package com.example.distributed_rate_limiter.benchmark;

import com.example.distributed_rate_limiter.ratelimiter.fixedwindow.FixedWindowRateLimiter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "server.address=127.0.0.1")
class FixedWindowHttpBenchmark {
    private static final int REQUESTS = 1_000;
    private static final int LIMIT = 100;
    private static final int CLIENTS = 100;
    private static final int MEASURED_BATCHES = 5;
    private static final Duration BATCH_TIMEOUT = Duration.ofSeconds(45);

    @LocalServerPort
    private int port;

    @TestConfiguration(proxyBeanMethods = false)
    static class BenchmarkConfiguration {
        @Bean
        @Primary
        FixedWindowRateLimiter benchmarkRateLimiter(StringRedisTemplate redis, MeterRegistry registry) {
            // Pin the window ID and pass a full 60s TTL to Redis. Each batch must finish before TTL expiry.
            Clock windowStart = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
            return new FixedWindowRateLimiter(redis, LIMIT, Duration.ofSeconds(60), windowStart, registry);
        }
    }

    @Test
    void measuresSingleWindowHttpBatches() throws Exception {
        try (HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build()) {
            runBatch(client, "warm-up");
            for (int batch = 1; batch <= MEASURED_BATCHES; batch++) {
                runBatch(client, "measured-" + batch);
            }
        }
    }

    private void runBatch(HttpClient client, String label) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + port + "/api/v1/rate-limit/check"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString("{\"key\":\"benchmark-" + UUID.randomUUID() + "\"}"))
                .build();

        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger peakInFlight = new AtomicInteger();
        List<Future<Sample>> futures = new ArrayList<>(REQUESTS);
        List<Sample> samples = new ArrayList<>(REQUESTS);
        long start;
        try (var executor = Executors.newFixedThreadPool(CLIENTS, Thread.ofVirtual().factory())) {
            try {
                for (int i = 0; i < REQUESTS; i++) {
                    futures.add(executor.submit(() -> {
                        startGate.await();
                        int active = inFlight.incrementAndGet();
                        try {
                            peakInFlight.accumulateAndGet(active, Math::max);
                            long sent = System.nanoTime();
                            int status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
                            long finished = System.nanoTime();
                            return new Sample(status, finished - sent, finished);
                        } finally {
                            inFlight.decrementAndGet();
                        }
                    }));
                }
                start = System.nanoTime();
                startGate.countDown();
                long deadline = start + BATCH_TIMEOUT.toNanos();
                for (Future<Sample> future : futures) {
                    samples.add(future.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS));
                }
            } finally {
                executor.shutdownNow();
            }
        }

        long elapsed = samples.stream().mapToLong(Sample::finished).max().orElseThrow() - start;
        long allowed = samples.stream().filter(sample -> sample.status() == 200).count();
        long rejected = samples.stream().filter(sample -> sample.status() == 429).count();
        long other = samples.size() - allowed - rejected;
        long[] latency = samples.stream().mapToLong(Sample::latency).sorted().toArray();
        double seconds = elapsed / 1_000_000_000.0;

        System.out.printf(Locale.ROOT,
                "BENCHMARK %s total=%d HTTP_200=%d HTTP_429=%d other=%d peak_in_flight=%d "
                        + "wall_s=%.6f completed_req_s=%.2f p50_ms=%.3f p95_ms=%.3f p99_ms=%.3f%n",
                label, samples.size(), allowed, rejected, other, peakInFlight.get(),
                seconds, samples.size() / seconds,
                percentileMillis(latency, 0.50), percentileMillis(latency, 0.95), percentileMillis(latency, 0.99));
        assertEquals(0, other, "Unexpected HTTP responses");
        assertEquals(LIMIT, allowed, "HTTP 200 responses");
        assertEquals(REQUESTS - LIMIT, rejected, "HTTP 429 responses");
        assertTrue(elapsed < BATCH_TIMEOUT.toNanos(), "Batch exceeded its deadline");
    }

    private static double percentileMillis(long[] sortedNanos, double percentile) {
        int index = (int) Math.ceil(percentile * sortedNanos.length) - 1;
        return sortedNanos[index] / 1_000_000.0;
    }

    private record Sample(int status, long latency, long finished) {}
}
