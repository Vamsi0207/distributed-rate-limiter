# Distributed Rate Limiter

A Redis-backed distributed rate limiter built with Java 21 and Spring Boot.

The system implements **Fixed Window** and **Token Bucket** rate-limiting algorithms using Redis Lua scripts for atomic state updates across concurrent requests.

## Why this project?

In a distributed application, maintaining rate-limit counters inside application memory is unreliable because each application instance has its own state.

```text
             ┌─────────────────┐
             │   Client        │
             └────────┬────────┘
                      │
                      ▼
             ┌─────────────────┐
             │ Rate Limit API  │
             └────────┬────────┘
                      │
          ┌───────────┴───────────┐
          ▼                       ▼
   ┌──────────────┐        ┌──────────────┐
   │ Instance A   │        │ Instance B   │
   └──────┬───────┘        └──────┬───────┘
          │                       │
          └───────────┬───────────┘
                      ▼
              ┌─────────────┐
              │    Redis    │
              │  + Lua      │
              └─────────────┘
```

Redis provides shared state while Lua ensures that checking and modifying the rate-limit state happens atomically.

---

## Features

- Distributed rate limiting using Redis
- Fixed Window algorithm
- Token Bucket algorithm
- Atomic Redis Lua scripts
- Concurrent request handling
- Redis TTL-based state cleanup
- HTTP `429 Too Many Requests`
- `Retry-After` response header
- Deterministic time-based testing using `Clock`
- Spring Boot integration tests
- HTTP integration tests
- Docker-based Redis

---

## Technology Stack

- **Java 21**
- **Spring Boot 4.1.1**
- **Maven**
- **Spring Data Redis**
- **Redis**
- **Redis Lua**
- **Docker**
- **JUnit 5**

---

# Architecture

```text
                    HTTP Client
                         │
                         ▼
              ┌─────────────────────┐
              │  RateLimitController│
              └──────────┬──────────┘
                         │
                         ▼
              ┌─────────────────────┐
              │    RateLimiter      │
              │     Interface       │
              └──────────┬──────────┘
                         │
              ┌──────────┴──────────┐
              │                     │
              ▼                     ▼
      ┌───────────────┐     ┌───────────────┐
      │ Fixed Window  │     │ Token Bucket  │
      │ Rate Limiter  │     │ Rate Limiter  │
      └───────┬───────┘     └───────┬───────┘
              │                     │
              ▼                     ▼
        ┌────────────────────────────────┐
        │          Redis Lua              │
        │     Atomic State Operation      │
        └────────────────┬───────────────┘
                         │
                         ▼
                  ┌─────────────┐
                  │    Redis    │
                  └─────────────┘
```

The application does not maintain rate-limit state in JVM memory. Multiple application instances can therefore share the same Redis-backed state.

---

# Fixed Window

The Fixed Window algorithm divides time into fixed intervals.

Example configuration:

```text
Limit  = 5 requests
Window = 60 seconds
```

For every request, the application calculates:

```text
windowId = epochSeconds / windowSeconds
```

The Redis key is:

```text
rate-limit:fixed:<key>:<windowId>
```

Example:

```text
rate-limit:fixed:user-123:29384721
```

The Redis value represents the number of requests consumed in that window.

### Request flow

```text
Request
   │
   ▼
Calculate window ID
   │
   ▼
Build Redis key
   │
   ▼
Execute Lua script
   │
   ├── Limit available ──► Increment counter ──► Allow
   │
   └── Limit reached ─────────────────────────► Reject
```

### Advantages

- Simple implementation
- Low state complexity
- Efficient Redis operations
- Easy to reason about

### Limitation

Fixed Window can produce a burst around window boundaries.

For example, a client could make:

```text
5 requests near the end of Window 1
5 requests immediately after Window 2 begins
```

This is one reason the project also implements Token Bucket.

---

# Token Bucket

The Token Bucket algorithm models request capacity using tokens.

Current configuration:

```text
Capacity    = 5 tokens
Refill rate = 1 token / second
```

