{{/* Nome da imagem: <registry>/<nome>:<tag> ou <nome>:<tag> (local) */}}
{{- define "sidis.image" -}}
{{- if .root.Values.image.registry -}}
{{ .root.Values.image.registry }}/{{ .name }}:{{ .root.Values.image.tag }}
{{- else -}}
{{ .name }}:{{ .root.Values.image.tag }}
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
