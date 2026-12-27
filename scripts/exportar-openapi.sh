#!/usr/bin/env bash
# Exporta a especificação OpenAPI 3 de cada API externa, a partir dos serviços em execução
# (perfil test, HTTP). Resultado: docs/openapi/<serviço>.json
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p docs/openapi

for entry in aircraft:8081 airport:8091 flight:8111 maintenance:8121 route:8131; do
  name="${entry%:*}-service"; port="${entry#*:}"
  curl -sSf "http://localhost:$port/api/docs" -o "docs/openapi/$name.json"
  python3 - "docs/openapi/$name.json" "$name" << 'PY'
import json, sys
path, name = sys.argv[1], sys.argv[2]
spec = json.load(open(path, encoding='utf-8'))
assert spec['openapi'].startswith('3.') and spec['paths'], f'{name}: especificação inválida ou vazia'
spec['info'] = {'title': name, 'version': '1.0.0'}
spec['servers'] = [{'url': 'https://localhost:8443', 'description': 'API Gateway'}]
spec.setdefault('components', {})['securitySchemes'] = {
    'bearerAuth': {'type': 'http', 'scheme': 'bearer', 'bearerFormat': 'JWT'}}
spec['security'] = [{'bearerAuth': []}]
json.dump(spec, open(path, 'w', encoding='utf-8'), indent=2, ensure_ascii=False, sort_keys=True)
print(f'{name}: {len(spec["paths"])} caminhos')
PY
done