Each key maintains:

```text
tokens
last_refill_time
```

Redis key:

```text
rate-limit:token:<key>
```

### Refill calculation

When a request arrives:

```text
elapsed = currentTime - lastRefillTime

newTokens =
    min(
        capacity,
        currentTokens + elapsed * refillRate
    )
```

If at least one token is available:

```text
tokens = tokens - 1
```

and the request is allowed.

Otherwise the request is rejected.

### Example

With capacity `5`:

```text
Request 1 → Allowed
Request 2 → Allowed
Request 3 → Allowed
Request 4 → Allowed
Request 5 → Allowed
Request 6 → Rejected
```

After one second, one token becomes available again.

This allows controlled bursts while maintaining a sustainable request rate.

---

# Why Redis?

A distributed rate limiter needs shared state.

An in-memory implementation would behave like:

```text
Instance A → counter = 5

Instance B → counter = 5
```

The instances do not share their counters.

With Redis:

```text
Instance A ──┐
Instance B ──┼──► Redis
Instance C ──┘
```

All instances operate on the same state.

Redis also provides:

- Atomic operations
- Low-latency access
- TTL support
- Lua scripting
- Shared state across application instances

---

# Why Lua?

A naive implementation might perform:

```text
GET counter
    ↓
Check limit
    ↓
INCR counter
```

Under concurrent requests, two clients could both read the same value before either increments it.

For example:

```text
Request A → GET → 4
Request B → GET → 4

Request A → Check → Allowed
Request B → Check → Allowed

Request A → INCR
Request B → INCR
```

This can violate the intended limit.

Instead, the complete decision is executed inside Redis:

```text
GET
 ↓
Check
 ↓
Increment
 ↓
Set/refresh TTL
 ↓
Return result
```

The Lua script executes atomically within Redis.

Therefore the important property is:

> The rate-limit decision and state mutation happen atomically inside Redis.

---

# Redis TTL

Rate-limit state should not remain in Redis forever for inactive clients.

### Fixed Window

The fixed-window key expires at the end of the current window.

```text
rate-limit:fixed:<key>:<windowId>
```

### Token Bucket

Token Bucket state uses a configurable inactivity TTL.

```text
rate-limit:token:<key>
```

The TTL is a lifecycle mechanism. It is not required for the mathematical correctness of token refill.

---

# HTTP API

## Endpoint

```http
POST /api/v1/rate-limit/check
```

### Request

```json
{
  "key": "user-123"
}
```

### Allowed response

```http
HTTP/1.1 200 OK
```

```json
{
  "allowed": true,
  "remaining": 4,
  "retryAfter": 0
}
```

### Rate-limited response

```http
HTTP/1.1 429 Too Many Requests
Retry-After: 12
```

```json
{
  "allowed": false,
  "remaining": 0,
  "retryAfter": 12
}
```

The `Retry-After` header tells the client how long it should approximately wait before retrying.

---

# Testing

The project uses multiple testing layers:

```text
Unit / Algorithm Tests
          │
          ▼
Redis-backed Tests
          │
          ▼
Concurrency Tests
          │
          ▼
Spring Integration Tests
          │
          ▼
HTTP Integration Tests
```

Current test suite:

```text
Fixed Window tests             3
Token Bucket tests            11
Controller tests               2
Application context test       1
Redis integration tests        2
HTTP integration tests         3
Monitoring integration test    1
                               ──
Total                         23
```

Current result:

```text
Tests run: 23
Failures: 0
Errors: 0
Skipped: 0

BUILD SUCCESS
```

---

# Concurrency Testing

The fixed-window concurrency test submits 100 direct limiter calls for the same key to a 20-worker pool.

```text
100 attempts, up to 20 at a time
          │
          ▼
    Redis + Lua
          │
          ▼
Only available capacity
is consumed
```

The test asserts that only five attempts are allowed in the fixed window.

---

# Deterministic Time Testing

Rate limiters depend heavily on time.

Using the system clock directly in tests can produce flaky tests.

The implementation therefore accepts a Java `Clock`.

