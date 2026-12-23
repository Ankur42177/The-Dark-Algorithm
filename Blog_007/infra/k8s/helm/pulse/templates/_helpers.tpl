{{/*
_helpers.tpl — reusable template snippets ("named templates"). Files starting with "_" render nothing
on their own; other templates call these with {{ include "name" context }}.
*/}}

{{/* Labels every Pulse object carries. Kubernetes "recommended labels" (app.kubernetes.io/*). */}}
{{- define "pulse.commonLabels" -}}
app.kubernetes.io/part-of: pulse
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version }}
{{- end }}

{{/* Labels for one component. Called with a dict: (dict "name" $name "root" $). */}}
{{- define "pulse.labels" -}}
{{ include "pulse.selectorLabels" . }}
app.kubernetes.io/version: {{ .root.Chart.AppVersion | quote }}
{{ include "pulse.commonLabels" .root }}
{{- end }}

{{/* The SELECTOR labels: must never change after the first install (Deployments' selectors are immutable). */}}
{{- define "pulse.selectorLabels" -}}
app.kubernetes.io/name: {{ .name }}
app.kubernetes.io/instance: {{ .root.Release.Name }}
{{- end }}

{{/* Ownership annotations, added to top-level objects. */}}
{{- define "pulse.annotations" -}}
pulse/designed-and-developed-by: "Ankur Kumar"
pulse/owner: "Ravenclaw_007 LLC"
{{- end }}

{{/* "repository:tag", with an optional registry prefix from .Values.global.imageRegistry. */}}
{{- define "pulse.image" -}}
{{- $reg := .root.Values.global.imageRegistry -}}
{{- if $reg -}}{{ printf "%s/%s:%s" $reg .image.repository .image.tag }}{{- else -}}{{ printf "%s:%s" .image.repository .image.tag }}{{- end -}}
{{- end }}

{{/*
Phase 9 (ADR 0019): extra env vars for a Spring service when observability.otlpEndpoint / traceSampling are set.
Called with (dict "svc" $svc "root" $). Renders "" (nothing) by default and for workloads without a managementPort.
*/}}
{{- define "pulse.observabilityEnv" -}}
{{- $obs := .root.Values.observability | default dict -}}
{{- if .svc.managementPort -}}
{{- with $obs.otlpEndpoint }}
MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT: {{ . | quote }}
{{- end }}
{{- with $obs.traceSampling }}
PULSE_TRACE_SAMPLING: {{ . | toString | quote }}
{{- end }}
{{- end -}}
{{- end }}

{{/*
Env vars EVERY Spring service needs in Kubernetes (always on, for workloads with a managementPort), plus the
optional observability ones above. Called with (dict "svc" $svc "root" $).
  MANAGEMENT_ADDRESS=0.0.0.0: the services bind the actuator port to ${MANAGEMENT_ADDRESS:127.0.0.1} = loopback
  only on a laptop. In a pod, the kubelet's probes and Prometheus come from OUTSIDE the container (pod IP), so the
  management port must listen on all interfaces. A value in services.<name>.env wins (it is rendered instead).
*/}}
{{- define "pulse.springEnv" -}}
{{- if .svc.managementPort -}}
{{- if not (hasKey (.svc.env | default dict) "MANAGEMENT_ADDRESS") }}
MANAGEMENT_ADDRESS: "0.0.0.0"
{{- end }}
{{- include "pulse.observabilityEnv" . }}
{{- end -}}
{{- end }}
