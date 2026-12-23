# Observability (Phase 9)

Pulse answers "is it healthy, and why is it slow?" with **metrics** (Prometheus), **traces** (Tempo) and
**dashboards and alerts** (Grafana and Prometheus rules). Decisions and trade-offs: [ADR 0019](../../docs/adr/0019-observability-stack-and-instrumentation.md).

```
 Spring services on your Mac                      Docker, compose profile "obs"
 ┌───────────────────────────┐   GET /actuator/prometheus every 15 s   ┌──────────────┐
 │ api-gateway        :9080  │ ◀─────────────────────────────────────── │  Prometheus  │ :9090
 │ content-service    :9081  │      (host.docker.internal:908x)         │  + rules     │◀─┐ remote write
 │ ingestion-service  :9082  │                                          └──────┬───────┘  │ (span metrics)
 │ assistant-service  :9083  │   OTLP/HTTP spans → localhost:4318       ┌──────┴───────┐  │
 │  (management ports)       │ ───────────────────────────────────────▶ │    Tempo     │──┘ :4317/:4318/:3200
 └───────────────────────────┘                                          └──────┬───────┘
                                                                        ┌──────┴───────┐
                                                     you, browser ───▶  │   Grafana    │ :3300
                                                                        └──────────────┘
```

## What each piece is

| Piece | Folder / file | What it does |
|---|---|---|
| **Prometheus** `prom/prometheus:v3.13.7` | `prometheus/prometheus.yml` | Pulls (scrapes) `/actuator/prometheus` from the 4 services every 15 s, plus RabbitMQ's broker metrics (`rabbitmq:15692`, needs the `msg` profile), Tempo and itself. Keeps 7 days or 1 GB. |
| Recording rules | `prometheus/recording.yml` | Precomputed SLIs: `pulse:http_error_ratio:rate5m`, `pulse:http_latency_seconds:p95_5m`, `pulse:gateway_upstream_latency_seconds:avg5m`, `pulse:jvm_heap_used:ratio`, … |
| Alert rules | `prometheus/alerts.yml` | Service down, 5xx > 5 %, p95 > 500 ms, gateway route slow, SLO burn rate, outbox backlog, Kafka DLT/lag, RabbitMQ DLQ/retry storm/DLQ policy missing, Harvey fallback/circuit/TTFT, JVM heap, Hikari pending, mail failures. Shown at http://localhost:9090/alerts (no Alertmanager locally). |
| **Tempo** `grafana/tempo:2.10.11` | `tempo/tempo.yml` | Receives spans over OTLP (gRPC 4317, HTTP 4318) and stores them for 72 h on the `tempo-data` volume. Its metrics-generator turns spans into `traces_spanmetrics_*` and `traces_service_graph_*` series in Prometheus, which feed Grafana's service graph. |
| **Grafana** `grafana/grafana:13.4.1` | `grafana/provisioning/**`, `grafana/dashboards/*.json` | Datasources (Prometheus uid `prometheus`, Tempo uid `tempo`, exemplar and trace-to-metrics links) and two dashboards in the **Pulse** folder: *Pulse overview — RED per service* and *Pulse pipelines*. |

## Start

Run these from `Blog_007/`. The first run **downloads the three images, roughly 0.5 to 1 GB** (one time only).

```bash
# 1. (optional) admin password for Grafana. Without it you get read-only anonymous access and the login form is disabled.
#    Add a line to Blog_007/.env (git-ignored):   GRAFANA_ADMIN_PASSWORD=<something long>
#    Grafana itself stores the admin password in its volume on the FIRST boot only; the compose entrypoint therefore
#    resets it to GRAFANA_ADMIN_PASSWORD on EVERY start. To change it: edit .env, then `... --profile obs up -d grafana`.
# 2. start the stack
docker compose -f infra/docker-compose.yml --env-file .env --profile obs up -d
#    together with the rest:  ... --profile core --profile msg --profile obs up -d
# 3. tell the services where to send spans. It MUST be a real environment variable (or the dotted property),
#    then (re)start the services. Metrics need nothing: Prometheus pulls them.
export MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT=http://localhost:4318/v1/traces
export PULSE_TRACE_SAMPLING=1.0          # optional, 1.0 = keep every trace (the default)
cd .. && ./start-pulse.sh                # children inherit the exported variables
```

| Env var (services) | Default | Meaning |
|---|---|---|
| `MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT` | unset | OTLP/HTTP span export. Unset means no exporter: trace ids still appear in logs and headers, but nothing is shipped. **Never set it to an empty string**, because an empty value counts as "set". Inside `.env` (which the services import as a *properties* file) the upper-case form is not bound; use `management.opentelemetry.tracing.export.otlp.endpoint=http://localhost:4318/v1/traces` there instead. |
| `PULSE_TRACE_SAMPLING` | `1.0` | Share of **new** traces kept. Child spans follow their parent's decision. |
| `MANAGEMENT_TRACING_EXPORT_ENABLED` | `true` | Kill switch for span export. |
| `LOGGING_STRUCTURED_FORMAT_CONSOLE` | unset | `ecs`, `logstash` or `gelf` switches to JSON logs with `traceId`/`spanId` fields. |
| `GRAFANA_ADMIN_PASSWORD` (compose) | unset | Grafana admin login, applied on every container start. Unset means anonymous Viewer only (login form and basic auth off). |

## Verify