Production:

```java
Clock.systemUTC()
```

Tests:

```java
Clock.fixed(...)
```

This allows tests to simulate time progression without actually waiting for long periods.

---

# Project Structure

```text
distributed-rate-limiter/
│
├── pom.xml
├── README.md
│
└── src/
    │
    ├── main/
    │   ├── java/
    │   │   └── com/example/distributed_rate_limiter/
    │   │       │
    │   │       ├── api/
    │   │       │   ├── RateLimitController.java
    │   │       │   ├── RateLimitRequest.java
    │   │       │   └── RateLimitResponse.java
    │   │       │
    │   │       ├── config/
    │   │       │   └── RateLimiterConfig.java
    │   │       │
    │   │       └── ratelimiter/
    │   │           ├── RateLimiter.java
    │   │           ├── RateLimitResult.java
    │   │           │
    │   │           ├── fixedwindow/
    │   │           │   └── FixedWindowRateLimiter.java
    │   │           │
    │   │           └── tokenbucket/
    │   │               └── TokenBucketRateLimiter.java
    │   │
    │   └── resources/
    │       ├── application.yml
    │       └── scripts/
    │           ├── fixed_window.lua
    │           └── token_bucket.lua
    │
    └── test/
        └── java/
            └── com/example/distributed_rate_limiter/
                │
                ├── api/
                │   └── RateLimitControllerTest.java
                │
                ├── fixedwindow/
                │   └── FixedWindowRateLimiterTest.java
                │
                ├── tokenbucket/
                │   └── TokenBucketRateLimiterTest.java
                │
                └── integration/
                    ├── RateLimiterIntegrationTest.java
                    └── RateLimitHttpIntegrationTest.java
```

---

# Running Locally

## 1. Start Redis

```bash
docker run -d \
  --name rate-limiter-redis \
  -p 6379:6379 \
  redis:latest
```

Verify:

```bash
docker exec -it rate-limiter-redis redis-cli ping
```

Expected:

```text
PONG
```

## 2. Start the application

Linux/macOS:

```bash
./mvnw spring-boot:run
```

Windows:

```powershell
.\mvnw.cmd spring-boot:run
```

The application starts on:

```text
http://localhost:8080
```

## 3. Run tests

Windows:

```powershell
.\mvnw.cmd clean test
```

---

# Fixed-window HTTP benchmark

With Java 21 and a dedicated Redis instance listening on localhost:6379, run these commands from the repository root. The regular test suite uses a Redis database flush, so use a disposable instance.

```bash
bash ./mvnw test
bash ./mvnw -Dtest=FixedWindowHttpBenchmark test
```

The second command starts a real Spring Boot HTTP server on a loopback port. A test-only bean uses the production limiter and Lua script with a limit of 100 and a fixed clock at the start of a 60-second window. Redis applies a real 60-second TTL, and each batch has a 45-second deadline. A fresh shared key isolates each batch. The application default is five requests per 60 seconds.

The benchmark uses 100 workers and one HTTP/1.1 client. It runs one warm-up batch followed by five measured batches, each with 1,000 total requests. Every batch asserts 100 HTTP 200 responses, 900 HTTP 429 responses, and zero other statuses. Request errors or timeouts fail the run. Peak in-flight is measured in the client from dispatch to response completion. Batch time runs from start-gate release to the last completed response. Throughput divides all completed responses by that duration, including rejections. The nearest-rank latency percentiles cover individual HTTP sends through response completion and exclude executor queue time.

## Recorded local run

On November 28, 2026, the client and embedded Tomcat 11.0.24 server shared one JVM in a Linux x86-64 Codex VM (Intel Xeon Platinum 8573C, 4 CPU cgroup quota, 32 GiB memory limit). The run used Temurin Java 21.0.13.1, Maven Wrapper 3.9.16, Spring Boot 4.1.1, and Redis 7.4.12 in a local Docker container. All six batches, including warm-up, returned 100 HTTP 200s and 900 HTTP 429s with zero other responses or timeouts.

