# Kubernetes

kind + Helm + HPA + KEDA. Built in **Phase 10**.

## Always on for the Spring pods

- `MANAGEMENT_ADDRESS=0.0.0.0` in each Spring service's ConfigMap. On a laptop the actuator (management) port
  listens on `127.0.0.1` only (`management.server.address: ${MANAGEMENT_ADDRESS:127.0.0.1}`); in a pod the kubelet's
  probes and Prometheus connect to the **pod IP**, so it must listen on all interfaces. A value in
  `services.<name>.env.MANAGEMENT_ADDRESS` overrides it.
- Pod label `pulse/application: <spring.application.name>` (`services.<name>.applicationName`, default = the entry
  name; the scheduler/worker and api/embedder pairs share one application name).

## Database connections (capacity)

Every pod opens up to *Hikari maximum-pool-size* connections, and Postgres refuses connection
`max_connections + 1`. The rule, with the numbers in the `values.yaml` comment above `services:`:

```
Σ over DB-using workloads ( maxReplicas × pool size )  +  rollout surge  <  infra.postgres.maxConnections − reserved
          content 10×5 + scheduler 2×3 + worker 10×4 + assistant-api 6×4 + embedder 3×3 = 129  (+19 surge)  <  200
```
The chart lowers each pool with `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE` (application.yml says 10, which at
10 content-service replicas alone would use Postgres' whole default of 100) and starts Postgres with
`-c max_connections=200`. Raising a `maxReplicas` or a pool means redoing the sum. **Scale-out path:** put
**PgBouncer** (transaction pooling) between the pods and Postgres — thousands of client connections share a few
dozen server connections — instead of pushing `max_connections` up (each Postgres connection is a process with
its own memory).

## Kafka consumers and partitions

The topics are created by the services with `pulse.kafka.partitions` = **3**. A consumer group never has more
active members than partitions, so the KEDA-scaled `assistant-embedder` is capped at `maxReplicaCount: 3`. It
consumes `content.post.events` **and** `ingestion.article.events` and has one lag trigger per topic (KEDA scales on
the busier one). To scale wider, raise the partitions first (`PULSE_KAFKA_PARTITIONS` before the topics exist, or
`kafka-topics.sh --alter --partitions N`; partitions can only grow and the key→partition mapping changes), then
`maxReplicaCount`.

## Observability (Phase 9, ADR 0019) — off by default

These values are off unless you switch them on (`helm/pulse/values.yaml` → `observability`):

| Value | Effect |
|---|---|
| `observability.podMonitor.enabled` | a `PodMonitor` (Prometheus Operator CRD) scraping `/actuator/prometheus` on the `management` port of every Pulse pod. Relabelings make the series identical to the local compose ones (`job="pulse-services"`, `application` on `up`, plus `workload`), so `infra/observability/` rules and dashboards work unchanged. `interval` 15s, `scrapeTimeout` 10s (the render fails if timeout > interval). Needs kube-prometheus-stack's CRDs. Set `podMonitor.labels.release` to match its selector. |
| `observability.scrapeAnnotations` | `prometheus.io/scrape`, `/port`, `/path` pod annotations, for annotation-based scrapers. |
| `observability.otlpEndpoint` | `MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT` in the Spring services' ConfigMaps (for example `http://tempo.monitoring:4318/v1/traces`). |
| `observability.traceSampling` | `PULSE_TRACE_SAMPLING`, the share of new traces kept (for example `"0.1"`). |

```bash
helm upgrade --install pulse infra/k8s/helm/pulse -n pulse -f infra/k8s/helm/pulse/values-kind.yaml \
  --set observability.podMonitor.enabled=true --set observability.podMonitor.labels.release=kube-prometheus-stack
```
Dashboards and alert rules live in `infra/observability/` (they work in both places; see its README).

Designed and developed by Ankur Kumar · © 2026 Ravenclaw_007 LLC
