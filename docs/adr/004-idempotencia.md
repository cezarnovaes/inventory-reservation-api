# ADR 004: Idempotência com o header Idempotency-Key

**Status:** aceita

## Contexto

O cliente faz `POST /reservations`, a reserva é criada, mas a resposta se perde (timeout, rede móvel). O cliente
tenta de novo. Sem proteção, nasce uma segunda reserva e o dobro de unidades fica preso, justamente na promoção.

## Decisão

- Header **opcional** `Idempotency-Key` (1 a 100 caracteres ASCII visíveis), padrão usado por Stripe e por um draft
  da IETF.
- A chave é gravada na própria reserva, com `UNIQUE`, junto de uma "impressão digital" do pedido
  (`productId:quantity`).
- Mesma chave + mesmo pedido → **200** com a reserva original (no status atual dela) e header
  `Idempotent-Replayed: true`. A primeira resposta foi **201**.
- Mesma chave + pedido diferente → **422 `IDEMPOTENCY_KEY_REUSED`** (provável bug no cliente; melhor avisar do que
  devolver algo que ele não pediu).

## Corrida: dois retries com a mesma chave ao mesmo tempo

Os dois procuram a chave, não acham, os dois tentam reservar. O segundo `INSERT` bate na `UNIQUE` e falha. Como o
`UPDATE` do estoque e o `INSERT` estão **na mesma transação**, o rollback desfaz também o `reserved + q` do segundo.
Ele então lê a reserva do primeiro e responde 200 com ela. Testado com 10 requisições simultâneas com a mesma chave:
uma reserva, um 201, nove 200, `reserved` = quantidade de uma reserva só.

Confirmar e cancelar são idempotentes por natureza: repetir devolve 200 com o mesmo estado, sem efeito colateral.

## Consequências

- (+) Retry seguro sem tabela nem infraestrutura extra.
- (−) A chave nunca expira (numa operação real: apagar ou anular chaves com mais de 24 h).
- (−) Só a criação de reserva aceita a chave; criação de produto já é protegida pelo SKU único.
