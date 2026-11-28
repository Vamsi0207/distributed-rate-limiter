package com.example.distributed_rate_limiter.integration;

import com.example.distributed_rate_limiter.ratelimiter.tokenbucket.TokenBucketRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "management.server.port=0"})
@ActiveProfiles("local-monitoring")
class MonitoringIntegrationTest {
    @LocalServerPort
    private int appPort;

    @LocalManagementPort
    private int managementPort;

    @Autowired
    private TokenBucketRateLimiter tokenBucket;

    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void exposesDecisionCountersAndRedisTimersOnTheManagementPort() throws Exception {
        assertNotEquals(appPort, managementPort);
        try (HttpClient client = HttpClient.newHttpClient()) {
            assertEquals("UP", body(get(client, managementPort, "/actuator/health")).path("status").asString());
            assertEquals(404, get(client, appPort, "/actuator/health").statusCode());
            assertEquals(404, get(client, managementPort, "/actuator/env").statusCode());

            String key = "monitoring-" + UUID.randomUUID();
            HttpRequest request = request(appPort, "/api/v1/rate-limit/check")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"key\":\"" + key + "\"}"))
                    .build();

            int allowed = 0;
            int status;
            do {
                status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
                if (status == 200) {
                    allowed++;
                }
            } while (status == 200 && allowed < 11);
            assertEquals(429, status);
            // Allow for one real fixed-window boundary during the requests.
            assertTrue(allowed >= 5 && allowed <= 10);
            assertTrue(tokenBucket.tryAcquire(key).allowed());

            assertEquals(allowed, measurement(client, "rate.limiter.decisions?tag=outcome:allowed", "COUNT"));
            assertEquals(1, measurement(client, "rate.limiter.decisions?tag=outcome:rejected", "COUNT"));

            String fixedTimer = "rate.limiter.redis.lua?tag=algorithm:fixed_window";
            String tokenTimer = "rate.limiter.redis.lua?tag=algorithm:token_bucket";
            assertEquals(allowed + 1, measurement(client, fixedTimer, "COUNT"));
            assertEquals(1, measurement(client, tokenTimer, "COUNT"));
            assertTrue(measurement(client, fixedTimer, "TOTAL_TIME") > 0);
            assertTrue(measurement(client, tokenTimer, "TOTAL_TIME") > 0);
        }
    }

    private double measurement(HttpClient client, String selector, String statistic) throws Exception {
        JsonNode response = body(get(client, managementPort, "/actuator/metrics/" + selector));
        for (JsonNode measurement : response.path("measurements")) {
            if (statistic.equals(measurement.path("statistic").asString())) {
                return measurement.path("value").asDouble();
            }
        }
        throw new AssertionError("Missing " + statistic + " for " + selector);
    }

    private JsonNode body(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return mapper.readTree(response.body());
    }

    private HttpResponse<String> get(HttpClient client, int port, String path) throws Exception {
        return client.send(request(port, path).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpRequest.Builder request(int port, String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5));
    }
}
