#!/usr/bin/env bash
# End-to-end check against the running docker compose stack: are the services up, do they talk
# to each other, and is monitoring wired? Used by CI; you can run it locally after "docker compose up".
set -euo pipefail

fail() { echo "FAIL: $*" >&2; exit 1; }

wait_for() { # url, name
  for _ in $(seq 1 60); do
    curl -fsS "$1" > /dev/null 2>&1 && { echo "ok   $2 is up"; return; }
    sleep 2
  done
  fail "$2 did not come up ($1)"
}

wait_for http://localhost:8080/actuator/health "inventory-service"
wait_for http://localhost:8081/actuator/health "fake-3pl"
wait_for http://localhost:9090/-/ready "prometheus"
wait_for http://localhost:3000/api/health "grafana"

# A reservation in the 3PL warehouse is stored and forwarded through the outbox.
status=$(curl -s -o /dev/null -w '%{http_code}' -X POST http://localhost:8080/reservations \
  -H 'Content-Type: application/json' -d '{"sku":"TSHIRT-BLK-M","warehouseCode":"3PL-01","quantity":1}')
[ "$status" = "201" ] || fail "reservation returned HTTP $status"
echo "ok   reservation created"

for _ in $(seq 1 30); do
  delivered=$(curl -s http://localhost:8080/actuator/prometheus \
    | awk '/^inventory_outbox_deliveries_total\{.*result="delivered"/ {print $2}')
  [ "${delivered%.*}" -ge 1 ] 2>/dev/null && { echo "ok   order delivered to the 3PL"; break; }
  sleep 2
done
[ "${delivered%.*}" -ge 1 ] 2>/dev/null || fail "outbox message was not delivered to the 3PL"

# Reconciliation can talk to the 3PL.
recon=$(curl -s -X POST http://localhost:8080/admin/reconciliations)
echo "$recon" | grep -q '"status":"SUCCEEDED"' || fail "reconciliation did not succeed: $recon"
echo "ok   reconciliation ran"

# Prometheus scrapes the service and loaded the alert rules; Grafana has the dashboard.
for _ in $(seq 1 15); do
  curl -s http://localhost:9090/api/v1/targets | grep -q '"health":"up"' && break
  sleep 2
done
curl -s http://localhost:9090/api/v1/targets | grep -q '"health":"up"' || fail "Prometheus cannot scrape inventory-service"
echo "ok   prometheus scrapes inventory-service"
curl -s http://localhost:9090/api/v1/rules | grep -q TooManyFailedEvents || fail "alert rules not loaded"
echo "ok   alert rules loaded"
curl -fsS http://localhost:3000/api/dashboards/uid/inventory-sync > /dev/null || fail "Grafana dashboard missing"
echo "ok   grafana dashboard provisioned"

echo "Smoke test passed."
