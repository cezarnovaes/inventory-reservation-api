# ADR 003: Expiração híbrida (expirador agendado + expiração na hora)

**Status:** aceita

## Contexto

Reservas não confirmadas precisam devolver as unidades sozinhas. Duas perguntas: *quem* detecta que venceu, e
*quando* as unidades voltam.

## Alternativas

| Opção | Problema |
|---|---|
| Só job agendado | Entre o vencimento e a próxima rodada do job, as unidades continuam presas: um cliente pode ouvir "sem estoque" com estoque sobrando. |
| Só preguiçosa (calcular disponível descontando reservas vencidas em toda leitura) | Disponível vira `on_hand - SUM(reservas pendentes não vencidas)`: uma agregação em toda reserva, e o lock deixa de ser numa linha só. |
| TTL do Redis / fila com atraso (delay queue) | Infra extra; e o evento de expiração ainda precisa atualizar o banco com segurança. |

## Decisão

Três caminhos, todos usando **a mesma transição condicional** (`UPDATE reservation SET status = 'EXPIRED' WHERE
id = ? AND status = 'PENDING' AND expires_at <= :agora`), seguida de `reserved = reserved - q` na mesma transação:

1. **Expirador agendado** (`ExpirationSweeper`, a cada 5 s, lotes de 500, cada reserva em sua transação curta): garante
   que as unidades voltem mesmo que ninguém mais olhe para aquele produto.
2. **Na hora, quando falta estoque**: antes de responder 409, `reserve()` expira as vencidas *daquele produto* e tenta
   mais uma vez. Uma reserva morta nunca impede uma venda.
3. **Na hora, ao consultar ou confirmar**: `GET /reservations/{id}` e `confirm` expiram a reserva se já venceu. O status
   lido é sempre verdadeiro, e confirmar uma reserva vencida é recusado (`RESERVATION_EXPIRED`).

## Por que é seguro rodar os três ao mesmo tempo (e em várias instâncias)

A transição só acontece se a reserva ainda estiver `PENDING`. Se dois caminhos tentarem expirar a mesma reserva, o
segundo espera o lock da linha, o PostgreSQL reavalia o `WHERE`, vê `EXPIRED` e atualiza 0 linhas; como a devolução
das unidades só roda quando a transição afetou 1 linha, as unidades voltam **uma vez só**. Isso é testado com três
expiradores em paralelo (`parallelSweepersReleaseEachReservationOnce`).

A mesma lógica resolve a corrida **confirmar × expirar**: a confirmação exige `expires_at > :agora`, a expiração exige
`expires_at <= :agora`, e ambas exigem `PENDING`. Só uma pode vencer.

## Consequências

- (+) Nenhuma infraestrutura extra; correção garantida pelo banco.
- (+) Cada reserva expira numa transação própria: um lote grande nunca segura locks de muitos produtos ao mesmo tempo.
- (−) Até ~5 s de atraso para quem só consulta o produto (`GET /products/{id}` ainda mostra as unidades como reservadas).
- (−) Com várias instâncias, todas varrem a mesma lista: trabalho repetido (inofensivo). Melhoria: `FOR UPDATE SKIP
  LOCKED` ou uma instância líder.
