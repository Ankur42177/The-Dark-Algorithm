# 0019. Observability: Micrometer + Prometheus (pull), OpenTelemetry tracing to Tempo, Grafana
Date: 2026-12-23 · Status: Accepted

## Context
PLAN §16.6 and Phase 9 ask for RED metrics per service, USE metrics for pools and queues, business metrics
(posts published, feed jobs, Harvey answers and tokens), one end-to-end trace from the "Publish" click through
gateway → content-service → outbox → Kafka → consumers/embedder, SLOs with burn-rate alerts, and logs that can be
correlated with traces. The stack must run on a 16 GB laptop next to Postgres, Kafka, RabbitMQ, Ollama and four
JVMs, and the same instrumentation must work unchanged in Kubernetes (ADR 0016–0018).

## Options considered
1. **Metrics: Prometheus pull** (Micrometer `micrometer-registry-prometheus`, `/actuator/prometheus` on the management
   port) **vs OTLP push** (Micrometer OTLP registry → collector). Pull gives `up` for free (a dead service is
   visible, not just quiet), needs no collector, and is what kube-prometheus-stack, KEDA and HPA adapters expect.
   Push suits short-lived jobs and serverless runtimes, which Pulse doesn't have.
2. **Traces: Micrometer Tracing + OpenTelemetry bridge** (`spring-boot-starter-opentelemetry`) **vs the OTel Java
   agent** (bytecode instrumentation) **vs Brave/Zipkin**. The starter reuses Spring's Observation API, so one
   observation is both a timer AND a span. It needs no `-javaagent` flag in four start scripts and Dockerfiles, and
   Boot 4 supports it first-class. The agent instruments more libraries automatically but is opaque to a learner
   and has to be upgraded separately from Spring. Brave is in maintenance.
3. **Trace store: Tempo vs Jaeger vs Zipkin.** Tempo stores to plain object storage or local disk with no index
   database, links natively with Grafana (exemplars, traces→metrics, service graph from span metrics) and takes
   OTLP directly. Jaeger v2 is good too, but would mean a second UI next to Grafana. **Tempo 2.10.x rather
   than 3.x**: 3.x reworked the write path. 2.10 is still patched and its single-binary config is what the lessons explain.
4. **Logs: Loki + an agent vs none.** Promtail is deprecated in favour of Grafana Alloy. The services run on the
   host, not in Docker, so shipping their logs needs file tailing per service. For now **no log store**: every line
   carries `[service,traceId,spanId]` (`logging.pattern.correlation`), and JSON logs are one env var away
   (`LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs`), so adding Loki later needs no code change.

## Decision
- **Metrics:** Micrometer → Prometheus scrape every 15 s on the management ports (9080–9083), never routed by the
  gateway. Every series gets `application=<spring.application.name>`. `http.server.requests` publishes histogram
  buckets plus SLO edges at 50/150/500 ms and 1 s, so percentiles are computed in PromQL across replicas
  (`histogram_quantile`), never averaged per pod. OTLP metric push is disabled. Actuator calls and the 250 ms outbox
  poller are filtered out with an `ObservationPredicate`, so they produce no timer and no span.
- **Business metrics** (names in the alert and dashboard files): `pulse_outbox_backlog` /
  `pulse_outbox_oldest_age_seconds` gauges, `pulse_kafka_dead_letters_total`, `pulse_ingestion_jobs_total{result}`,
  `pulse_harvey_*` (answers by mode/reason, TTFT and duration histograms, tools, tokens, errors),
  `pulse_mail_sent_seconds` (timer) and the `pulse_ingestion_dlq_policy_applied` gauge (1/0: is RabbitMQ's
  dead-letter policy for `feed.fetch.q` in place). Counters used by alerts are pre-registered at 0, so `increase()`
  sees the first event and panels show a real 0 instead of a fake `or vector(0)`.
