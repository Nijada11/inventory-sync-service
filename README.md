# inventory-sync-service

Keeps stock correct between a shop and an external warehouse partner (a 3PL, "third-party logistics provider").
Kotlin · Spring Boot 4 · PostgreSQL · Flyway · Docker Compose · Testcontainers · Prometheus · Grafana

> Work in progress. Step 3 of 4: + nightly reconciliation, metrics, Grafana dashboard and alerts.

## Run it

```bash
docker compose up --build        # postgres + inventory-service (:8080) + fake-3pl (:8081)
docker compose logs -f fake-3pl  # watch it send duplicates, delayed events and go down
```

| What                | Where                                                  |
|---------------------|--------------------------------------------------------|
| Inventory API       | http://localhost:8080                                  |
| Fake 3PL            | http://localhost:8081                                  |
| Grafana dashboard   | http://localhost:3000 (anonymous view, `admin`/`admin` to edit) |
| Prometheus + alerts | http://localhost:9090/alerts                           |

Make the `TooManyFailedEvents` alert fire on purpose:

```bash
./scripts/trigger-failed-events-alert.sh
curl localhost:8080/stock/SNEAKER-42
curl -X POST localhost:8080/reservations -H 'Content-Type: application/json' \
     -d '{"sku":"SNEAKER-42","warehouseCode":"3PL-01","quantity":1}'
```

## API

| Method | Path                          | Description                                     |
|--------|-------------------------------|-------------------------------------------------|
| GET    | `/stock/{sku}`                | Stock per warehouse plus total                  |
| POST   | `/reservations`               | Reserve stock for an order (`409` if not enough) |
| GET    | `/reservations/{id}`          | Read a reservation                              |
| POST   | `/reservations/{id}/cancel`   | Cancel and return the stock (idempotent)        |
| POST   | `/webhooks/3pl/stock`         | Stock snapshot pushed by the 3PL                |
| POST   | `/admin/reconciliations`      | Run the reconciliation now                      |
| GET    | `/admin/reconciliations/latest` | Latest reconciliation report                  |

Errors use the RFC 9457 `application/problem+json` format.

## Talking to the 3PL

| Problem                         | Handling                                                                                       |
|---------------------------------|------------------------------------------------------------------------------------------------|
| Same webhook delivered twice    | `processed_events` table keyed by `eventId`, written in the same transaction as the stock change |
| Webhooks arrive in wrong order  | Snapshots carry `occurredAt`; older than the stock row's `last_synced_at` → ignored            |
| 3PL down when we send an order  | Transactional outbox + exponential backoff with jitter; after N attempts → `dead_letters`      |
| 3PL rejects a message (4xx)     | Not retried; moved to `dead_letters` straight away                                             |
| Cancel overtaking its order     | Outbox sends messages for the same reservation strictly in order                               |

`fake-3pl` is a small simulator of the partner that misbehaves on purpose (duplicates, delayed events, outages).

## Reconciliation and monitoring

A nightly job (02:00 UTC; every 2 minutes in docker compose for the demo) fetches the 3PL's full stock list
and compares it with ours. It only *reports* differences: when two systems disagree you don't know yet which one is wrong.
To avoid false alarms it:

- adds back units still in our outbox (reserved here, not yet known by the 3PL), and
- skips SKUs we updated from a webhook that is newer than the 3PL's list.

| Metric                                         | Meaning                                         |
|------------------------------------------------|-------------------------------------------------|
| `inventory_webhook_events_total{outcome}`      | applied / duplicate / stale / dead_lettered     |
| `inventory_outbox_deliveries_total{result}`    | delivered / retry / dead_lettered               |
| `inventory_failed_events_total{type}`          | failed deliveries + unprocessable webhooks      |
| `inventory_reconciliation_differences`         | differences in the latest run                   |
| `inventory_outbox_pending`, `inventory_outbox_oldest_age_seconds` | queue towards the 3PL        |

Alert rules ([alerts.yml](monitoring/prometheus/alerts.yml)): `TooManyFailedEvents` (> 10 in 5 min),
`StockDifferencesFound`, `OutboxStuck` (oldest message > 5 min for 2 min).

## Tests

```bash
./gradlew test   # needs Docker: Testcontainers starts a real PostgreSQL
```

`ReservationConcurrencyTest` starts 50 threads that try to buy the last item at the same moment and checks
that exactly one succeeds. Without the `@Version` column, 10 orders got the single item
(one per connection in the pool).
