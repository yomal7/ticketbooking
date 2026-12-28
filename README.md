# Ticket Booking Engine

A concurrency-safe Spring Boot REST API for selling event tickets with numbered seats and 10-minute seat holds. Built with Java 21, Spring Boot 4, and PostgreSQL to guarantee that two users can never book the same seat—even under heavy concurrent traffic.

## Tech Stack

| Layer | Technology |
|---|---|
| Language | Java 21 |
| Framework | Spring Boot 4.1.2 (Web MVC, Data JPA, Validation, Actuator) |
| Database & Migrations | PostgreSQL 17, Flyway (`ddl-auto: validate`) |
| Integration & Concurrency Tests | JUnit 5, AssertJ, Testcontainers 2 (PostgreSQL) |
| Load Testing | k6 (`scripts/loadtest.js`) |
| Build | Maven Wrapper 3.9.11 |

## Architecture

The codebase is organized by feature (`venue`, `event`, `booking`, `user`, `common`) with strict one-way dependencies (`booking -> event -> venue`). Controllers handle HTTP only; transactions and invariants live in services, and API boundaries use Java `record` DTOs instead of JPA entities.

```mermaid
flowchart LR
    Client["Client / k6"] --> API["Spring Boot REST API"]
    subgraph App["com.yomal7.ticketbooking"]
        API --> Booking["booking"]
        Booking --> Event["event"]
        Event --> Venue["venue"]
        Booking --> User["user"]
    end
    Booking -->|"SELECT ... FOR UPDATE (bookings)"| DB[("PostgreSQL 17")]
    Event -->|"Conditional UPDATE (event_seats)"| DB
    Venue --> DB
    User --> DB
```

**State machines:**
- **Event:** `DRAFT -> ON_SALE`
- **Event seat:** `AVAILABLE -> HELD -> BOOKED` (`HELD -> AVAILABLE` on cancel or hold expiry)
- **Booking:** `PENDING -> CONFIRMED` or `CANCELLED`

## How Double Booking Is Prevented

Preventing overselling is enforced in PostgreSQL rather than in application memory:

1. **Atomic conditional `UPDATE` to claim seats (`EventSeatRepository.holdSeats`)**
   Instead of reading seat statuses in Java, checking availability, and saving (which creates a read-modify-write race condition), seat holds happen in a single SQL statement inside `@Transactional`:

   ```sql
   UPDATE event_seats
   SET status = 'HELD', booking_id = :bookingId, hold_expires_at = :expiresAt
   WHERE event_id = :eventId
     AND id IN :eventSeatIds
     AND (status = 'AVAILABLE' OR (status = 'HELD' AND hold_expires_at < now()))
   ```

   PostgreSQL acquires row-level locks on matching rows and updates only seats that are currently `AVAILABLE` or whose 10-minute hold has already expired. If the updated row count does not match the number of requested seats (`held != ids.size()`), the service throws `SeatsUnavailableException`, rolling back the entire transaction and returning `409 Conflict`. A booking is strictly all-or-nothing—it never succeeds with partial seats.

2. **Pessimistic row locking on booking transitions (`BookingRepository.findByIdForUpdate`)**
   Every operation that changes a booking's status (`confirm`, `cancel`) first locks the `bookings` row using `@Lock(LockModeType.PESSIMISTIC_WRITE)` (`SELECT ... FOR UPDATE`) inside `@Transactional`. This serializes concurrent actions against the same booking so state checks and seat updates execute atomically.

## The Concurrency Bug the Tests Caught

Initially, `BookingService.confirm` and `BookingService.cancel` loaded the booking with a normal `findById` (no row lock). Adding multi-threaded integration tests in `BookingConcurrencyIntegrationTest` exposed two real race conditions immediately:

1. **Broken idempotency on double-confirm:** Two simultaneous `POST /api/bookings/{id}/confirm` calls both read status `PENDING`. The first updated the seats to `BOOKED`; the second tried to run `confirmSeats` (`WHERE status = 'HELD'`), updated 0 rows, and returned `409 Conflict` instead of an idempotent `200 OK`.
2. **Inconsistent state when confirm raced cancel:** Running `confirm` and `cancel` concurrently on the same booking could interleave their reads and seat updates, leaving a `CANCELLED` booking pointing to a `BOOKED` seat.

Switching both methods to lock the booking row first via `findByIdForUpdate` (`PESSIMISTIC_WRITE`) resolved both bugs, verified by `concurrentConfirmsAreIdempotent` and 30 rounds of `concurrentConfirmAndCancelLeaveConsistentState`.

## Load Test Results (k6)

Run locally with `k6 run scripts/loadtest.js` (Spring Boot app and PostgreSQL 17 on the same laptop):

- **Scenario:** 1 event with 500 seats, ramping up to 100 virtual users over 45 seconds; each iteration requests 1–4 random seats, then confirms (60%) or cancels (40%) successful holds.
- **Total requests:** 35,351 (~758 req/s)
- **p95 latency:** 14.75 ms
- **Bookings created (`201`):** 560
- **Clean seat conflicts (`409`):** 34,126
- **Server errors (`5xx`):** 0

