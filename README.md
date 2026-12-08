# inventory-sync-service

Keeps stock correct between a shop and an external warehouse partner (a 3PL, "third-party logistics provider").
Kotlin · Spring Boot 4 · PostgreSQL · Flyway · Docker Compose · Testcontainers

> Work in progress. Step 1 of 4: inventory API with protection against overselling.

## Run it

```bash
docker compose up --build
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

Errors use the RFC 9457 `application/problem+json` format.

## Tests

```bash
./gradlew test   # needs Docker: Testcontainers starts a real PostgreSQL
```

`ReservationConcurrencyTest` starts 50 threads that try to buy the last item at the same moment and checks
that exactly one succeeds. Without the `@Version` column, 10 orders got the single item
(one per connection in the pool).
