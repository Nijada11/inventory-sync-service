# inventory-sync-service

[![CI](https://github.com/Nijada11/inventory-sync-service/actions/workflows/ci.yml/badge.svg)](https://github.com/Nijada11/inventory-sync-service/actions/workflows/ci.yml)

Keeps stock correct between an online shop and an external warehouse partner, a **3PL** (third-party logistics provider).
Customers reserve stock in the shop. The 3PL ships the orders and reports its stock levels back by webhook.
The partner is unreliable on purpose: it sends duplicates, delivers events out of order, loses some and sometimes goes down.
The service keeps the numbers right anyway, and when it can't, it notices and raises an alert.

**Kotlin · Spring Boot 4 · PostgreSQL · Flyway · Testcontainers · Docker Compose · Prometheus · Grafana · GitHub Actions**

![Grafana dashboard during a simulated 3PL outage](docs/grafana-dashboard.png)
<sub>The dashboard during a simulated 3PL outage: deliveries are retried, the failed-events alert fires,
reconciliation finds a difference.</sub>

## Architecture

```mermaid
flowchart LR
    customer([Customer / shop frontend])

    subgraph inventory["inventory-service (Spring Boot)"]
        api["REST API<br/>/stock, /reservations"]
        webhook["Webhook endpoint<br/>/webhooks/3pl/stock"]
        dispatcher["Outbox dispatcher<br/>(every 1 s)"]
        recon["Reconciliation job<br/>(nightly 02:00 UTC)"]
    end

    db[("PostgreSQL<br/>stock · reservations<br/>outbox_messages · processed_events<br/>dead_letters · reconciliation_runs")]

    subgraph partner["fake-3pl (simulated partner)"]
        orders["Order API"]
        sender["Webhook sender<br/>duplicates · delays · losses · outages"]
    end

    prom["Prometheus<br/>+ alert rules"]
    grafana["Grafana dashboard"]

    customer -->|reserve / cancel| api
    api -->|"reservation + outbox row<br/>(one transaction)"| db
    dispatcher -->|poll due messages| db
    dispatcher -->|"POST /orders (retries, backoff)"| orders
    sender -->|stock snapshots| webhook
    webhook -->|"dedupe + ordering check"| db
    recon -->|GET /stock| orders
    recon -->|compare, store report| db
    prom -->|"scrape /actuator/prometheus"| inventory
    grafana --> prom
```

### Life of a reservation in the 3PL warehouse

```mermaid
sequenceDiagram
    autonumber
    participant C as Customer
    participant S as inventory-service
    participant DB as PostgreSQL
    participant P as 3PL

    C->>S: POST /reservations
    S->>DB: BEGIN: stock -1 (version check), insert reservation, insert outbox row, COMMIT
    S-->>C: 201 Created
    loop every second
        S->>DB: lock next due outbox row (FOR UPDATE SKIP LOCKED)
        S->>P: POST /orders (Idempotency-Key)
        alt 3PL answers 2xx
            S->>DB: delete outbox row
        else 5xx / timeout
            S->>DB: attempts+1, next try after 2s, 4s, 8s ... (max 10 tries, then dead_letters)
        end
    end
    P->>S: POST /webhooks/3pl/stock {eventId, quantity, occurredAt}
    S->>DB: insert eventId (dedupe), apply if newer than last snapshot
```

## Run it

Requirements: Docker. Java is not needed on the host: the images are built inside Docker.

```bash
docker compose up --build
```

| What                | Where                                                           |
|---------------------|-----------------------------------------------------------------|
| Inventory API       | http://localhost:8080                                           |
| Fake 3PL            | http://localhost:8081                                           |
| Grafana dashboard   | http://localhost:3000 (anonymous view; `admin`/`admin` to edit) |
| Prometheus + alerts | http://localhost:9090/alerts                                    |

Then try it:

```bash
curl localhost:8080/stock/SNEAKER-42
curl -X POST localhost:8080/reservations -H 'Content-Type: application/json' \
     -d '{"sku":"SNEAKER-42","warehouseCode":"3PL-01","quantity":1}'

docker compose logs -f fake-3pl              # watch the partner misbehave
./scripts/trigger-failed-events-alert.sh     # take the 3PL down and make the alert fire
curl -X POST localhost:8080/admin/reconciliations   # run the reconciliation now
```

More requests, ready to click in VS Code or IntelliJ: [requests.http](requests.http).

## API

| Method | Path                              | Description                                            |
|--------|-----------------------------------|--------------------------------------------------------|
| GET    | `/stock/{sku}`                    | Stock per warehouse plus total                         |
| POST   | `/reservations`                   | Reserve stock for an order (`409` if not enough)       |
| GET    | `/reservations/{id}`              | Read a reservation                                     |
| POST   | `/reservations/{id}/cancel`       | Cancel and return the stock (idempotent)               |
| POST   | `/webhooks/3pl/stock`             | Stock snapshot pushed by the 3PL                       |
| POST   | `/admin/reconciliations`          | Run the reconciliation now                             |
| GET    | `/admin/reconciliations/latest`   | Latest reconciliation report                           |

Errors use RFC 9457 `application/problem+json`.

## What goes wrong and how I handle it

Each case below has a test that reproduces it. The links go to the code and the test.

### 1. Overselling: two customers buy the last item at the same moment

**Risk.** Both requests read `quantity = 1`, both subtract 1, both write `0`. Two orders, one item.

**Handling.** Optimistic locking: the `stock` row has a `version` column, and every update runs
`... WHERE version = <the version I read>`. The second writer updates 0 rows and gets a conflict. It
retries in a **new** transaction with fresh data and is then told the item is sold out (`409`). A database
`CHECK (quantity >= 0)` is the last line of defence if the application ever got it wrong.
→ [Stock.kt](inventory-service/src/main/kotlin/com/inventorysync/inventory/stock/Stock.kt),
[OptimisticRetry.kt](inventory-service/src/main/kotlin/com/inventorysync/inventory/common/OptimisticRetry.kt)

**Proof.** [ReservationConcurrencyTest](inventory-service/src/test/kotlin/com/inventorysync/inventory/ReservationConcurrencyTest.kt):
50 threads wait at a latch, race for the last item, and exactly one wins. **With the `@Version` annotation removed, 10 of them
"bought" the single item** (one per connection in the pool), so the test really detects the race.

*Why optimistic and not `SELECT ... FOR UPDATE`?* Conflicts are rare for most SKUs and transactions are
short, so not taking locks up front is cheaper. For one extremely hot SKU (a sneaker drop),
pessimistic locking or a queue per SKU would avoid wasted retries.

### 2. The 3PL sends the same webhook twice

**Risk.** Partners deliver "at least once": they retry when they time out, even if we already processed the event.

**Handling.** Every `eventId` is inserted into `processed_events` (primary key) **in the same transaction** as the
stock change. If the insert hits an existing key, the event is a duplicate and ignored. Because the insert and the stock
change commit or roll back together, a crash halfway never marks an event as processed without applying it.
Two copies arriving at the same instant serialize on the primary key: one applies, the other sees the duplicate.
→ [StockSyncService.kt](inventory-service/src/main/kotlin/com/inventorysync/inventory/sync/StockSyncService.kt)

**Proof.** [StockWebhookTest](inventory-service/src/test/kotlin/com/inventorysync/inventory/StockWebhookTest.kt):
the same event delivered by 20 threads concurrently is applied exactly once.

### 3. Webhooks arrive in the wrong order

**Risk.** "Stock is 20" (10:00:10) arrives before "stock is 7" (10:00:00), and we end up at 7.

**Handling.** The 3PL sends absolute **snapshots** with `occurredAt`. A snapshot not newer than the row's
`last_synced_at` is ignored. With snapshots, skipping an old event loses nothing, because the newer one already
contains the latest state. (With deltas such as "+5" you could not skip anything; you'd need per-SKU sequence numbers and buffering.)

**Proof.** `StockWebhookTest`: an older event delivered after a newer one is reported `STALE` and changes nothing.

### 4. The 3PL is down when we send it an order

**Risk.** The order never reaches the warehouse, or our request thread hangs on a dead partner.

**Handling.** Transactional **outbox**: the message is stored in `outbox_messages` in the same transaction as the
reservation and sent by a background dispatcher with connect/read timeouts. On 5xx, 408, 429 or I/O errors
it retries with **exponential backoff plus jitter** (2s, 4s, 8s … capped at 5 min). After 10 attempts (about 13 minutes)
the message moves to `dead_letters`. Nothing is dropped silently.
→ [OutboxDispatcher.kt](inventory-service/src/main/kotlin/com/inventorysync/inventory/outbox/OutboxDispatcher.kt)

**Proof.** [OutboxDispatcherTest](inventory-service/src/test/kotlin/com/inventorysync/inventory/OutboxDispatcherTest.kt),
against a real HTTP stub: retry later, same `Idempotency-Key` on every retry, dead letter after the limit.

### 5. We crash between saving the reservation and calling the 3PL

**Risk.** The "dual write" problem. Calling the 3PL inside the transaction can ship an order whose commit then fails.
Calling it after the commit loses the order if the process dies in between.

**Handling.** The outbox (case 4) turns this into a single database write. The dispatcher may deliver a message twice
(if it crashes after sending but before deleting), so the 3PL de-duplicates by order id and idempotency key.
The guarantee is **at least once**, made safe by idempotency.

### 6. A cancellation overtakes the order it cancels

**Risk.** `ORDER_PLACED` is waiting for a retry, `ORDER_CANCELLED` is due, and the 3PL gets a cancel for an unknown order.

**Handling.** The dispatcher only picks a message if no older message for the same reservation is still pending
(`NOT EXISTS ... e.id < o.id`). Ordering is kept per reservation without slowing down unrelated messages.

**Proof.** `OutboxDispatcherTest`: "a cancel never overtakes the order it cancels".

### 7. The 3PL rejects a message, or sends one we can't process

**Handling.** A 4xx from the partner means retrying won't help, so the message goes straight to `dead_letters`. An incoming
webhook for an unknown SKU or warehouse is answered `200` (so the partner stops retrying), stored in `dead_letters`
with the reason, and counted as a failed event.

### 8. A webhook is lost and nobody notices

**Risk.** Cases 2 to 7 only handle messages that arrive. A lost event, a warehouse miscount or a bug on either side leaves
the numbers silently wrong.

**Handling.** A **nightly reconciliation** fetches the 3PL's full stock list and compares it with ours. To avoid false alarms
it adds back units still in our outbox (reserved here, not yet known there) and skips SKUs updated by a webhook newer than the list
(both timestamps come from the 3PL's clock). It **reports** and does not auto-correct: when two systems disagree, you don't know yet
which is wrong. Runs are stored in `reconciliation_runs`, so you can see when the drift started.
→ [ReconciliationService.kt](inventory-service/src/main/kotlin/com/inventorysync/inventory/reconciliation/ReconciliationService.kt)

**Proof.** [ReconciliationTest](inventory-service/src/test/kotlin/com/inventorysync/inventory/ReconciliationTest.kt);
the fake 3PL loses 5% of its webhooks on purpose.

### 9. Something is wrong and nobody is looking

**Handling.** Business metrics through Micrometer and Prometheus, a provisioned Grafana dashboard, and alert rules:

| Alert                   | Condition                                             |
|-------------------------|-------------------------------------------------------|
| `TooManyFailedEvents`   | more than 10 failed events in 5 minutes               |
| `StockDifferencesFound` | the last reconciliation found differences             |
| `OutboxStuck`           | oldest unsent order older than 5 min, for 2 min       |

→ [alerts.yml](monitoring/prometheus/alerts.yml), [InventoryMetrics.kt](inventory-service/src/main/kotlin/com/inventorysync/inventory/metrics/InventoryMetrics.kt)

### 10. More than one instance of the service

The outbox dispatcher uses `FOR UPDATE SKIP LOCKED`, so instances share the queue without sending a message twice. Webhook
processing and reservations are safe through the database (primary keys, version checks). The one exception is the nightly
reconciliation, which every instance would run; see below.

## Known limitations and what I'd do next

- **Snapshot vs. reservation race.** For a few seconds after a reservation, a snapshot the 3PL sent *before* it received the order
  can overwrite our lower number. Reconciliation (case 8) detects it. The real fix is separate `on_hand` (from the 3PL) and
  `reserved` (ours) columns, with `available = on_hand - reserved`.
- **Webhook authentication.** Production webhooks should be signed (HMAC of the body with a shared secret) and verified.
- **Scheduled jobs with several instances.** Add ShedLock so exactly one instance runs the reconciliation.
- **Operations.** An endpoint to replay a dead letter, retention for `processed_events`, Alertmanager routing to Slack or PagerDuty.

## Tests

```bash
./gradlew test    # needs Docker: Testcontainers starts a real PostgreSQL 17
```

| Test                         | What it proves                                                                 |
|------------------------------|--------------------------------------------------------------------------------|
| `ReservationConcurrencyTest` | no overselling with 50 concurrent buyers; concurrent cancels return stock once |
| `ReservationApiTest`         | HTTP contract: status codes, validation, problem details                       |
| `StockWebhookTest`           | duplicates, out-of-order events, unknown SKUs, 20 concurrent copies of one event |
| `OutboxDispatcherTest`       | delivery, backoff, dead letters, 4xx handling, per-reservation ordering        |
| `ReconciliationTest`         | mismatches, missing SKUs, in-flight orders, stale lists, 3PL unreachable       |
| `MetricsTest`                | the counters the alerts depend on really count                                 |
| `BackoffTest`, `WarehouseTest` | unit tests: backoff formula, idempotency of the fake 3PL                     |

Integration tests run against **real PostgreSQL** in Docker rather than H2: locking, `ON CONFLICT`, `SKIP LOCKED` and `jsonb` are exactly
what's being tested, and an in-memory database behaves differently there. All test classes share one Spring context and one container,
and each test creates its own uniquely named data, so no cleanup between tests is needed.

**CI** ([ci.yml](.github/workflows/ci.yml)) runs on every push and pull request:
1. build and all tests;
2. validate the Prometheus config and alert rules, build the Docker images, start the whole stack and run [smoke-test.sh](scripts/smoke-test.sh).

## Project structure

```
inventory-service/          the service
  src/main/kotlin/.../
    stock/  reservation/    inventory API, optimistic locking
    sync/                   incoming 3PL webhooks (idempotency, ordering)
    outbox/                 outgoing messages to the 3PL (retries, backoff)
    deadletter/             messages we gave up on
    reconciliation/         nightly comparison with the 3PL
    metrics/                Micrometer business metrics
  src/main/resources/db/    Flyway migrations (+ demo data)
fake-3pl/                   simulated warehouse partner that misbehaves on purpose
monitoring/                 Prometheus config + alert rules, Grafana provisioning + dashboard
scripts/                    smoke test, alert demo
```
