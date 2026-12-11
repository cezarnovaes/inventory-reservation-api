# ADR 001: Reservar com um UPDATE condicional atômico

**Status:** aceita

## Contexto

O defeito que o desafio descreve (vender mais do que existe) é um *lost update*: duas requisições leem o mesmo
estoque, as duas acham que tem, as duas gravam. Precisamos de uma forma de verificar e reservar que seja correta com
qualquer número de requisições simultâneas e qualquer número de instâncias da aplicação.

## Alternativas

| Opção | Como funciona | Problema |
|---|---|---|
| Ler → checar no Java → gravar | `SELECT`, `if (available >= q)`, `UPDATE SET reserved = valorLido + q` | **É o bug.** Verificado: com 10 threads e 5 unidades, aceitou 10 reservas em 20 de 20 execuções. |
| `synchronized` / lock em memória | Só uma thread por vez no Java | Só vale dentro de uma JVM; a segunda instância ignora o lock. |
| `SELECT ... FOR UPDATE` (lock pessimista) | Trava a linha, lê, checa no Java, grava, commit | Correto, mas o lock fica preso durante a ida e volta ao Java (2 comandos + lógica). Mais tempo travado = menos vazão. |
| Lock otimista (`@Version`) | Grava `WHERE version = :lida`; se 0 linhas, tenta de novo | Correto, mas sob disputa forte (promoção!) quase todo mundo perde e refaz: tempestade de retries. Bom para pouca disputa, ruim aqui. |
| Isolamento `SERIALIZABLE` | O banco aborta transações que conflitam | Correto, mas exige retry em toda falha de serialização e custa mais em todo o banco. |
| Redis `DECRBY` / script Lua | Contador atômico em memória | Rápido, mas cria dois lugares com "a verdade" sobre o estoque e uma peça a mais para operar. Exagero para o problema. |
| **`UPDATE ... SET reserved = reserved + q WHERE id = ? AND on_hand - reserved >= q`** | Checagem e escrita no mesmo comando | — |

## Decisão

Usar o UPDATE condicional. Se ele afeta 1 linha, a reserva foi feita; se afeta 0, faltou estoque (ou o produto não
existe, o que é verificado em seguida só para escolher a mensagem de erro).

Por que é correto: no PostgreSQL, um UPDATE trava a linha que vai alterar. Quem chega depois espera. Quando a primeira
transação termina, o PostgreSQL **reavalia o `WHERE` da que estava esperando contra a versão nova da linha** (é o
comportamento do nível READ COMMITTED para UPDATE). Então a sexta requisição vê `on_hand - reserved = 0` e não altera
nada. Não importa quantas instâncias da aplicação existam: a fila é na linha do banco.

Rede de proteção: `CHECK (reserved >= 0 AND reserved <= on_hand)` e `CHECK (on_hand >= 0)`. Mesmo um bug futuro que
tente estourar o estoque é recusado pelo banco.

## Consequências

- (+) Um comando, uma ida ao banco, lock segurado por microssegundos, sem retry, sem peça extra.
- (+) Funciona com N instâncias.
- (−) Todas as reservas de um mesmo produto passam pela mesma linha (*hot row*). Para um produto extremamente disputado
  a vazão tem teto. Saídas documentadas no guia (estoque em baldes, Redis, fila por produto).
- (−) `lock_timeout = 5s` evita que requisições fiquem penduradas atrás de um lock preso; nesse caso a resposta é
  503 `STOCK_BUSY` com `Retry-After`.
