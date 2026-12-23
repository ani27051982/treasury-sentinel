{{/* Author: Animesh Kumar Dubey */}}
{{- define "treasury.name" -}}
{{- if .Values.fullnameOverride }}{{ .Values.fullnameOverride }}
{{- else if contains .Chart.Name .Release.Name }}{{ .Release.Name }}
{{- else }}{{ printf "%s-%s" .Release.Name .Chart.Name | trunc 40 | trimSuffix "-" }}{{ end }}
{{- end }}

{{- define "treasury.secret" -}}
{{- .Values.secrets.existingSecret | default (printf "%s-secrets" (include "treasury.name" .)) }}
{{- end }}

{{/* Call with (dict "root" $ "component" "gateway"). Without a component: for the whole release. */}}
{{- define "treasury.selector" -}}
app.kubernetes.io/name: {{ .root.Chart.Name }}
app.kubernetes.io/instance: {{ .root.Release.Name }}
{{- with .component }}
app.kubernetes.io/component: {{ . }}
{{- end }}
{{- end }}

{{- define "treasury.labels" -}}
{{ include "treasury.selector" . }}
app.kubernetes.io/version: {{ .root.Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .root.Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .root.Chart.Name .root.Chart.Version }}
{{- end }}

{{/* metadata of an object. Call with (dict "root" $ "component" "gateway"), or with "suffix". */}}
{{- define "treasury.metadata" -}}
name: {{ include "treasury.name" .root }}{{ with .component | default .suffix }}-{{ . }}{{ end }}
labels:
  {{- include "treasury.labels" . | nindent 2 }}
{{- end }}

{{- define "treasury.url" -}}
http://{{ include "treasury.name" .root }}-{{ .component }}:{{ .port }}
{{- end }}

{{- define "treasury.fromSecret" -}}
{{- range $key := .keys }}
- name: {{ $key }}
  valueFrom: {secretKeyRef: {name: {{ include "treasury.secret" $.root }}, key: {{ $key }}}}
{{- end }}
{{- end }}

{{- define "treasury.realm" -}}
{{- .Values.config.oidc.internalUri | default .Values.config.oidc.issuerUri | trimSuffix "/" }}
{{- end }}

{{/* --- Environment ----------------------------------------------------------------------- */}}

{{- define "treasury.env.common" -}}
{{- $c := .Values.config }}
{{- with $c.otelEndpoint }}
- {name: OTEL_ENABLED, value: "true"}
- {name: OTEL_LOGS_ENABLED, value: "true"}
- {name: OTEL_EXPORTER_OTLP_ENDPOINT, value: {{ . | quote }}}
{{- end }}
{{- if $c.redis.fromSecret }}
{{- include "treasury.fromSecret" (dict "root" . "keys" (list "REDIS_URL")) }}
{{- else }}
- {name: REDIS_URL, value: {{ $c.redis.url | quote }}}
{{- end }}
- {name: OIDC_ISSUER_URI, value: {{ $c.oidc.issuerUri | quote }}}
- {name: OIDC_JWK_SET_URI, value: "{{ include "treasury.realm" . }}/protocol/openid-connect/certs"}
{{- end }}

{{- define "treasury.env.kafka" -}}
{{- $k := .Values.config.kafka }}
- {name: KAFKA_BOOTSTRAP_SERVERS, value: {{ $k.bootstrapServers | quote }}}
- {name: KAFKA_SECURITY_PROTOCOL, value: {{ $k.securityProtocol | quote }}}
{{- end }}

{{/* The Java client signs in with the libraries in the API's image. */}}
{{- define "treasury.env.kafkaJava" -}}
{{- $k := .Values.config.kafka }}
{{- if hasPrefix "SASL" $k.securityProtocol }}
{{- if eq $k.mechanism "AWS_MSK_IAM" }}
- {name: SPRING_KAFKA_PROPERTIES_SASL_MECHANISM, value: AWS_MSK_IAM}
- {name: SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG, value: software.amazon.msk.auth.iam.IAMLoginModule required;}
- {name: SPRING_KAFKA_PROPERTIES_SASL_CLIENT_CALLBACK_HANDLER_CLASS, value: software.amazon.msk.auth.iam.IAMClientCallbackHandler}
{{- else if eq $k.mechanism "GCP_IAM" }}
- {name: SPRING_KAFKA_PROPERTIES_SASL_MECHANISM, value: OAUTHBEARER}
- {name: SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG, value: org.apache.kafka.common.security.oauthbearer.OAuthBearerLoginModule required;}
- {name: SPRING_KAFKA_PROPERTIES_SASL_LOGIN_CALLBACK_HANDLER_CLASS, value: com.google.cloud.hosted.kafka.auth.GcpLoginCallbackHandler}
{{- else }}
- {name: SPRING_KAFKA_PROPERTIES_SASL_MECHANISM, value: {{ $k.mechanism | quote }}}
- name: SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG
  valueFrom: {secretKeyRef: {name: {{ include "treasury.secret" . }}, key: KAFKA_SASL_JAAS_CONFIG}}
{{- end }}
{{- end }}
{{- end }}

{{- define "treasury.env.kafkaPython" -}}
{{- $k := .Values.config.kafka }}
{{- if hasPrefix "SASL" $k.securityProtocol }}
- {name: KAFKA_SASL_MECHANISM, value: {{ $k.mechanism | quote }}}
{{- if not (has $k.mechanism (list "AWS_MSK_IAM" "GCP_IAM")) }}
{{- include "treasury.fromSecret" (dict "root" . "keys" (list "KAFKA_SASL_USERNAME" "KAFKA_SASL_PASSWORD")) }}
{{- end }}
{{- if eq $k.mechanism "AWS_MSK_IAM" }}
- {name: AWS_REGION, value: {{ .Values.config.audit.region | quote }}}
{{- end }}
{{- end }}
{{- end }}