| Check | How | Expected |
|---|---|---|
| Containers | `docker compose -f infra/docker-compose.yml --env-file .env --profile obs ps` | `pulse-prometheus` and `pulse-grafana` are *healthy*, `pulse-tempo` is *running*, `tempo-init` has exited (0) |
| Raw metrics | `curl -s localhost:9081/actuator/prometheus \| grep pulse_outbox` | `pulse_outbox_backlog{application="content-service"} 0.0` |
| Targets | http://localhost:9090/targets | `pulse-services` 4/4 UP (only the services you started), `tempo` UP, `rabbitmq` UP when `msg` runs |
| Rules | http://localhost:9090/rules and /alerts | all groups loaded; alerts *inactive* |
| PromQL | http://localhost:9090/query with `sum by (application) (rate(http_server_requests_seconds_count[5m]))` | one line per service |
| Tempo | `curl -s localhost:3200/ready` | `ready` |
| Grafana | http://localhost:3300 → Dashboards → Pulse | both dashboards; the *service* drop-down lists the running services |
| A trace | Publish a post in /admin, copy the `traceId` from a content-service log line `[content-service,<traceId>,<spanId>]` → Grafana **Explore** → Tempo → *TraceQL* → paste the id | one trace: gateway → content-service → `outbox relay` → `content.post.events send` → consumers/embedder |
| Trace from a metric | Overview → "Duration p95" panel → click an exemplar dot | opens that request's trace |
| Service graph | Explore → Tempo → *Service Graph* | nodes api-gateway → content-service → … (built from span metrics) |

Useful queries:
```promql
# 5xx ratio per service (recording rule)
pulse:http_error_ratio:rate5m
# p95 per route of content-service
histogram_quantile(0.95, sum by (uri, le) (rate(http_server_requests_seconds_bucket{application="content-service"}[5m])))
# Harvey fallback share
sum(rate(pulse_harvey_answers_total{mode="search"}[15m])) / sum(rate(pulse_harvey_answers_total[15m]))
```
TraceQL: `{ resource.service.name = "content-service" && duration > 300ms }`

Edit a rule or `prometheus.yml`, check it, then reload without a restart (SIGHUP = "re-read your config"):
```bash
docker run --rm --entrypoint promtool -v "$PWD/infra/observability/prometheus:/etc/prometheus:ro" prom/prometheus:v3.13.7 \
  check rules /etc/prometheus/recording.yml /etc/prometheus/alerts.yml
docker kill --signal=HUP pulse-prometheus        # or: docker compose ... --profile obs restart prometheus
```
The HTTP reload endpoint (`--web.enable-lifecycle`) is off on purpose: it needs no password, so any process on the
Mac could reload or shut down Prometheus. CI runs the same promtool checks (`ci.yml` → observability).
Edit a dashboard JSON and Grafana re-reads it within 30 s. A change saved in the UI is lost unless you export it over the file.

## Undo

```bash
docker compose -f infra/docker-compose.yml --env-file .env --profile obs down      # stop + remove containers, KEEP data
docker volume rm pulse_prometheus-data pulse_tempo-data pulse_grafana-data          # ...and delete stored metrics/traces/Grafana state
unset MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT                         # services stop exporting after their next restart
# optional: free the disk used by the images
docker image rm prom/prometheus:v3.13.7 grafana/tempo:2.10.11 grafana/grafana:13.4.1
```
`--profile obs down` only touches the obs containers. Postgres, Kafka and the other services keep running.

## Metric and tag names (checked on real scrapes)

- Every series has `application=<spring.application.name>`; the dashboards' *service* drop-down is filled from
  `process_uptime_seconds`, so it is the same with the compose job and a Kubernetes PodMonitor.
- **Gateway:** Spring Cloud Gateway tags every forwarded request `uri="UNKNOWN"` on `http_server_requests`, so Harvey's
  SSE stream can't be excluded there. Latency SLIs/alerts therefore cover the backend services; the gateway gets
  `pulse:gateway_upstream_latency_seconds:avg5m` per `spring_cloud_gateway_route_id` (route `assistant` excluded)
  from `http_client_requests_seconds` (gateway tags: `spring_cloud_gateway_route_id`, `http_status_code`,
  `http_method`, `error`; assistant's RestClient: `client_name`, `status`, `uri`).
- **Messaging timers** (observation API): `spring_kafka_listener_seconds{messaging_source_name, spring_kafka_listener_id,
  messaging_kafka_consumer_group, error}`, `spring_kafka_template_seconds{messaging_destination_name, error}`,
  `spring_rabbit_listener_seconds` / `spring_rabbit_template_seconds{messaging_destination_name, error}`.
  `error="none"` = success; there is no `result` tag. They appear after the first message.
- **Kafka client metrics** export each topic twice (`content.post.events` and `content_post_events`): queries keep
  `topic=~".+[.].+"`. `records_lag_max` is NaN while a consumer is idle.
- No `or vector(0)` on panels: a counter that is pre-registered shows a real 0; "No data" means the series does not
  exist (service not scraped, or nothing of that kind has happened since start), which is different from 0.

## Laptop budget

Memory limits: Prometheus 512 MB, Tempo 512 MB, Grafana 384 MB. Every port of the whole compose file (not only `obs`)
is bound to `127.0.0.1`, so nothing is reachable from the network. Port 8080 belongs to another project; the gateway's app port is 8090 locally, and its
actuator port (9080) is unchanged.

## Kubernetes

Same rules and dashboards. The Helm chart has opt-in values (`observability.podMonitor.enabled`,
`scrapeAnnotations`, `otlpEndpoint`, `traceSampling`), described in [infra/k8s/README.md](../k8s/README.md). The
PodMonitor relabels `job` to `pulse-services` and copies the `pulse/application` pod label to `application`, so
`up{job="pulse-services"}` and every rule match exactly as locally.
Use kube-prometheus-stack there: load `alerts.yml` and `recording.yml` as a PrometheusRule, and the dashboards
through its Grafana sidecar.

Designed and developed by Ankur Kumar · © 2026 Ravenclaw_007 LLC