| Batch | Wall time (s) | Completed req/s | p50 (ms) | p95 (ms) | p99 (ms) | Peak in-flight |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| warm-up | 2.178037 | 459.13 | 135.004 | 857.216 | 948.665 | 100 |
| measured-1 | 1.068655 | 935.76 | 95.599 | 175.212 | 234.208 | 100 |
| measured-2 | 0.993166 | 1006.88 | 84.819 | 194.103 | 224.370 | 100 |
| measured-3 | 0.910799 | 1097.94 | 62.046 | 231.670 | 278.424 | 100 |
| measured-4 | 0.673713 | 1484.31 | 58.847 | 148.004 | 169.906 | 100 |
| measured-5 | 0.528824 | 1890.99 | 33.485 | 129.930 | 148.978 | 100 |

These are short-batch measurements on a shared local setup. The measured rate rose over successive batches. These runs do not establish steady-state throughput or capacity across multiple application instances.

# Local monitoring

Start the application with the local monitoring profile while Redis is running.

```bash
bash ./mvnw -Dspring-boot.run.profiles=local-monitoring spring-boot:run
```

The profile exposes only the read-only health and metrics endpoints on `127.0.0.1:8081`. Actuator endpoints are disabled by default.

```bash
curl -fsS http://127.0.0.1:8081/actuator/health
curl -fsS 'http://127.0.0.1:8081/actuator/metrics/rate.limiter.decisions?tag=outcome:allowed'
curl -fsS 'http://127.0.0.1:8081/actuator/metrics/rate.limiter.decisions?tag=outcome:rejected'
curl -fsS 'http://127.0.0.1:8081/actuator/metrics/rate.limiter.redis.lua?tag=algorithm:fixed_window'
curl -fsS 'http://127.0.0.1:8081/actuator/metrics/rate.limiter.redis.lua?tag=algorithm:token_bucket'
```

Sample the two decision counts over an interval. Divide their combined increase by elapsed seconds for decision throughput, divide the rejected increase by elapsed seconds for rejected requests per second, and divide the rejected increase by the combined increase for the rejection fraction when there were decisions. The counters cover decisions returned by the rate-limit endpoint. The Redis timer records client-observed script execution calls, including failed calls, and exposes count, total time, and max. The only custom tags are outcome and algorithm.

---

# Design Trade-offs

## Application clock

The Token Bucket currently receives the current time from the application.

```text
Application
     │
     ▼
Clock.systemUTC()
     │
     ▼
Lua script
```

In a distributed deployment, different application instances can have small clock differences.

A future implementation could use Redis server time as a centralized time source.

## Fixed Window boundary burst

Fixed Window can allow bursts around window boundaries.

Token Bucket provides smoother rate control when this behavior is undesirable.

## Redis dependency

The limiter depends on Redis for shared state.

This provides distributed consistency but introduces Redis as an infrastructure dependency.

Redis availability and failure behavior therefore become important concerns for future versions.

## Integer Token Bucket

The current Token Bucket uses integer tokens and refill rates.

Fractional tokens could be supported in a future implementation using fixed-point arithmetic.

---

# Future Improvements

Potential future enhancements include:

- Redis server time for stronger distributed clock consistency
- Dynamic rate-limit configuration
- Multiple policies per endpoint
- Per-user and per-IP limits
- Hierarchical rate limits
- Redis failure handling
- Configurable fail-open/fail-closed behavior
- Production metrics collection and dashboards
- Rate-limit response headers
- Sustained load testing
- Distributed deployment

These are intentionally outside the current milestone.

---

# Engineering Focus

The core challenge of this project is not simply implementing a rate-limiting algorithm.

The main challenge is maintaining correct shared state under concurrent access across multiple application instances.

The design therefore combines:

```text
Distributed State
       +
Redis
       +
Atomic Lua Execution
       +
Concurrency Testing
       +
Deterministic Time Testing
```

The goal is to build a rate limiter that demonstrates practical distributed-systems and backend engineering concepts rather than only implementing an algorithm.