{{- define "treasury.env.gateway" -}}
{{ include "treasury.env.common" . | trim }}
- {name: API_URL, value: {{ include "treasury.url" (dict "root" . "component" "treasury-api" "port" 8080) }}}
- {name: CONSOLE_URL, value: {{ include "treasury.url" (dict "root" . "component" "console" "port" 8080) }}}
- {name: TRUSTED_PROXIES, value: {{ .Values.trustedProxies | quote }}}
{{- range $what, $limit := .Values.limits }}
- {name: LIMIT_{{ upper $what }}_RATE, value: {{ $limit.rate | quote }}}
- {name: LIMIT_{{ upper $what }}_BURST, value: {{ $limit.burst | quote }}}
{{- end }}
{{- end }}

{{- define "treasury.env.treasury-api" -}}
{{- $c := .Values.config }}
{{ include "treasury.env.common" . | trim }}
{{ include "treasury.env.kafka" . | trim }}
{{- include "treasury.env.kafkaJava" . }}
- {name: JDBC_DATABASE_URL, value: "jdbc:postgresql://{{ $c.database.host }}:{{ $c.database.port }}/{{ $c.database.name }}?sslmode={{ $c.database.sslMode }}"}
- {name: DATABASE_USER, value: {{ $c.database.user | quote }}}
- {name: DATABASE_POOL_SIZE, value: {{ $c.database.poolSize | quote }}}
- {name: OIDC_TOKEN_URI, value: "{{ include "treasury.realm" . }}/protocol/openid-connect/token"}
- {name: RISK_SERVICE_URL, value: {{ include "treasury.url" (dict "root" . "component" "risk-service" "port" 8000) }}}
- {name: RISK_SERVICE_CLIENT_REGISTRATION, value: risk-service}
- {name: FEEDS_ENABLED, value: "true"}
- {name: RAIL_URL, value: {{ ternary (include "treasury.url" (dict "root" . "component" "rail" "port" 8091)) $c.railUrl .Values.demo.enabled | required "config.railUrl is needed" | quote }}}
# The same name after a restart, so that a pod continues its own commands to the rail.
- name: SAGA_EXECUTOR_ID
  valueFrom: {fieldRef: {fieldPath: metadata.name}}
- {name: AUDIT_ARCHIVE_ENABLED, value: {{ $c.audit.enabled | quote }}}
- {name: AUDIT_STORAGE, value: {{ $c.audit.storage | quote }}}
- {name: AUDIT_BUCKET, value: {{ $c.audit.bucket | quote }}}
- {name: AUDIT_S3_ENDPOINT, value: {{ $c.audit.endpoint | quote }}}
- {name: AUDIT_S3_REGION, value: {{ $c.audit.region | quote }}}
- {name: AUDIT_S3_PATH_STYLE, value: {{ $c.audit.pathStyle | quote }}}
- {name: AUDIT_KEEP_FOR, value: {{ $c.audit.keepFor | quote }}}
{{- include "treasury.fromSecret" (dict "root" . "keys" (concat
  (list "DATABASE_PASSWORD" "SERVICE_CLIENT_SECRET" "RAIL_SIGNING_SECRET" "ACCOUNT_KEY_SECRET")
  (ternary (list "AWS_ACCESS_KEY_ID" "AWS_SECRET_ACCESS_KEY") list $c.audit.keysFromSecret))) }}
{{- end }}

{{- define "treasury.env.console" -}}
- {name: OIDC_URL, value: {{ .Values.config.oidc.publicUrl | quote }}}
{{- end }}

{{/* The risk service and the workers use the same stores. */}}
{{- define "treasury.env.models" -}}
{{- $c := .Values.config }}
{{ include "treasury.env.common" . | trim }}
{{ include "treasury.env.kafka" . | trim }}
{{- include "treasury.env.kafkaPython" . }}
{{- include "treasury.fromSecret" (dict "root" . "keys" (list "DATABASE_PASSWORD" "SNOWFLAKE_PASSWORD")) }}
- {name: DATABASE_URL, value: "postgresql://{{ $c.database.user }}:$(DATABASE_PASSWORD)@{{ $c.database.host }}:{{ $c.database.port }}/{{ $c.database.name }}?sslmode={{ $c.database.sslMode }}"}
- {name: VECTOR_STORE, value: {{ $c.vectorStore.kind | quote }}}
{{- if eq $c.vectorStore.kind "pinecone" }}
- {name: PINECONE_INDEX, value: {{ required "config.vectorStore.pineconeIndex is needed" $c.vectorStore.pineconeIndex | quote }}}
{{- include "treasury.fromSecret" (dict "root" . "keys" (list "PINECONE_API_KEY")) }}
{{- end }}
{{- $snow := ternary (merge (dict "account" "local" "user" "local" "host" (printf "%s-warehouse" (include "treasury.name" .)) "port" "8020" "protocol" "http") $c.snowflake) $c.snowflake .Values.demo.enabled }}
{{- range $key := list "account" "user" "database" "warehouse" "host" "port" "protocol" }}
{{- with index $snow $key }}
- {name: SNOWFLAKE_{{ upper $key }}, value: {{ . | quote }}}
{{- end }}
{{- end }}
{{- end }}
