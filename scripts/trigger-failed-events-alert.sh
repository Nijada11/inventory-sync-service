#!/usr/bin/env bash
# Demo: make the TooManyFailedEvents alert fire.
# Takes the fake 3PL down, then places orders in the 3PL warehouse. Every delivery attempt fails,
# the outbox retries with backoff, and each failed attempt counts as a failed event.
# Watch: Grafana http://localhost:3000  and  Prometheus alerts http://localhost:9090/alerts
set -euo pipefail

curl -s -X POST 'http://localhost:8081/admin/outage?seconds=240' && echo
for i in 1 2 3 4 5; do
  curl -s -o /dev/null -w "reservation $i: HTTP %{http_code}\n" -X POST http://localhost:8080/reservations \
    -H 'Content-Type: application/json' -d '{"sku":"TSHIRT-BLK-M","warehouseCode":"3PL-01","quantity":1}'
done
echo "3PL is down for 4 minutes. The alert should fire within ~1 minute."
echo "Bring the 3PL back early with: curl -X DELETE http://localhost:8081/admin/outage"