> **Honest note:** Because 100 virtual users repeatedly pick random seats from a small 500-seat pool, ~96% of requests are expected `409 Conflict` rejections. The ~758 req/s figure reflects contention handling under heavy overlap on a single machine—**not** sustained booking creation throughput.

## API Overview

| Method & Path | Description |
|---|---|
| `POST /api/venues` | Create a venue (`{name, city}`) |
| `GET /api/venues` | List venues |
| `POST /api/venues/{venueId}/seats` | Generate seats (`{section, rows, seatsPerRow}`) |
| `POST /api/events` | Create a `DRAFT` event (`{venueId, name, startsAt, priceCents}`) |
| `GET /api/events` | List events |
| `GET /api/events/{id}` | Get event details |
| `POST /api/events/{id}/publish` | Publish event (`DRAFT -> ON_SALE`) and instantiate `event_seats` |
| `GET /api/events/{id}/seats?status=` | List event seats (expired holds count as `AVAILABLE`) |
| `POST /api/users` | Create a user (`{email}`) *(temporary until JWT auth)* |
| `POST /api/events/{eventId}/bookings` | Hold 1–6 seats (`{eventSeatIds}`, header `X-User-Id`) |
| `GET /api/bookings/{id}` | Get booking (owner only; others get `404`) |
| `POST /api/bookings/{id}/confirm` | Confirm a held booking (idempotent, header `X-User-Id`) |
| `DELETE /api/bookings/{id}` | Cancel a pending booking and release seats (header `X-User-Id`) |
| `GET /actuator/health` | Application health check |

> **Note:** Prices are stored and returned as integer cents (`priceCents`, `totalCents`). The `X-User-Id` header is a temporary dev placeholder; Spring Security with JWT authentication is next on the roadmap.

## Getting Started

### Prerequisites

- **Java 21** (`java -version`)
- **Docker** running locally (used by Spring Boot Docker Compose for dev and Testcontainers for tests)
- **k6** *(optional, only needed to run the load test)*

### 1. Clone the repository

```bash
git clone https://github.com/yomal7/ticketbooking.git
cd ticketbooking
```

### 2. Run the integration & concurrency tests

Testcontainers automatically starts a throwaway PostgreSQL 17 container and runs Flyway migrations—no manual database setup is required:

```bash
./mvnw test
```

Run only the concurrency test suite (50-way seat race, overlapping multi-seat requests, concurrent confirms, confirm-vs-cancel race):

```bash
./mvnw test -Dtest=BookingConcurrencyIntegrationTest
```

### 3. Run the application locally

Spring Boot Docker Compose automatically starts PostgreSQL 17 from `compose.yaml` (exposed on host port `5433`, not `5432`) and applies Flyway migrations:

```bash
./mvnw spring-boot:run
```

Verify the app is up:

```bash
curl http://localhost:8080/actuator/health
```

### 4. Try a quick booking flow

```bash
# 1. Create a venue and generate seats
curl -s -X POST http://localhost:8080/api/venues \
  -H "Content-Type: application/json" \
  -d '{"name":"Main Hall","city":"Colombo"}'

curl -s -X POST http://localhost:8080/api/venues/1/seats \
  -H "Content-Type: application/json" \
  -d '{"section":"A","rows":2,"seatsPerRow":5}'

# 2. Create and publish an event
curl -s -X POST http://localhost:8080/api/events \
  -H "Content-Type: application/json" \
  -d '{"venueId":1,"name":"Live Concert","startsAt":"2027-06-01T19:00:00+05:30","priceCents":5000}'

curl -s -X POST http://localhost:8080/api/events/1/publish

# 3. Check available seat IDs
curl -s "http://localhost:8080/api/events/1/seats?status=AVAILABLE"

# 4. Create a user, hold seats 1 & 2, then confirm the booking
curl -s -X POST http://localhost:8080/api/users \
  -H "Content-Type: application/json" \
  -d '{"email":"alice@example.com"}'

curl -s -X POST http://localhost:8080/api/events/1/bookings \
  -H "Content-Type: application/json" \
  -H "X-User-Id: 1" \
  -d '{"eventSeatIds":[1,2]}'

curl -s -X POST http://localhost:8080/api/bookings/1/confirm \
  -H "X-User-Id: 1"
```

### 5. Run the k6 load test

With the application running via `./mvnw spring-boot:run`:

```bash
k6 run scripts/loadtest.js
```

## Roadmap

- [x] Core booking engine, atomic seat holds, pessimistic row locking, concurrency tests, k6 load test
- [ ] Dockerized deployment on AWS EC2
- [ ] Spring Security + JWT authentication, role-based access (`USER` / `ADMIN`), Swagger UI (OpenAPI 3)
- [ ] Public HTTPS via Caddy
- [ ] RabbitMQ dead-letter queue for automatic hold expiry and `booking.confirmed` events
- [ ] GitHub Actions CI/CD pipeline
