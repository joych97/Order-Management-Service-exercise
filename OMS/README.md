# Order Management System

A production-grade backend API for e-commerce order management built with **Spring Boot 3**, featuring asynchronous order finalization and a two-layer concurrency control strategy.

---

## Table of Contents

- [Service Boundaries & Assumptions](#service-boundaries--assumptions)
- [Overview](#overview)
- [Tech Stack](#tech-stack)
- [Getting Started](#getting-started)
- [Architecture](#architecture)
  - [Microservices Context](#microservices-context)
  - [Package Structure](#package-structure)
  - [System Layers Diagram](#system-layers-diagram)
  - [Database Schema](#database-schema)
  - [Order Lifecycle (State Machine)](#order-lifecycle-state-machine)
  - [Async Order Finalization Flow](#async-order-finalization-flow)
  - [Concurrency Control Deep Dive](#concurrency-control-deep-dive)
- [API Reference](#api-reference)
- [Request & Response Examples](#request--response-examples)
- [Error Handling](#error-handling)
- [Key Design Decisions](#key-design-decisions)
- [Configuration Reference](#configuration-reference)
- [Capacity Planning](#capacity-planning)
- [Scaling Roadmap](#scaling-roadmap)
- [Running Tests](#running-tests)

---

## Service Boundaries & Assumptions

This service is one component in a larger microservices ecosystem. The following boundaries and assumptions define what the Order Service owns and what it deliberately delegates.

### What This Service Owns

- Creating, reading, updating, and soft-deleting **orders**
- **Order item** line data (product name, price, quantity)
- Asynchronous **order finalization** (computing `totalValue`, transitioning `PENDING → CONFIRMED`)

### What This Service Does NOT Own

| Concern | Owning Service | How Order Service interacts |
|---|---|---|
| **Customer identity & profile** | **Account Service** | Passes `customerId` as a plain field on the order — no local copy maintained |
| **Authentication & login** | **Account Service** | Assumes requests arrive pre-authenticated (e.g. via API gateway with JWT) |
| **Inventory availability** | **Inventory Service** | Assumed to have validated stock before the order is submitted; this service does not check inventory |
| **Payment & billing** | **Billing Service** | Assumed to be triggered separately after order `CONFIRMED`; this service does not charge the customer |
| **Email / notification delivery** | **Notification Service** | Assumed to subscribe to order events (e.g. Kafka topic) for sending confirmations |

### Explicit Assumptions

1. **Authentication is handled upstream.** Every inbound request to this service is assumed to have already been authenticated by the Account Service and passed through an API gateway. There is no auth logic in this service.

2. **Customer existence is the caller's responsibility.** This service stores `customerId` as a plain column on orders. It does not validate that the customer exists — that concern belongs to the Account Service and/or the upstream BFF/gateway that routes the request.

3. **Inventory is validated before order submission.** This service assumes the caller has already confirmed item availability with the Inventory Service. The Order Service accepts items as-is — it stores `productName`, `price`, and `quantity` but makes no stock reservations.

4. **Pricing is set by the caller.** Item prices in the order request are trusted as final. Price lookup, promotions, and discounts are resolved upstream by the Catalog/Pricing Service before the order is submitted here.

5. **Billing is triggered downstream.** This service finalizes the order total and marks it `CONFIRMED`. It does not initiate payment. The Billing Service is expected to subscribe to order confirmation events (or poll via `GET /api/v1/orders/{id}`) and handle the charge independently.

6. **This is a write-optimized, eventually-consistent system.** The `POST /orders` endpoint returns `202 Accepted` immediately. Callers polling for `CONFIRMED` status should expect a short delay (typically milliseconds to low seconds) before the background worker finalizes the order.

---

## Overview

The Order Management Service handles the full lifecycle of customer orders within the e-commerce platform. Its core design principle is **responsiveness under load**: creating an order never blocks on heavy computation. The service validates the request, persists the order as `PENDING`, and immediately returns `202 Accepted` while a dedicated background worker finalizes the order asynchronously.

**Key capabilities:**

| Capability | Implementation |
|---|---|
| Order creation (non-blocking) | `202 Accepted` + async finalization worker |
| Order status management | Business-rule-validated state machine |
| Concurrent order safety | Pessimistic lock (finalizer) + Optimistic lock (writes) |
| Audit trail | Soft deletes — orders are never hard-deleted |
| Total value retrieval | Endpoint returns calculated total once order is `CONFIRMED` |
| UTC timestamps | All timestamps stored and serialized as `Instant` (ISO-8601 UTC) |

---

## Tech Stack

| Layer | Technology |
|---|---|
| Framework | Spring Boot 3.2.5 |
| Language | Java 17 |
| Persistence | Spring Data JPA / Hibernate |
| Database | H2 (in-memory, dev) — swappable with PostgreSQL |
| Async processing | Spring `@Async` + `ThreadPoolTaskExecutor` |
| Validation | Jakarta Bean Validation 3 |
| Boilerplate reduction | Lombok |
| Build tool | Maven |
| Testing | JUnit 5 + Spring Boot Test |

---

## Getting Started

### Prerequisites

- Java 17+
- Maven 3.8+

### Run the application

```bash
export JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home
mvn spring-boot:run
```

The server starts on **http://localhost:8080**.

### H2 Console (dev database browser)

Navigate to **http://localhost:8080/h2-console** with:

| Field | Value |
|---|---|
| JDBC URL | `jdbc:h2:mem:orderdb` |
| Username | `sa` |
| Password | *(empty)* |

### Run tests

```bash
mvn test
```

---

## Architecture

### Microservices Context

```
                  ┌──────────────────────────────────────────────────────┐
                  │                    API Gateway                       │
                  │  (auth validation, routing, rate limiting)           │
                  └───────┬───────────────────────────────┬──────────────┘
                          │                               │
              ┌───────────▼──────────┐       ┌───────────▼──────────┐
              │    Account Service   │       │   Other Services      │
              │                      │       │  (Catalog, Cart, etc.)│
              │  • Customer CRUD     │       └──────────────────────┘
              │  • Authentication    │
              │  • JWT issuance      │
              └──────────────────────┘
                  (customerId passed
                   in order requests
                   by upstream caller)
                          
              ┌───────────────────────┐       ┌──────────────────────┐
              │   ORDER SERVICE       │       │  Inventory Service   │
              │   (this repo)         │◄──────│  (stock validated    │
              │                       │       │   before order POST) │
              │  owns: orders,        │       └──────────────────────┘
              │        order_items    │
              │                       │       ┌──────────────────────┐
              │                       │──────►│  Billing Service     │
              │                       │       │  (triggered after    │
              └───────────────────────┘       │   CONFIRMED event)   │
                                              └──────────────────────┘
                                              ┌──────────────────────┐
                                              │  Notification Service│
                                              │  (subscribes to order│
                                              │   confirmation events)│
                                              └──────────────────────┘
```

---

### Package Structure

```
src/main/java/com/ordermanagement/
│
├── OrderManagementApplication.java           # Entry point, @EnableAsync
│
├── config/
│   └── AsyncConfig.java                      # ThreadPoolTaskExecutor for background workers
│
├── entity/                                   # JPA domain model
│   ├── Order.java                            # @Version (optimistic lock) + soft-delete column
│   ├── OrderItem.java
│   └── OrderStatus.java                      # PENDING → CONFIRMED → SHIPPED → DELIVERED/CANCELLED
│
├── repository/
│   ├── OrderRepository.java                  # Pessimistic lock query + bulk status UPDATE
│   └── OrderItemRepository.java
│
├── dto/
│   ├── CreateOrderRequest.java
│   ├── OrderItemRequest.java
│   ├── UpdateOrderStatusRequest.java
│   ├── OrderItemResponse.java
│   ├── OrderResponse.java
│   ├── OrderTotalResponse.java
│   └── ApiResponse.java                      # Generic envelope: { success, message, data, timestamp }
│
├── service/
│   ├── OrderService.java                     # Order orchestration + triggers async worker
│   └── OrderFinalizationService.java         # @Async worker: calculates total, PENDING → CONFIRMED
│
├── controller/
│   └── OrderController.java                  # /api/v1/orders — public-facing
│
└── exception/
    ├── GlobalExceptionHandler.java           # @RestControllerAdvice — maps exceptions to HTTP codes
    ├── ResourceNotFoundException.java        # → 404
    ├── DuplicateResourceException.java       # → 409
    └── OrderStateException.java              # → 409 (invalid state transition)
```

---

### System Layers Diagram

```
┌─────────────────────────────────────────────────────────────────┐
│                  External Clients (via API Gateway)             │
└───────────────────────────────┬─────────────────────────────────┘
                                │ REST (JSON)
                                ▼
┌─────────────────────────────────────────────────────────────────┐
│                       Controller Layer                          │
│                                                                 │
│   OrderController                                               │
│   /api/v1/orders                                                │
│   /api/v1/customers/{id}/orders                                 │
└───────────────────────────────┬─────────────────────────────────┘
                                │
                                ▼
┌─────────────────────────────────────────────────────────────────┐
│                       Service Layer                             │
│                                                                 │
│   OrderService                                                  │
│   │                                                             │
│   │ fire-and-forget                                             │
│   ▼                                                             │
│   OrderFinalizationService  (@Async)                            │
│   [order-finalizer-N thread]                                    │
└───────────────────────────────┬─────────────────────────────────┘
                                │ Spring Data JPA
                                ▼
┌─────────────────────────────────────────────────────────────────┐
│                     Repository Layer                            │
│                                                                 │
│   OrderRepository                                               │
│   • findByIdWithPessimisticLock()                               │
│   • updateStatus() [bulk JPQL UPDATE]                           │
└───────────────────────────────┬─────────────────────────────────┘
                                │ JDBC / Hibernate
                                ▼
┌─────────────────────────────────────────────────────────────────┐
│              H2 In-Memory Database  (dev)                       │
│                                                                 │
│                  orders          order_items                    │
└─────────────────────────────────────────────────────────────────┘
```

---

### Database Schema

```
┌──────────────────────────────────────────────────────┐
│                        orders                        │
├──────────────────────────────────────────────────────┤
│ id           BIGINT     PK                           │
│ customer_id  BIGINT     NOT NULL  (no FK constraint) │ ← ID from Account Service,
│ order_date   TIMESTAMP WITH TIME ZONE                │   stored as-is
│ status       VARCHAR(20)  (enum stored as string)    │
│ total_value  DECIMAL(12,2)  null until CONFIRMED     │
│ version      BIGINT     NOT NULL  ◄── optimistic lock│
│ deleted_at   TIMESTAMP WITH TIME ZONE  NULL  ◄── soft-delete
│ created_at   TIMESTAMP WITH TIME ZONE                │
│ updated_at   TIMESTAMP WITH TIME ZONE                │
└──────────────────────────┬───────────────────────────┘
                           │ 1-to-many
                           ▼
               ┌───────────────────────────────┐
               │          order_items          │
               ├───────────────────────────────┤
               │ id           BIGINT  PK       │
               │ order_id     BIGINT  FK       │
               │ product_name VARCHAR(200)     │
               │ price        DECIMAL(10,2)    │
               │ quantity     INT              │
               └───────────────────────────────┘

Indexes
───────
orders     : idx_order_customer    (customer_id)
             idx_order_status      (status)
             idx_order_deleted_at  (deleted_at)
order_items: idx_order_item_order  (order_id)
```

---

### Order Lifecycle (State Machine)

```
              ┌──────────────────────────────────────────┐
              │           POST /api/v1/orders            │
              └──────────────────┬───────────────────────┘
                                 │ save (sync)
                                 ▼
                           ┌─────────┐
                           │ PENDING │ ◄── totalValue = null
                           └────┬────┘
                                │ background worker
                                │ (OrderFinalizationService)
                                ▼
                          ┌───────────┐
                          │ CONFIRMED │ ◄── totalValue calculated & stored
                          └─────┬─────┘       Billing Service triggers here
                                │ PATCH /orders/{id}/status
                                ▼
                           ┌─────────┐
                           │ SHIPPED │
                           └─────┬───┘
                                 │
                       ┌─────────┴──────────┐
                       ▼                    ▼
                 ┌───────────┐        ┌───────────┐
                 │ DELIVERED │        │ CANCELLED │
                 └───────────┘        └───────────┘
                      │                    │
                 (terminal)           (terminal)

Business rules enforced (OrderService.validateStatusTransition):
  ✗  PENDING  → SHIPPED      (must be CONFIRMED first)
  ✗  DELIVERED → anything    (terminal state)
  ✗  CANCELLED → anything    (terminal state)
  ✗  X → X                   (no-op rejected with 409)
```

---

### Async Order Finalization Flow

```
HTTP Thread                           order-finalizer-N Thread
──────────────────────────────────    ────────────────────────────────────────────
POST /api/v1/orders
  │
  ├─ validate request (Bean Validation)
  ├─ save Order{status=PENDING}  ──► DB commit
  │
  ├─ orderFinalizationService
  │    .finalizeOrder(orderId)  ──────────────────────────────►  @Async dispatched
  │                                                               to thread pool
  ├─ return 202 Accepted  ──────►  Client (immediate)
                                                                 ┌────────────────┐
                                                                 │BEGIN TRANSACTION│
                                                                 │                │
                                                                 │SELECT ... FOR  │
                                                                 │UPDATE (row lock)│
                                                                 │                │
                                                                 │if status ≠     │
                                                                 │PENDING → SKIP  │
                                                                 │                │
                                                                 │Σ(price × qty)  │
                                                                 │→ totalValue    │
                                                                 │                │
                                                                 │status =        │
                                                                 │CONFIRMED       │
                                                                 │                │
                                                                 │COMMIT + release│
                                                                 │row lock        │
                                                                 └────────────────┘
```

---

### Concurrency Control Deep Dive

Two layers work together to prevent data corruption when multiple requests or worker threads touch the same order simultaneously.

#### Layer 1 — Pessimistic Write Lock (Finalizer)

```
Thread A (finalizer)              Thread B (another finalizer / retry)
────────────────────              ─────────────────────────────────────
SELECT ... FOR UPDATE             SELECT ... FOR UPDATE
  ← acquires row lock               ← BLOCKS (waits for Thread A)

  reads status = PENDING

  writes CONFIRMED, totalValue=X
  COMMIT  ← releases lock         ← unblocked

                                  reads status = CONFIRMED
                                  ← status ≠ PENDING → SKIP (no double-write)
```

#### Layer 2 — Optimistic Lock (`@Version`)

```
Thread A (status update)          Thread B (concurrent status update)
────────────────────              ─────────────────────────────────────
SELECT order WHERE id=5           SELECT order WHERE id=5
  version = 3                       version = 3

UPDATE orders SET                 UPDATE orders SET
  status='SHIPPED', version=4       status='CANCELLED', version=4
  WHERE id=5 AND version=3          WHERE id=5 AND version=3
← 1 row updated ✓               ← 0 rows updated
                                  → ObjectOptimisticLockingFailureException
                                  → GlobalExceptionHandler → 409 Conflict
                                    "Please fetch latest version and retry"
```

#### Scenario Coverage

| Scenario | Defense |
|---|---|
| Two finalizer threads for same order | Pessimistic lock — second thread blocks, then skips |
| Manual status update races with finalizer | Optimistic lock — loser gets 409, can retry |
| Same order updated by two API calls simultaneously | Optimistic lock — loser gets 409, can retry |
| Finalizer crashes mid-flight | `findByStatus(PENDING)` recovery query available for a scheduler |

---

## API Reference

All responses are wrapped in the standard envelope:

```json
{
  "success": true,
  "message": "...",
  "data": { ... },
  "timestamp": "2026-04-07T10:30:00Z"
}
```

Timestamps are always **UTC ISO-8601** (e.g. `2026-04-07T10:30:00Z`). When supplying `orderDate` in a request, send UTC ISO-8601 as well.

### Order Endpoints

| Method | Endpoint | Description | Success Code |
|---|---|---|---|
| `POST` | `/api/v1/orders` | Create order (async finalization) | `202 Accepted` |
| `GET` | `/api/v1/customers/{customerId}/orders` | All orders for a customer | `200 OK` |
| `GET` | `/api/v1/orders/{orderId}` | Get a single order | `200 OK` |
| `PATCH` | `/api/v1/orders/{orderId}/status` | Manually update order status | `200 OK` |
| `DELETE` | `/api/v1/orders/{orderId}` | Soft-delete an order | `200 OK` |
| `GET` | `/api/v1/orders/{orderId}/total` | Get confirmed order total | `200 OK` |

---

## Request & Response Examples

### Create an Order

Inventory and pricing are assumed to have been validated by the caller before this request is made.

**Request**
```http
POST /api/v1/orders
Content-Type: application/json

{
  "customerId": 42,
  "orderDate": "2026-04-07T10:05:00Z",
  "items": [
    { "productName": "Laptop Pro 15", "price": 1299.99, "quantity": 1 },
    { "productName": "Wireless Mouse", "price": 49.99,  "quantity": 2 }
  ]
}
```

**Response** `202 Accepted`
```json
{
  "success": true,
  "message": "Order received and queued for processing. Current status: PENDING",
  "data": {
    "id": 1,
    "customerId": 42,
    "orderDate": "2026-04-07T10:05:00Z",
    "status": "PENDING",
    "totalValue": null,
    "version": 0,
    "items": [
      { "id": 1, "productName": "Laptop Pro 15", "price": 1299.99, "quantity": 1, "lineTotal": 1299.99 },
      { "id": 2, "productName": "Wireless Mouse",  "price": 49.99,  "quantity": 2, "lineTotal": 99.98  }
    ],
    "createdAt": "2026-04-07T10:05:00.123Z",
    "updatedAt": "2026-04-07T10:05:00.123Z"
  },
  "timestamp": "2026-04-07T10:05:00.124Z"
}
```

*A few milliseconds later the background worker confirms the order:*

**GET** `/api/v1/orders/1` → `200 OK`
```json
{
  "success": true,
  "data": {
    "id": 1,
    "status": "CONFIRMED",
    "totalValue": 1399.97,
    "version": 1
  }
}
```

---

### Update Order Status

```http
PATCH /api/v1/orders/1/status
Content-Type: application/json

{ "status": "SHIPPED" }
```

**Response** `200 OK`
```json
{
  "success": true,
  "message": "Order status updated successfully",
  "data": { "id": 1, "status": "SHIPPED", "version": 2 }
}
```

---

### Get Order Total

```http
GET /api/v1/orders/1/total
```

**Response — order confirmed:**
```json
{
  "success": true,
  "data": { "orderId": 1, "status": "CONFIRMED", "totalValue": 1399.97 }
}
```

**Response — order still processing:**
```json
{
  "success": true,
  "data": {
    "orderId": 1,
    "status": "PENDING",
    "totalValue": null,
    "message": "Order is still being processed. Please try again shortly."
  }
}
```

---

## Error Handling

```json
{
  "success": false,
  "message": "Descriptive error message",
  "timestamp": "2026-04-07T10:00:00Z"
}
```

| Exception | HTTP Status | Scenario |
|---|---|---|
| `ResourceNotFoundException` | `404 Not Found` | Order ID doesn't exist |
| `OrderStateException` | `409 Conflict` | Invalid status transition |
| `OptimisticLockException` | `409 Conflict` | Concurrent write conflict — client should retry |
| `MethodArgumentNotValidException` | `400 Bad Request` | Bean Validation failure (returns field-level map) |
| `Exception` (catch-all) | `500 Internal Server Error` | Unexpected errors |

**Validation error shape** (400):
```json
{
  "success": false,
  "message": "Validation failed",
  "data": {
    "items": "Order must contain at least one item",
    "customerId": "Customer ID is required"
  }
}
```

---

## Key Design Decisions

### 1. No customer table in the Order Service

**Decision:** The Order Service stores only `customerId` as a plain column on the `orders` table. There is no local customer projection, no customer repository, and no sync endpoint.

**Why:** Customer identity is a separate bounded context owned entirely by the Account Service. A local projection adds operational complexity (sync reliability, stale data risk, extra endpoints to secure) without meaningful benefit for a service whose only concern is managing orders. `customerId` on the order is sufficient for all order operations; the Account Service is queried directly when customer details are needed for display.

**Alternative considered:** Maintaining a local customer projection for FK integrity and response enrichment. Rejected because it creates a two-way coupling between services, requires the Account Service to actively push data here, and risks silent data drift.

---

### 2. Two-phase order creation (202 Accepted)

**Decision:** `POST /orders` returns `202 Accepted` immediately after persisting `PENDING`, then triggers a background worker via `@Async`.

**Why:** In a complete system, finalization would involve calling the Inventory Service (reserve stock) and emitting an event for the Billing Service. Blocking the HTTP thread on all of that degrades throughput. Decoupling persistence from finalization keeps `p99` latency low regardless of downstream complexity.

**Alternative considered:** Synchronous calculation in the same transaction. Rejected because it does not extend to the real-world async steps (billing, inventory) that finalization must eventually involve.

---

### 3. Two-layer concurrency control (Pessimistic + Optimistic)

**Decision:** Pessimistic locking (`SELECT … FOR UPDATE`) inside the async finalizer AND optimistic locking (`@Version`) on every write path.

**Why:** The pessimistic lock is the primary guard in the finalizer — it prevents two threads from each computing and writing the total independently. The `@Version` column is the fallback for races between manual API calls and the finalizer. Each mechanism covers the other's blind spot.

**Alternative considered:** Optimistic locking alone — rejected because the finalizer would frequently fail under burst load and requires a complex retry mechanism. Pessimistic locking alone — rejected because holding row locks during external I/O (future billing/inventory calls) would starve other transactions.

---

### 4. Soft deletes via `deleted_at` + `@SQLRestriction`

**Decision:** Orders are never hard-deleted. A `DELETE` request sets `deleted_at = NOW()`. Hibernate's `@SQLRestriction("deleted_at IS NULL")` filters these rows transparently.

**Why:** Order records are audit evidence. Hard-deleting an order breaks accounting, dispute resolution, and any analytics pipeline that references it. Soft-delete preserves the record while making it invisible to normal queries without complicating every repository method.

---

### 5. Status stored as `VARCHAR` (not ordinal)

**Decision:** `@Enumerated(EnumType.STRING)` — stores `"PENDING"`, `"CONFIRMED"`, etc.

**Why:** Storing enums as ordinals (`0`, `1`, `2`) means reordering the Java enum silently corrupts all existing data. String storage is self-documenting in the database and immune to refactoring.

---

### 6. Bulk JPQL `UPDATE` for manual status changes

**Decision:** `OrderRepository.updateStatus()` uses a `@Modifying @Query` rather than loading the entity.

**Why:** A read-modify-write cycle for a simple status flip loads the full entity graph including lazy collections. The bulk UPDATE skips the read entirely and manually bumps the `version` column to stay coherent with the optimistic locking scheme.

---

### 7. Dedicated `ThreadPoolTaskExecutor` for finalization

**Decision:** A named executor (`orderFinalizationExecutor`) with explicit pool sizing rather than Spring's default `SimpleAsyncTaskExecutor`.

**Why:** `SimpleAsyncTaskExecutor` creates an unbounded thread per task — catastrophic under burst traffic. A bounded pool (core=4, max=8, queue=100) provides backpressure. `setWaitForTasksToCompleteOnShutdown(true)` ensures in-flight finalizations complete before the JVM exits, preventing orders from being stuck in `PENDING` after a restart.

---

### 8. DTOs at every API boundary

**Decision:** Entities are never returned directly from controllers. All responses use dedicated `*Response` DTOs.

**Why:** Exposing entities directly leaks schema details, triggers accidental lazy-load exceptions, and makes the API contract fragile. DTOs decouple the API shape from the persistence model.

---

### 9. `Instant` for all timestamps

**Decision:** All timestamp fields (`orderDate`, `createdAt`, `updatedAt`, `deletedAt`) and the API response envelope `timestamp` use `java.time.Instant` rather than `LocalDateTime`.

**Why:** `LocalDateTime` carries no timezone information. It silently relies on the JVM's default timezone, which means timestamps shift if the service is redeployed in a different region, run in a differently-configured container, or compared against timestamps from another service. `Instant` is an unambiguous point on the universal timeline — always UTC, always comparable, immune to JVM or OS timezone configuration.

`spring.jackson.serialization.write-dates-as-timestamps=false` is set so Jackson serializes `Instant` as a readable ISO-8601 string (`2026-04-07T10:30:00Z`) rather than a raw epoch number.

**Alternative considered:** `ZonedDateTime` — carries timezone information but adds complexity when the service has no per-user timezone context. `Instant` is simpler and sufficient; conversion to a display timezone is a presentation concern handled upstream.

---

## Configuration Reference

| Property | Default | Description |
|---|---|---|
| `server.port` | `8080` | HTTP server port |
| `spring.datasource.url` | H2 in-memory | Replace with PostgreSQL URL for production |
| `spring.jpa.hibernate.ddl-auto` | `create-drop` | Change to `validate` in production |
| `spring.jpa.show-sql` | `true` | Set to `false` in production |
| `spring.h2.console.enabled` | `true` | Disable in production |
| `spring.jackson.serialization.write-dates-as-timestamps` | `false` | Serializes `Instant` as ISO-8601 string |
| `order.finalization.async.core-pool-size` | `4` | Baseline threads always kept alive |
| `order.finalization.async.max-pool-size` | `8` | Maximum threads under burst |
| `order.finalization.async.queue-capacity` | `100` | Tasks queued before rejecting |

### Switching to PostgreSQL

```properties
spring.datasource.url=jdbc:postgresql://localhost:5432/orderdb
spring.datasource.username=your_user
spring.datasource.password=your_password
spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect
spring.jpa.hibernate.ddl-auto=validate
spring.h2.console.enabled=false
```

Add to `pom.xml`:

```xml
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>postgresql</artifactId>
    <scope>runtime</scope>
</dependency>
```

---

## Capacity Planning

### Binding Constraints in the Current Design

Before looking at AWS instance sizing, it helps to understand what actually limits throughput. There are three internal ceilings, and they interact.

**1. HikariCP connection pool (default: 10 per pod)**

Every `POST /orders` holds a DB connection for the duration of the synchronous INSERT (~10–20 ms on RDS in the same VPC). Ten connections at 15 ms average each yield ~667 writes/second theoretical per pod. Real-world with contention: **~200–300 writes/second per pod**.

**2. Async finalizer thread pool (max=8 threads, queue=100 per pod)**

Each finalization takes ~20–40 ms (SELECT FOR UPDATE + compute + UPDATE). Eight threads at 30 ms average yield ~267 finalizations/second theoretical. With DB row locking contention across pods: **~50–100 finalizations/second per pod**. The queue absorbs 100 more tasks before `TaskRejectedException` fires.

**3. RDS write throughput**

This is the shared ceiling. A `db.r5.large` (2 vCPU, 16 GB) handles roughly **~2,000–3,000 writes/second** at low latency. All pods compete for this budget. As pod count grows, per-pod share shrinks.

---

### Recommended AWS Instance Sizing (3–4 Pods)

#### Application Pods (ECS Fargate or EC2 + EKS)

`c5.large` (2 vCPU, 4 GB) is the right starting shape. Order finalization is compute-bound, not memory-bound. The JVM needs ~1–1.5 GB heap (`-Xms512m -Xmx2g`), leaving headroom on 4 GB. Compute-optimized (`c5`) beats general-purpose (`t3`/`m5`) here because CPU credit exhaustion on burstable instances creates unpredictable latency spikes under sustained load.

| Traffic level | Recommended shape | Pods | Sustained aggregate orders/min |
|---|---|---|---|
| Low–moderate (< 5K orders/day) | `c5.large` | 2–3 | ~500–1,500 |
| Moderate (5K–50K orders/day) | `c5.large` | 3–4 | ~1,500–3,000 |
| High (50K–200K orders/day) | `c5.xlarge` | 3–4 | ~4,000–8,000 |
| Very high (200K+ orders/day) | `c5.2xlarge` | 4–6 | → add SQS (see below) |

Sustained aggregate is the safer figure to plan against. Burst capacity is typically 2–3× for short windows before the finalizer queue fills.

JVM flags to set in your container:
```
-Xms512m -Xmx2g -XX:+UseG1GC -XX:MaxGCPauseMillis=200
```

#### Database (RDS PostgreSQL, Multi-AZ)

The DB is the shared bottleneck. Size it to handle the aggregate write rate across all pods plus the finalizer SELECT FOR UPDATE queries.

| Traffic level | RDS shape | Max sustained writes/sec | Notes |
|---|---|---|---|
| < 1,500 orders/min | `db.t3.medium` (2 vCPU, 4 GB) | ~500 | Burstable; fine for dev/staging |
| 1,500–5,000 orders/min | `db.r5.large` (2 vCPU, 16 GB) | ~2,000 | Memory-optimized; preferred for prod |
| 5,000–15,000 orders/min | `db.r5.xlarge` (4 vCPU, 32 GB) | ~5,000 | Add read replica for GET queries |
| > 15,000 orders/min | `db.r5.2xlarge` or Aurora | ~10,000+ | Consider connection pooling via PgBouncer |

Enable a **read replica** on `db.r5.large` or above and route all `GET /orders` and `GET /customers/{id}/orders` queries to it. This roughly doubles the read headroom without changing the write tier.

#### Connection Pool Tuning (Per Pod)

HikariCP's default of 10 connections is too conservative for production. The right formula is roughly:

```
pool_size = (2 × vCPU) + effective_spindle_count
```

For `c5.large` (2 vCPU) against an SSD-backed RDS:

```properties
spring.datasource.hikari.maximum-pool-size=20
spring.datasource.hikari.minimum-idle=10
spring.datasource.hikari.connection-timeout=3000
spring.datasource.hikari.idle-timeout=600000
```

With 4 pods at 20 connections each, the DB sees 80 simultaneous connections — well within `db.r5.large`'s default `max_connections` of ~400.

---

### When to Introduce a Queue for Order Acceptance

The current design accepts orders synchronously: HTTP thread → DB INSERT → return 202 → finalizer fires async. This works until the DB INSERT starts adding measurable latency to the acceptance path, or until the finalizer queue backs up faster than it drains.

**Watch these signals:**

| Signal | Threshold to act | What it means |
|---|---|---|
| `POST /orders` p99 latency | > 500 ms | DB connection pool contention; callers are waiting for a connection |
| HikariCP `pool.Wait` metric | > 50 ms average | Pool exhausted; requests queueing to get a connection |
| Finalizer queue depth | Consistently > 80 (out of 100 capacity) | Processing lagging behind acceptance; rejection imminent |
| `TaskRejectedException` in logs | Any | Finalizer queue full; orders stuck in PENDING |
| Sustained order rate | > ~150 orders/second across all pods | Approaching the aggregate DB write ceiling on `db.r5.large` |

**What to add:** Replace the synchronous DB INSERT with a publish to **Amazon SQS** (or SNS → SQS). The HTTP thread writes the order to a queue and returns 202 immediately. A separate consumer pod (or Lambda) reads from the queue and performs the INSERT + finalization. This decouples acceptance throughput from DB throughput entirely.

```
Current:  HTTP → INSERT → 202 → @Async finalizer
With SQS: HTTP → SQS publish → 202
                      └─ Consumer pod → INSERT → finalize
```

Practical impact:
- `POST /orders` drops from ~15 ms to ~3–5 ms (SQS publish latency)
- Acceptance throughput scales independently of the DB
- SQS provides guaranteed delivery — orders are never dropped during a DB outage or deployment
- Consumer pods can be scaled separately from API pods based on queue depth (target tracking auto-scaling on `ApproximateNumberOfMessagesVisible`)

At the order volumes in the table above (< 200K orders/day), the synchronous design is perfectly adequate. Add SQS when you are **consistently** sustaining > 150 orders/second, or when you need **guaranteed delivery** semantics regardless of load (e.g. for a business where losing an order has financial or legal consequences).

---

## Scaling Roadmap

### Phase 1 — Current Design (up to ~50K orders/day)

3–4 `c5.large` pods, `db.r5.large` Multi-AZ, read replica for GET queries. No architectural changes needed. Tune HikariCP and finalizer pool per the values above.

---

### Phase 2 — Add SQS (50K–500K orders/day)

Decouple acceptance from persistence as described above. Split into an **API tier** (thin HTTP → SQS publishers) and a **consumer tier** (SQS readers → DB writers + finalizers). Consumer tier auto-scales on queue depth.

Infrastructure additions: SQS standard queue, IAM role for publish/consume, CloudWatch alarm on `ApproximateAgeOfOldestMessage`.

---

### Phase 3 — Partition the Orders Table (~100M+ rows, or 3–4 years at 50K orders/day)

A single PostgreSQL `orders` table without partitioning starts showing write amplification and autovacuum pressure around **50–100M rows**. Full table scans (reports, analytics) become slow. Index bloat grows faster than expected.

**Action:** Add PostgreSQL declarative **range partitioning on `created_at`**, monthly or quarterly buckets.

```sql
CREATE TABLE orders (...)
    PARTITION BY RANGE (created_at);

CREATE TABLE orders_2026_q1
    PARTITION OF orders
    FOR VALUES FROM ('2026-01-01') TO ('2026-04-01');
```

Benefits without changing the application:
- Partition pruning makes date-range queries dramatically faster
- Old partitions can be detached and archived (or moved to cheaper storage) without a full-table operation
- Autovacuum operates per partition, keeping write amplification low

Do this **before** you hit 50M rows. Retroactively partitioning a 100M-row table while it is under production traffic is a painful, multi-hour operation.

**Inflection points:**

| Orders/day | Rows/year | Years to 50M rows | Action |
|---|---|---|---|
| 5,000 | 1.8M | ~28 years | Partitioning optional |
| 50,000 | 18M | ~2.8 years | Partition before year 2 |
| 200,000 | 73M | ~8 months | Partition at launch |
| 500,000+ | 180M+ | < 4 months | Partition + read replicas at launch |

---

### Phase 4 — True Horizontal Sharding (500M+ rows, or > 5,000 writes/second)

Partitioning keeps the data on one PostgreSQL instance. When the **write throughput** of that single instance becomes the ceiling — roughly > 5,000 writes/second sustained, or a single partition reaching 100M+ rows — it is time to shard.

**When does this happen in practice?**

5,000 writes/second = 300,000 orders/minute = **~430M orders/day**. For most e-commerce businesses this is Amazon-scale. At the more realistic high end (500K orders/day), you hit the single-instance write ceiling in roughly 12–18 months if you are not partitioning, or may never hit it if partitioning is in place.

The more common trigger is **table size + analytics queries**, not raw write throughput. A 500M-row table with complex reporting queries will feel it before the DB CPU does.

**Sharding strategies to evaluate at that point:**

| Strategy | Shard key | Best for | Downside |
|---|---|---|---|
| Hash on `customer_id % N` | `customer_id` | Customer-centric queries (`GET /customers/{id}/orders`) are local to one shard | Cross-customer queries (e.g. global dashboards) require scatter-gather |
| Range on `created_at` | `created_at` | Archival; old shards become read-only cold storage | Hot shard problem — all new writes go to the current time bucket |
| Composite (time bucket + hash) | Both | Balanced write distribution + efficient range queries | Most complex to implement and operate |

**Before building custom sharding logic**, evaluate:
- **Amazon Aurora PostgreSQL** — horizontal read scaling via up to 15 read replicas; write scaling via Aurora Serverless v2 which auto-scales the write instance
- **Citus (PostgreSQL extension)** — adds transparent hash sharding with minimal application changes; available as Azure Cosmos DB for PostgreSQL or self-hosted
- **Vitess** — battle-tested at YouTube/Slack scale; higher operational overhead but full MySQL-compatible sharding

**Recommended path:** PostgreSQL partitioning (Phase 3) → Aurora with read replicas → Citus if you genuinely need distributed writes. Most services never need Phase 4.

---

```bash
mvn test
```

The test suite (`OrderManagementApplicationTest`) covers:

| Test | What it verifies |
|---|---|
| `contextLoads` | Spring context starts without errors |
| `createOrderShouldStartPendingThenConfirm` | Order begins as `PENDING`; background worker moves it to `CONFIRMED` with the correct `totalValue` |
| `concurrentOrderCreationShouldNotCorruptData` | 10 threads create 10 orders simultaneously; all are independently confirmed with correct totals and no data corruption |

All three tests pass on a clean build (`Tests run: 3, Failures: 0, Errors: 0`).
