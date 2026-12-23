{{/* Author: Animesh Kumar Dubey */}}
{{/*
A Deployment (or a StatefulSet) with its Service, autoscaler and disruption budget. Call with a dict:
root, component, image, env (rendered), and optionally command, ports (name: number), probe (path and
port), account (api or models), stable, user, volumes and mounts.
*/}}
{{- define "treasury.workload" -}}
{{- $v := .root.Values }}
{{- $spec := index $v.components .component | default dict }}
{{- $account := index $v.serviceAccounts (.account | default "none") | default dict }}
apiVersion: apps/v1
kind: {{ ternary "StatefulSet" "Deployment" (.stable | default false) }}
metadata:
  {{- include "treasury.metadata" . | nindent 2 }}
spec:
  {{- if not $spec.autoscaling }}
  replicas: {{ ternary 1 $spec.replicas (kindIs "invalid" $spec.replicas) }}
  {{- end }}
  {{- if .stable }}
  serviceName: {{ include "treasury.name" .root }}-{{ .component }}
  # All at once: the pods share the work through the database and need no order.
  podManagementPolicy: Parallel
  {{- end }}
  selector:
    matchLabels:
      {{- include "treasury.selector" . | nindent 6 }}
  template:
    metadata:
      labels:
        {{- include "treasury.labels" . | nindent 8 }}
        {{- with $account.podLabels }}
        {{- toYaml . | nindent 8 }}
        {{- end }}
    spec:
      {{- with $account.name }}
      serviceAccountName: {{ . }}
      {{- end }}
      {{- include "treasury.pod" (dict "root" .root "user" .user "spec" $spec) | nindent 6 }}
      # Longer than one step of any of the services takes.
      terminationGracePeriodSeconds: 45
      topologySpreadConstraints:
        - maxSkew: 1
          topologyKey: topology.kubernetes.io/zone
          whenUnsatisfiable: ScheduleAnyway
          labelSelector:
            matchLabels:
              {{- include "treasury.selector" . | nindent 14 }}
      containers:
        - name: {{ .component }}
          {{- include "treasury.image" . | nindent 10 }}
          {{- with .command }}
          command: {{ toJson . }}
          {{- end }}
          {{- with .ports }}
          ports:
            {{- range $name, $port := . }}
            - {name: {{ $name }}, containerPort: {{ $port }}}
            {{- end }}
          {{- end }}
          env:
            {{- .env | trim | nindent 12 }}
            {{- with $spec.extraEnv }}
            {{- toYaml . | nindent 12 }}
            {{- end }}
          {{- with .probe }}
          startupProbe:
            httpGet: {path: {{ .alive }}, port: {{ .port }}}
            periodSeconds: 5
            failureThreshold: 60
          livenessProbe:
            httpGet: {path: {{ .alive }}, port: {{ .port }}}
            periodSeconds: 10
            timeoutSeconds: 3
          readinessProbe:
            httpGet: {path: {{ .ready }}, port: {{ .port }}}
            periodSeconds: 5
            timeoutSeconds: 3
          {{- end }}
          resources:
            {{- toYaml ($spec.resources | default (dict "requests" (dict "cpu" "50m" "memory" "128Mi") "limits" (dict "memory" "512Mi"))) | nindent 12 }}
          securityContext:
            {{- toYaml $v.containerSecurityContext | nindent 12 }}
          volumeMounts:
            - {name: tmp, mountPath: /tmp}
            {{- with .mounts }}
            {{- toYaml . | nindent 12 }}
            {{- end }}
      volumes:
        # The root file system is read-only.
        - {name: tmp, emptyDir: {sizeLimit: 512Mi}}
        {{- with .volumes }}
        {{- toYaml . | nindent 8 }}
        {{- end }}
{{- if .ports }}
---
apiVersion: v1
kind: Service
metadata:
  {{- include "treasury.metadata" . | nindent 2 }}
spec:
  selector:
    {{- include "treasury.selector" . | nindent 4 }}
  ports:
    {{- range $name, $port := .ports }}
    - {name: {{ $name }}, port: {{ $port }}, targetPort: {{ $name }}}
    {{- end }}
{{- end }}
{{- with $spec.autoscaling }}
---
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata:
  {{- include "treasury.metadata" $ | nindent 2 }}
spec:
  scaleTargetRef: {apiVersion: apps/v1, kind: {{ ternary "StatefulSet" "Deployment" ($.stable | default false) }}, name: {{ include "treasury.name" $.root }}-{{ $.component }}}
  minReplicas: {{ .min }}
  maxReplicas: {{ .max }}
  metrics:
    - type: Resource
      resource: {name: cpu, target: {type: Utilization, averageUtilization: {{ .cpu | default 70 }}}}
{{- end }}
{{- if or $spec.autoscaling (gt (int $spec.replicas) 1) }}
---
apiVersion: policy/v1
kind: PodDisruptionBudget
metadata:
  {{- include "treasury.metadata" . | nindent 2 }}
spec:
  maxUnavailable: 1
  selector:
    matchLabels:
      {{- include "treasury.selector" . | nindent 6 }}
{{- end }}
{{- end }}

{{- define "treasury.image" -}}
{{- $i := .root.Values.images -}}
image: {{ printf "%s%s:%s" (ternary (printf "%s/" $i.registry) "" (ne $i.registry "")) .image ($i.tag | default .root.Chart.AppVersion) | quote }}
imagePullPolicy: {{ $i.pullPolicy }}
{{- end }}

{{/* What every pod has in common, the job included. */}}
{{- define "treasury.pod" -}}
automountServiceAccountToken: false
# Variables like REDIS_PORT for every Service would only confuse the programs.
enableServiceLinks: false
{{- with .root.Values.imagePullSecrets }}
imagePullSecrets:
  {{- toYaml . | nindent 2 }}
{{- end }}
securityContext:
  {{- $security := deepCopy .root.Values.podSecurityContext }}
  {{- with .user }}{{ $security = merge (dict "runAsUser" . "runAsGroup" . "fsGroup" .) $security }}{{ end }}
  {{- toYaml $security | nindent 2 }}
{{- range $key := list "nodeSelector" "tolerations" }}
{{- with index $.spec $key }}
{{ $key }}:
  {{- toYaml . | nindent 2 }}
{{- end }}
{{- end }}
{{- end }}