- **Names verified on real scrapes, not assumed.** Two surprises shaped the rules: (1) Spring Cloud Gateway tags every
  forwarded request `uri="UNKNOWN"`, so the SSE chat stream can't be filtered out of the gateway's
  `http_server_requests`; latency SLIs cover the backend services, and the gateway is watched per route from its
  client metric (`spring_cloud_gateway_route_id`, average only — no buckets), route `assistant` excluded.
  (2) With the observation API, Spring Kafka/AMQP timers carry `error` ("none" or the exception) and `messaging_*`
  tags, not `result`/`name`. Kafka client metrics duplicate every topic with an underscore spelling, so queries keep
  dotted topic names.
- **Traces:** W3C `traceparent` over HTTP, Kafka and AMQP headers (`observation-enabled: true` on templates and
  listeners). The outbox stores the publisher's `traceparent` in `outbox.trace_parent` (Flyway V9) so the
  asynchronous relay continues the original trace. Spans are exported over OTLP/HTTP to Tempo only when
  `MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT` is set.
- **Sampling:** head-based and parent-based, `PULSE_TRACE_SAMPLING` (default 1.0 locally: a blog's traffic is tiny,
  and every trace is a lesson). In production, start at 0.1 and move to tail sampling in an OTel Collector
  ("keep all errors and slow traces") if storage or cost demands it.
- **Cardinality rules:** tag values come from small fixed sets only. Allowed: route *templates* (`/api/v1/posts/{slug}`,
  never the raw path), status, mode, result, topic. Forbidden: user ids, emails, session ids, questions, slugs, raw
  error messages. Unknown values are folded into `other` (see `HarveyMetrics`). Ids belong in **spans and logs**,
  not in metric labels.
- **Local stack:** compose profile `obs` with Prometheus v3.13.7, Tempo 2.10.11 and Grafana 13.4.1, all images pinned,
  memory capped (512/512/384 MB). Every compose port (all profiles) is bound to 127.0.0.1. Prometheus runs without
  `--web.enable-lifecycle` (an unauthenticated reload/quit API); config is reloaded with SIGHUP. Grafana gives
  anonymous Viewer access; the admin password comes only from `GRAFANA_ADMIN_PASSWORD` and is re-applied on every
  start (`grafana cli admin reset-admin-password --password-from-stdin`), because Grafana only reads it on its first
  boot — an empty first boot would otherwise leave admin/admin in the volume. Without it the login form and basic
  auth are disabled. Alerting: Prometheus rules
  (`infra/observability/prometheus/alerts.yml`) with multi-window burn-rate alerts for a 99.5 % availability SLO and
  a "99 % < 150 ms" latency SLO. There is no Alertmanager locally.
- **Kubernetes:** additive and off-by-default chart values. A PodMonitor (covers workloads without a Service, such as
  the KEDA-scaled worker and embedder) whose relabelings reproduce the local labels (`job="pulse-services"`,
  `application` on `up` from the `pulse/application` pod label, `workload`), optional `prometheus.io/*` annotations,
  and OTLP endpoint and sampling env vars. Always on: `MANAGEMENT_ADDRESS=0.0.0.0` (the actuator binds to loopback by
  default, which probes and scrapes from outside the container can't reach). kube-prometheus-stack provides
  Prometheus, Alertmanager and Grafana there.

## Consequences
- Good: you can answer "why is it slow?" from Grafana. Start at the RED panel, then p95 by route, then an exemplar,
  then the trace, then the slow span. The same rules and dashboards work locally and in Kubernetes. Without
  a collector the services still start and keep trace ids in their logs.
- Bad: three more containers (about 1.4 GB memory cap). Histograms multiply series (about 70 buckets per route ×
  status × instance), which is acceptable at this size but the first thing to trim at scale. No log search until
  Loki/Alloy is added. Exemplars need OpenMetrics scraping and the `exemplar-storage` feature flag.
- Follow-up: Loki + Alloy for logs; an OTel Collector for tail sampling; Postgres, Redis and Kafka exporters (USE for
  the infrastructure); Alertmanager routes; Core Web Vitals from real users (PLAN Phase 9 optional).
