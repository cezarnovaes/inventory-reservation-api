#!/usr/bin/env bash
# Cenário de validação do desafio, contra a aplicação rodando (docker compose up):
# 10 clientes tentam reservar 1 unidade ao mesmo tempo; o produto tem 5. Só 5 podem conseguir.
#
#   ./scripts/validate-scenario.sh                 (usa http://localhost:8080)
#   BASE_URL=http://localhost:8090 ./scripts/validate-scenario.sh
set -euo pipefail

BASE_URL="${BASE_URL:-http://localhost:8080}"
CLIENTS="${CLIENTS:-10}"
STOCK="${STOCK:-5}"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT

json_field() { sed -n "s/.*\"$1\":\"\{0,1\}\([^\",}]*\).*/\1/p"; }

product=$(curl -sf -X POST "$BASE_URL/products" -H 'Content-Type: application/json' \
  -d "{\"sku\":\"PROMO-$RANDOM$RANDOM\",\"name\":\"Produto da promocao\",\"initialQuantity\":$STOCK}" | json_field id)
echo "Produto $product criado com $STOCK unidades. Disparando $CLIENTS reservas simultâneas..."

# Cada curl roda em segundo plano; o "wait" espera todos. Cada um grava o status HTTP num arquivo.
for i in $(seq 1 "$CLIENTS"); do
  curl -s -o "$OUT/body-$i" -w '%{http_code}' -X POST "$BASE_URL/reservations" \
    -H 'Content-Type: application/json' \
    -d "{\"productId\":\"$product\",\"quantity\":1}" > "$OUT/status-$i" &
done
wait

created=$(cat "$OUT"/status-* | grep -o 201 | wc -l | tr -d ' ')
rejected=$(cat "$OUT"/status-* | grep -o 409 | wc -l | tr -d ' ')
echo "201 Created:  $created"
echo "409 Conflict: $rejected (INSUFFICIENT_STOCK)"
echo "Produto agora: $(curl -sf "$BASE_URL/products/$product")"

if [ "$created" -eq "$STOCK" ] && [ "$rejected" -eq $((CLIENTS - STOCK)) ]; then
  echo "OK: exatamente $STOCK reservas, nenhuma unidade vendida a mais."
else
  echo "FALHOU: esperava $STOCK reservas e $((CLIENTS - STOCK)) recusas." >&2
  exit 1
fi
