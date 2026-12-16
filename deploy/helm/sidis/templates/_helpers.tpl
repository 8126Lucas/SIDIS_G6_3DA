{{/* Nome da imagem: se vazia usa image.tag (necessário para o canary) */}}
{{- define "sidis.image" -}}
{{- $tag := default .root.Values.image.tag .tag -}}
{{- if .root.Values.image.registry -}}
{{ .root.Values.image.registry }}/{{ .name }}:{{ $tag }}
{{- else -}}
{{ .name }}:{{ $tag }}
{{- end -}}
{{- end -}}

{{/* Nós Redis de um serviço: redis-<nome>-<i>.redis-<nome>-headless:6379 */}}
{{- define "sidis.redisNodes" -}}
{{- $name := .name -}}
{{- $list := list -}}
{{- range $i := until (int .root.Values.redis.nodes) -}}
{{- $list = append $list (printf "redis-%s-%d.redis-%s-headless:6379" $name $i $name) -}}
{{- end -}}
{{- join "," $list -}}
{{- end -}}

{{/*
Retorna as Sentinels para os Redis.
*/}}
{{- define "sidis.redisSentinelNodes" -}}
{{- $namespace := .root.Release.Namespace -}}
{{- $name := .name -}}
{{- $sentinelName := printf "redis-ha-%s-sentinel" $name -}}
{{- $headlessName := printf "%s-headless" $sentinelName -}}
{{- $replicas := int (default 3 .root.Values.redis.sentinel.replicas) -}}
{{- $nodes := list -}}
{{- range $i := until $replicas -}}
  {{- $nodes = append $nodes (printf "%s-%d.%s.%s.svc.cluster.local:26379" $sentinelName $i $headlessName $namespace) -}}
{{- end -}}
{{- join "," $nodes -}}
{{- end -}}