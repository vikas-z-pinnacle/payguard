{{- define "payguard.labels" -}}
app.kubernetes.io/part-of: payguard
app.kubernetes.io/managed-by: {{ .root.Release.Service }}
app.kubernetes.io/instance: {{ .root.Release.Name }}
app.kubernetes.io/version: {{ .root.Values.image.tag | default .root.Chart.AppVersion | quote }}
helm.sh/chart: {{ printf "%s-%s" .root.Chart.Name .root.Chart.Version }}
{{ include "payguard.selector" . }}
{{- end }}

{{- define "payguard.selector" -}}
app.kubernetes.io/name: {{ .name }}
{{- end }}

{{- define "payguard.image" -}}
{{- $tag := .svc.imageTag | default .root.Values.image.tag | default .root.Chart.AppVersion -}}
{{- printf "%s/%s:%s" .root.Values.image.registry .name $tag -}}
{{- end }}
