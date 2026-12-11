# Guia de estudo: Inventory Reservation API

Este guia explica o projeto **do zero**, na ordem em que faz sentido aprender: primeiro o problema, depois a ideia
central, depois cada peça, e no fim as respostas que você vai precisar dar numa entrevista. Se você ler só uma coisa,
leia as seções 2, 3, 5 e 13.

---

## Sumário

1. [Como usar este guia](#1-como-usar-este-guia)
2. [O problema: como um e-commerce vende o que não tem](#2-o-problema-como-um-e-commerce-vende-o-que-não-tem)
3. [A solução em 2 minutos (o que falar primeiro)](#3-a-solução-em-2-minutos-o-que-falar-primeiro)
4. [Modelo de dados: por que dois contadores](#4-modelo-de-dados-por-que-dois-contadores)
5. [O coração: o UPDATE condicional e o que o PostgreSQL faz por baixo](#5-o-coração-o-update-condicional-e-o-que-o-postgresql-faz-por-baixo)
6. [Ciclo de vida da reserva e as corridas](#6-ciclo-de-vida-da-reserva-e-as-corridas)
7. [Expiração](#7-expiração)
8. [Idempotência](#8-idempotência)
9. [E com 100 vezes mais requisições?](#9-e-com-100-vezes-mais-requisições)
10. [Erros, validação e timeouts](#10-erros-validação-e-timeouts)
11. [Testes: como eu sei que funciona](#11-testes-como-eu-sei-que-funciona)
12. [Tour pelos arquivos](#12-tour-pelos-arquivos)
13. [Respostas para as questões de defesa](#13-respostas-para-as-questões-de-defesa)
14. [Perguntas que podem aparecer (e respostas)](#14-perguntas-que-podem-aparecer-e-respostas)
15. [Roteiro de demonstração ao vivo](#15-roteiro-de-demonstração-ao-vivo)
16. [Glossário](#16-glossário)

---

## 1. Como usar este guia

- **Primeira leitura (40 min):** seções 2 a 8. Você vai entender o que o sistema faz e por quê.
- **Segunda leitura, com o código aberto (1 h):** seção 12, abrindo cada arquivo citado. Leia os comentários do
  código: eles repetem o "porquê" no lugar onde a decisão foi tomada.
- **Antes da entrevista (30 min):** seções 13, 14 e 15. Treine falar as respostas em voz alta.
- **Prove para você mesmo:** rode `./mvnw verify` e `./scripts/validate-scenario.sh`. Depois faça o experimento da
  seção 11.3 (quebrar o código de propósito e ver o teste falhar). Nada fixa melhor do que isso.

---

## 2. O problema: como um e-commerce vende o que não tem

O enunciado diz: *"Um e-commerce vende mais unidades do que possui durante promoções."* Isso acontece por causa de um
padrão de código muito comum, que parece certo:

```java
Product p = repository.findById(id);          // 1. lê: estoque = 1
if (p.getStock() >= quantity) {               // 2. verifica no Java
    p.setStock(p.getStock() - quantity);      // 3. calcula
    repository.save(p);                       // 4. grava: estoque = 0
}
```

Com **uma** requisição por vez, funciona. Com duas ao mesmo tempo:

| Tempo | Requisição A | Requisição B | Estoque no banco |
|---|---|---|---|
| t1 | lê estoque = 1 | | 1 |
| t2 | | lê estoque = 1 | 1 |
| t3 | 1 >= 1? sim | | 1 |
| t4 | | 1 >= 1? sim | 1 |
| t5 | grava 0 | | 0 |
| t6 | | grava 0 | 0 |

**Duas vendas, uma unidade.** E o estoque nem ficou negativo: ficou 0, então ninguém percebe pelo número. A gravação
de A foi "perdida" (B sobrescreveu com um valor calculado a partir de um dado velho). Esse defeito se chama
**lost update** (atualização perdida), e é uma **condição de corrida** (*race condition*): o resultado depende da
ordem em que as threads rodam.

Em promoção o problema explode porque muita gente clica no mesmo produto no mesmo segundo, e a janela entre "ler" e
"gravar" (milissegundos) passa a ser atingida o tempo todo.

**Por que reserva temporária?** No checkout, o cliente precisa de alguns minutos para pagar. Se a unidade só fosse
descontada no pagamento, ele poderia pagar e descobrir que acabou. Se fosse descontada para sempre ao clicar em
"comprar", quem desiste prenderia estoque. A reserva temporária é o meio-termo: segura a unidade por 10 minutos;
pagou, confirma; desistiu ou sumiu, a unidade volta.

---

## 3. A solução em 2 minutos (o que falar primeiro)

> "Fiz uma API REST em Java 25 com Spring Boot e PostgreSQL. O estoque de cada produto tem dois números: `on_hand`,
> as unidades físicas, e `reserved`, as presas em reservas pendentes. O disponível é a diferença.
>
> A regra central é que **verificar e reservar acontecem num único comando SQL**:
> `UPDATE product SET reserved = reserved + q WHERE id = ? AND on_hand - reserved >= q`. Se afetou uma linha,
> reservou; se afetou zero, faltou estoque. O PostgreSQL trava a linha durante o UPDATE, então requisições simultâneas
> no mesmo produto viram uma fila, e cada uma reavalia a condição com o valor já atualizado. Isso funciona com
> quantas instâncias da aplicação houver, porque a fila é no banco. E o banco tem CHECK constraints que impedem
> estoque negativo mesmo se um bug tentar.
>
> A reserva tem quatro estados: PENDING, CONFIRMED, CANCELLED, EXPIRED. Só se sai de PENDING, e a saída também é um
> UPDATE condicional (`WHERE status = 'PENDING'`). Então se confirmar e cancelar chegarem juntos, só um vence, e as
> unidades nunca são devolvidas duas vezes.
>
> A expiração é híbrida: um job a cada 5 segundos devolve as unidades das reservas vencidas, e além disso, quando falta
> estoque ou alguém consulta uma reserva vencida, ela é expirada na hora.
>
> Tem idempotência por header `Idempotency-Key`, erros padronizados em RFC 9457, Swagger, métricas Prometheus, Docker
> Compose e CI. O cenário do desafio, 10 clientes e 5 unidades, é um teste automatizado contra PostgreSQL real,
> repetido 20 vezes, e eu verifiquei que ele **falha** se eu trocar o UPDATE atômico pela versão ingênua."

Decore a estrutura, não as palavras: **problema → dois contadores → UPDATE condicional → estados com transição
condicional → expiração híbrida → extras → prova**.

---

## 4. Modelo de dados: por que dois contadores

Arquivo: `src/main/resources/db/migration/V1__create_product_and_reservation.sql`

### Tabela `product`

| Coluna | Significado |
|---|---|
| `on_hand` | Unidades físicas ainda não vendidas |
| `reserved` | Quantas dessas estão presas em reservas `PENDING` |
| *(calculado)* `available` | `on_hand - reserved`: o que ainda pode ser reservado |

Restrições (`CHECK`):
- `on_hand >= 0`
- `reserved >= 0 AND reserved <= on_hand`, o que equivale a `available >= 0`.

### Tabela `reservation`

`id`, `product_id`, `quantity (> 0)`, `status`, `expires_at`, `idempotency_key (UNIQUE, opcional)`,
`request_fingerprint`, `created_at`, `updated_at`.

### Como cada operação mexe nos números

| Operação | `on_hand` | `reserved` | `available` | Por quê |
|---|---|---|---|---|
| Reservar q | = | +q | −q | A unidade continua no depósito, mas está prometida |
| Confirmar | −q | −q | = | Vendida: sai do depósito e deixa de estar "prometida" |
| Cancelar / Expirar | = | −q | +q | A promessa foi desfeita |
| Restock q | +q | = | +q | Chegou mercadoria |

Exemplo: produto com 10. Reserva de 3 → `10 / 3 / 7`. Confirma → `7 / 0 / 7`. Outra reserva de 2 expira → volta a
`7 / 0 / 7`.

### Por que não calcular o disponível com `SUM()`?

A alternativa seria não ter a coluna `reserved` e calcular
`on_hand - (SELECT SUM(quantity) FROM reservation WHERE status = 'PENDING' AND expires_at > now())`.
Problemas:

1. **Custa mais a cada reserva** (uma agregação em vez de ler uma linha).
2. **Fica difícil de travar corretamente.** A decisão depende de várias linhas da tabela de reservas, inclusive de
   linhas que *ainda não existem* (a reserva que outra requisição está inserindo agora). Para ficar correto, seria
   preciso travar a linha do produto de qualquer jeito (`SELECT ... FOR UPDATE`) ou usar `SERIALIZABLE`.

Com o contador, a decisão depende de **uma linha só**, e um UPDATE nela resolve tudo. O custo é manter dois números
coerentes, e isso é garantido por: (a) toda alteração de status e do contador acontece na mesma transação; (b) as
CHECKs; (c) testes que comparam os contadores com a soma das reservas depois de carga mista.

### Por que UUID (e por que `uuidv7()`)?

- IDs sequenciais (1, 2, 3) revelam quantos pedidos a loja tem e permitem "adivinhar" IDs de outros clientes.
- UUID v4 é aleatório: cada inserção cai num lugar aleatório do índice, o que o fragmenta.
- **UUID v7** (função nativa do PostgreSQL 18) começa com o horário: não é adivinhável, mas cresce em ordem, então o
  índice fica compacto como o de um sequencial.

### Índices

- `UNIQUE (sku)`, `UNIQUE (idempotency_key)`: além de acelerar a busca, **são regras**. Dois cadastros simultâneos com
  o mesmo SKU: o banco aceita um e recusa o outro. Fazer "SELECT para ver se existe, depois INSERT" tem a mesma
  corrida do estoque.
- `reservation (expires_at) WHERE status = 'PENDING'`: **índice parcial**. Guarda só reservas pendentes. Depois de um
  ano com milhões de reservas finalizadas, esse índice continua com poucos milhares de linhas, e o expirador continua
  rápido.
- `reservation (product_id, expires_at) WHERE status = 'PENDING'`: para "expirar as vencidas deste produto" quando
  falta estoque.

---

## 5. O coração: o UPDATE condicional e o que o PostgreSQL faz por baixo

Arquivo: `product/ProductRepository.java`, método `tryReserve`.

```sql
UPDATE product
   SET reserved = reserved + :q, updated_at = now()
 WHERE id = :id AND on_hand - reserved >= :q
```

O Java olha só o número de linhas afetadas: `1` = reservou, `0` = não havia estoque (ou o produto não existe).

### Por que isso é correto com 10 requisições simultâneas

Três fatos do PostgreSQL:

1. **UPDATE trava a linha** que altera (*row-level lock*), e o lock só é solto no fim da transação (COMMIT ou
   ROLLBACK). Outra transação que quiser alterar a mesma linha **espera**.
2. O nível de isolamento padrão é **READ COMMITTED**.
3. Em READ COMMITTED, quando um UPDATE esperou por outra transação e ela fez COMMIT, o PostgreSQL **reavalia o
   `WHERE` usando a versão nova da linha** antes de aplicar. Se não bate mais, aquela linha é pulada (0 linhas
   afetadas). (Nos bastidores isso se chama *EvalPlanQual*.)

Linha do tempo com 5 unidades e 10 clientes chegando juntos:

| Ordem na fila | O que acontece | `reserved` depois |
|---|---|---|
| 1º | trava a linha, `5 - 0 >= 1` ✔, grava, insere reserva, COMMIT, solta | 1 |
| 2º | estava esperando; reavalia com reserved=1: `5 - 1 >= 1` ✔ | 2 |
| 3º | `5 - 2 >= 1` ✔ | 3 |
| 4º | `5 - 3 >= 1` ✔ | 4 |
| 5º | `5 - 4 >= 1` ✔ | 5 |
| 6º a 10º | `5 - 5 >= 1` ✘ → 0 linhas → 409 `INSUFFICIENT_STOCK` | 5 |

Compare com o código ingênuo da seção 2: lá, a verificação usava um valor **lido antes** e guardado numa variável Java.
Aqui, a verificação é feita **pelo banco, sobre o valor atual, no momento da escrita**. Não existe "valor velho".

### Por que `reserved = reserved + :q` e não `reserved = :novoValor`

`reserved + :q` é **relativo**: soma ao que estiver lá no momento. `reserved = :novoValor` é **absoluto**: grava um
número calculado no Java a partir de uma leitura anterior, e é isso que perde atualizações. Todas as escritas de
estoque do projeto são relativas (reservar, liberar, consumir, restock).

### A transação da reserva

Arquivo: `reservation/ReservationService.java`, método `attempt`.

```
BEGIN
  UPDATE product ... (trava a linha do produto)
  INSERT INTO reservation ...
COMMIT  (solta a linha)
```

As duas coisas estão na mesma transação. Se o INSERT falhar (por exemplo, chave de idempotência duplicada), o ROLLBACK
desfaz também o `reserved + q`. Nunca existe unidade presa sem reserva correspondente, nem reserva sem unidade presa.

### Funciona com várias instâncias da aplicação?

Sim. Nada na correção depende de memória da JVM (`synchronized`, mapas, caches). A fila acontece na linha do banco,
que é compartilhada por todas as instâncias. `synchronized` só funcionaria com uma instância.

### Por que não as outras opções

| Opção | Funciona? | Por que não escolhi |
|---|---|---|
| `synchronized` no Java | Só com 1 instância | Escalar horizontalmente quebraria a regra |
| `SELECT ... FOR UPDATE` + lógica no Java + UPDATE | Sim | Mais idas ao banco com a linha travada; mais tempo de lock = menos vazão no produto disputado |
| `@Version` (lock otimista) | Sim | Em promoção quase todos perdem a disputa e precisam tentar de novo, várias vezes: tempestade de retries |
| `SERIALIZABLE` | Sim | Exige retry de falhas de serialização em todo lugar e custa mais para o banco inteiro |
| Redis `DECRBY` | Sim | Duas fontes de verdade (Redis e banco) e mais infraestrutura; boa opção só para escala muito maior |

Detalhes no [ADR 001](adr/001-update-condicional-atomico.md).

### E a rede de proteção?

Se alguém, no futuro, escrever um UPDATE errado, a CHECK `reserved <= on_hand` faz o banco recusar o comando. Isso é
testado diretamente (`ProductApiTest.databaseRefusesNegativeStockEvenIfCodeTried`). Regra importante no banco, e não
só no código: **o código pode ter bugs; a constraint vale para qualquer caminho**, inclusive um script SQL manual.

### Pode dar deadlock?

Deadlock é quando A espera algo que B segura e B espera algo que A segura. Aqui:

- **Reservar** trava só a linha do produto (o INSERT cria uma linha nova, que ninguém mais está esperando).
- **Confirmar / cancelar / expirar** travam a linha da reserva e **depois** a do produto. Sempre nessa ordem.
- **Restock** trava só o produto.

Ninguém trava o produto e depois espera uma reserva. Sem ciclo, sem deadlock. Por isso também o expirador processa
**uma reserva por transação**: um lote único travaria vários produtos numa ordem qualquer, e dois lotes em paralelo
poderiam se cruzar.

---

## 6. Ciclo de vida da reserva e as corridas

Arquivos: `ReservationStatus.java`, `ReservationRepository.leavePending`, `ReservationService.confirm/cancel`.

```
            confirm (antes de vencer)
  PENDING ───────────────────────────▶ CONFIRMED   (unidades saem do estoque)
     │  cancel (antes de vencer)
     ├───────────────────────────────▶ CANCELLED   (unidades voltam)
     │  venceu
     └───────────────────────────────▶ EXPIRED     (unidades voltam)
```

Todas as saídas de `PENDING` usam o mesmo SQL:

```sql
UPDATE reservation SET status = :target, updated_at = :now
 WHERE id = :id AND status = 'PENDING' AND <condição de tempo>
RETURNING ...
```

- Para confirmar/cancelar, a condição é `expires_at > :now` (ainda vale).
- Para expirar, é `expires_at <= :now` (já venceu).

E só **se essa linha foi atualizada** o código mexe no produto (`consume` ou `release`), na mesma transação.

É um **compare-and-set**: "mude para X, desde que ainda esteja em PENDING". Corridas possíveis e o resultado:

| Corrida | O que acontece | Testado em |
|---|---|---|
| Confirmar × Cancelar | O primeiro a travar a linha vence; o segundo reavalia, vê que não é mais PENDING, 0 linhas → 409 `RESERVATION_NOT_PENDING` | `confirmAndCancelRaceHasExactlyOneWinner` (10×) |
| Confirmar × Expirar | As condições de tempo são opostas e ambas exigem PENDING: só uma passa | `expiredReservationCannotBeConfirmed`, `oneSecondBeforeExpiryStillWorks` |
| Expirador × Expirador (2 instâncias) | Um expira e devolve; o outro atualiza 0 linhas e não devolve nada | `parallelSweepersReleaseEachReservationOnce` |
| Cancelar duas vezes | A segunda não acha PENDING; o código vê que já está CANCELLED e responde 200 sem mexer no estoque | `cancellingTwiceIsHarmlessAndDoesNotReturnUnitsTwice` |

### O que a API responde quando a transição não acontece

`confirm` e `cancel` tentam a transição. Se não acontecer, leem a reserva para descobrir o motivo:

| Estado atual | `confirm` responde | `cancel` responde |
|---|---|---|
| CONFIRMED | **200** (já estava; retry seguro) | 409 `RESERVATION_NOT_PENDING` |
| CANCELLED | 409 `RESERVATION_NOT_PENDING` | **200** (já estava) |
| EXPIRED | 409 `RESERVATION_EXPIRED` | 409 `RESERVATION_EXPIRED` |
| não existe | 404 `RESERVATION_NOT_FOUND` | 404 |

Por que repetir uma operação devolve 200: se o cliente confirmou, a resposta se perdeu e ele tenta de novo, ele quer
saber "está confirmada?", e a resposta certa é "sim". Isso torna confirmar e cancelar **idempotentes**.

### Por que confirmar no exato segundo da expiração falha

`expires_at > :now` é estrito. No instante `expires_at`, a reserva já é considerada vencida. A fronteira precisa ser de
um lado só; com `>=` em um e `<=` no outro, no instante exato as duas operações seriam válidas.

---

## 7. Expiração

Arquivos: `ExpirationSweeper.java`, `ReservationService.expireOverdue/get/reserve`, [ADR 003](adr/003-expiracao-hibrida.md).

Três caminhos, **o mesmo SQL de transição** em todos:

1. **Expirador agendado** (`@Scheduled`, a cada 5 s): busca até 500 reservas PENDING vencidas (as mais antigas
   primeiro, pelo índice parcial) e expira cada uma numa transação curta. Se o lote veio cheio, roda outro (até 20 por
   rodada, para não monopolizar o banco). Se o banco estiver fora, registra o erro e tenta na próxima rodada.
   *Garante* que as unidades voltem mesmo se ninguém mais olhar para o produto.
2. **Na hora, quando falta estoque:** antes de responder 409, `reserve()` expira as vencidas daquele produto e tenta mais
   uma vez. Sem isso, um cliente poderia ouvir "esgotado" por até 5 s com unidades presas em reservas mortas.
3. **Na hora, ao ler ou confirmar:** `GET /reservations/{id}` de uma reserva vencida a expira antes de responder.
   O status mostrado nunca é mentira.

**Por que o relógio é injetado (`Clock`)?** Para os testes poderem dizer "avance 10 minutos" (`MutableClock`) em vez de
esperar 10 minutos ou usar `sleep`. Todos os testes de expiração rodam em milissegundos e são determinísticos.

**Verificado na prática:** com TTL de 3 s na aplicação em Docker, a reserva venceu às 22:40:29.93 e o expirador
devolveu as unidades às 22:40:30.24, sem nenhuma requisição.

**Limite conhecido:** com várias instâncias, cada uma usa seu relógio. Uma diferença de 2 s entre servidores muda em 2 s
o momento exato da expiração. É aceitável para um TTL de 10 minutos; se não fosse, usaria `now()` do banco como
relógio único.

---

## 8. Idempotência

Arquivos: `ReservationController.reserve`, `ReservationService.reserve/replay`, [ADR 004](adr/004-idempotencia.md).

**Problema:** o cliente reserva, a reserva é criada, mas a resposta se perde (timeout). Ele tenta de novo. Sem
proteção, cria uma segunda reserva e prende o dobro de unidades.

**Solução:** o cliente manda um header `Idempotency-Key` (por exemplo, o ID do carrinho). A chave é gravada na reserva
com `UNIQUE`, junto de uma "impressão digital" do pedido (`productId:quantity`).

| Situação | Resposta |
|---|---|
| Chave nova | 201 Created, cria a reserva |
| Mesma chave, mesmo pedido | 200 OK + `Idempotent-Replayed: true`, devolve a **mesma** reserva (no status atual) |
| Mesma chave, pedido diferente | 422 `IDEMPOTENCY_KEY_REUSED` |
| Sem chave | Cada chamada cria uma reserva (comportamento normal) |

**A corrida difícil:** dois retries com a mesma chave chegam juntos. Os dois procuram a chave e não acham, e os dois
tentam reservar. O primeiro faz COMMIT. O segundo, no INSERT, bate na `UNIQUE` → `DuplicateKeyException` → ROLLBACK,
o que **desfaz também o `reserved + q` dele**. O código captura a exceção, lê a reserva do primeiro e responde 200.
Testado com 10 requisições simultâneas: uma reserva, um 201, nove 200.

**Por que 422 para chave reutilizada?** O pedido está bem formado (não é 400) e não é conflito de estado do recurso
(409); é um pedido que o servidor entende mas se recusa a processar por ser semanticamente inválido. É o que o draft
da IETF sobre `Idempotency-Key` recomenda.

---

## 9. E com 100 vezes mais requisições?

Resposta em camadas. Comece sempre por **"primeiro eu mediria"**: avaliadores gostam de ver que você não sai trocando
arquitetura no escuro.

**0. Medir.** Latência por endpoint (já existe `http.server.requests` no Actuator), taxa de `rejected` e de
`STOCK_BUSY`, tempo de espera por lock e consultas lentas no PostgreSQL (`pg_stat_statements`, `pg_locks`).
Teste de carga (k6) com o perfil real: muitos produtos diferentes ou todos no mesmo?

**1. Muitos produtos diferentes (carga espalhada):** o design atual escala bem, porque cada produto tem sua própria
linha e os locks não se cruzam.
- Mais instâncias da aplicação atrás de um load balancer: já funciona (correção no banco).
- Ajustar o pool de conexões; colocar um PgBouncer na frente se forem muitas instâncias.
- `GET /products/{id}` é a maior parte do tráfego numa promoção (todo mundo dá F5): cache de 1 a 2 s ou réplica de
  leitura. Pode mostrar um número levemente atrasado, porque **quem decide de verdade é o UPDATE**, não a tela.

**2. Um produto só muito disputado (*hot row*):** todas as reservas dele passam pela mesma linha, uma de cada vez.
O lock é segurado do UPDATE até o COMMIT (inclui o INSERT da reserva e a gravação no log do banco), então o teto é da
ordem de centenas a poucos milhares de reservas por segundo **por produto**, dependendo do disco. Opções, da mais
simples para a mais complexa:
- **Baldes de estoque:** dividir as unidades do produto em N linhas (`product_stock_bucket`). Cada reserva tenta um
  balde aleatório; se estiver vazio, tenta os outros. N filas em vez de uma. Custo: o disponível vira uma soma e, quando
  sobram poucas unidades, elas ficam espalhadas.
- **Redis com script Lua** (checar e decrementar atomicamente em memória), com a reserva persistida no banco de forma
  assíncrona. Muito mais rápido; custo: duas fontes de verdade e reconciliação.
- **Fila por produto** (Kafka particionado por `productId`): um consumidor processa as reservas de cada produto em
  sequência; o cliente recebe "pedido recebido" e o resultado depois. Custo: a API vira assíncrona.
- **Fila virtual na borda** (sala de espera antes da promoção): controla a entrada em vez de aguentar tudo.

**3. Expiração:** com muitas instâncias, todas varrem a mesma lista. Usar `SELECT ... FOR UPDATE SKIP LOCKED` para cada
instância pegar reservas diferentes, ou eleger uma instância (ShedLock). Expirar em lote com um só UPDATE, agrupando por
produto e ordenando por id (para não haver deadlock).

**4. Dados:** a tabela de reservas cresce para sempre. Particionar por mês e mover finalizadas antigas para histórico;
limpar chaves de idempotência com mais de 24 h.

---

## 10. Erros, validação e timeouts

Arquivos: `shared/ErrorCode.java`, `shared/BusinessException.java`, `shared/ApiExceptionHandler.java`.

**Formato único (RFC 9457, Problem Details)** para qualquer erro, inclusive os do próprio Spring (JSON malformado,
UUID inválido na URL):

```json
{ "title": "Estoque insuficiente", "status": 409,
  "detail": "Disponível: 0, pedido: 1", "code": "INSUFFICIENT_STOCK" }
```

O `code` é o contrato: o front-end decide pelo `code`, não pelo texto (que pode mudar ou ser traduzido) nem só pelo
status (há vários 409 diferentes).

| `code` | HTTP | Quando |
|---|---|---|
| `VALIDATION_FAILED` | 400 | Campo inválido; vem com a lista `errors` de **todos** os campos com problema |
| `MALFORMED_REQUEST` | 400 | JSON quebrado, UUID inválido no caminho |
| `PRODUCT_NOT_FOUND` / `RESERVATION_NOT_FOUND` | 404 | |
| `DUPLICATE_SKU` | 409 | SKU já existe |
| `INSUFFICIENT_STOCK` | 409 | Não há unidades suficientes |
| `RESERVATION_EXPIRED` | 409 | Tentou confirmar/cancelar reserva vencida |
| `RESERVATION_NOT_PENDING` | 409 | Confirmar uma cancelada, cancelar uma confirmada |
| `IDEMPOTENCY_KEY_REUSED` | 422 | Mesma chave, pedido diferente |
| `STOCK_BUSY` | 503 + `Retry-After: 1` | Esperou mais de 5 s por um lock |
| `INTERNAL_ERROR` | 500 | Qualquer coisa não prevista; detalhe só no log |

**Por que 409 para estoque insuficiente?** O pedido está correto; ele conflita com o **estado atual** do recurso
(estoque). Se o estado mudar (restock, cancelamento), o mesmo pedido passa. Isso é a definição de 409 Conflict.

**Validação em duas camadas:**
- No controller (Bean Validation): formato. SKU só com letras, números, `.`, `-`, `_`; quantidade positiva; tamanho
  máximo dos textos; tamanho e caracteres da `Idempotency-Key`.
- No serviço/banco: regras. Máximo de 100 por reserva (configurável), estoque, transições de estado, unicidade.

**Timeouts:** cada conexão abre com `SET lock_timeout = '5s'; SET statement_timeout = '10s'`. Sem isso, se uma
transação travasse a linha de um produto (um bug, uma consulta manual esquecida aberta), todas as requisições daquele
produto ficariam esperando, segurando conexões do pool, até a aplicação inteira parar. Com o timeout, elas desistem em
5 s e respondem **503 `STOCK_BUSY` com `Retry-After`**.

> Uma coisa que o teste revelou: o Spring **não** traduz o erro `55P03` (lock timeout) do PostgreSQL para uma exceção
> específica; ele chega como `UncategorizedSQLException`. A primeira versão respondia 500. O handler agora decide pelo
> **SQLState** (`55P03` lock timeout, `57014` statement timeout), que é o contrato estável do banco. Isso só foi
> descoberto porque escrevi um teste (`LockTimeoutTest`) para a afirmação em vez de assumir que funcionava.

---

## 11. Testes: como eu sei que funciona

Arquivos em `src/test/java`. **41 testes, 73 execuções** (alguns repetem para pegar corridas raras).

### 11.1 Princípios

- **Banco real (Testcontainers):** cada execução sobe um PostgreSQL 18 num container. Concorrência testada em H2 ou com
  mocks não prova nada: o comportamento de lock é do PostgreSQL.
- **HTTP real:** os testes chamam a API por `java.net.http.HttpClient` numa porta aleatória. Passam pelo Tomcat, pela
  conversão JSON e pelo handler de erros, como um cliente de verdade.
- **Sem sleep:** expiração testada com `MutableClock` (relógio que avança quando o teste manda).
- **Isolamento sem limpeza:** cada teste cria seus produtos com SKU aleatório; o container sobe uma vez para todas as
  classes (o Spring reaproveita o contexto).

### 11.2 Como threads "chegam juntas"

`ConcurrencyTest.runTogether`:

```java
CountDownLatch ready = new CountDownLatch(threads); // cada thread avisa "estou pronta"
CountDownLatch go = new CountDownLatch(1);           // portão de largada
// em cada thread: ready.countDown(); go.await(); faz a requisição
ready.await();   // espera todas ficarem prontas
go.countDown();  // solta todas de uma vez
```

Sem o portão, a thread 1 poderia terminar antes de a thread 10 começar, e o teste passaria mesmo com o bug.

### 11.3 O teste pega o bug? (teste do teste)

Um teste de concorrência que passa com o código errado é inútil. Então fiz o experimento: troquei `tryReserve` pela
versão ingênua (ler, checar no Java, gravar `reserved = lido + q`) e rodei o cenário.

**Resultado: falhou 20 de 20 vezes, com 10 reservas aceitas para 5 unidades.** Voltei o código; passa sempre.

Faça você também (é o melhor jeito de fixar o conceito): em `ProductRepository.tryReserve`, troque o corpo por

```java
var p = findById(productId);
if (p.isEmpty() || p.get().available() < quantity) return false;
return jdbc.sql("UPDATE product SET reserved = :r WHERE id = :id")
        .param("id", productId).param("r", p.get().reserved() + quantity).update() == 1;
```

rode `./mvnw test -Dtest=ConcurrencyTest#tenClientsFiveUnitsOnlyFiveReservationsSucceed`, veja falhar, e desfaça com
`git checkout -- src/main/java`.

### 11.4 O que cada classe cobre

| Classe | Testes principais |
|---|---|
| `ConcurrencyTest` | 10 clientes × 5 unidades (20×); 60 clientes com reservas e depois confirmações/cancelamentos simultâneos, checando que `onHand = inicial − confirmadas` e `reserved = pendentes`; confirmar × cancelar (10×); 3 expiradores em paralelo; 10 retries simultâneos com a mesma chave (5×) |
| `ReservationApiTest` | Criação e `Location`; reservar exatamente tudo; estoque insuficiente não muda nada; 404; validação lista todos os campos; máximo por reserva; JSON malformado; liberação na hora de vencidas; idempotência (repetição, status atual, pedido diferente, chave longa); confirmar (estoque sai, duas vezes, vencida, 1 s antes, cancelada); cancelar (volta, duas vezes, confirmada, vencida); status vira EXPIRED no TTL; expirador sem requisição; expirador drenando vários lotes; UUID inválido |
| `ProductApiTest` | Cadastro e disponibilidade; SKU duplicado; validação; restock; paginação; CHECK do banco; erro inesperado vira 500 sem detalhes internos |
| `LockTimeoutTest` | Linha travada por outra transação → 503 `STOCK_BUSY` em ~5 s, e nada fica pela metade |

### 11.5 Validação na stack real

`scripts/validate-scenario.sh` roda o cenário do desafio com `curl` em paralelo contra a aplicação em Docker. O CI
(GitHub Actions) roda `./mvnw verify` e depois sobe o `docker compose` e roda o script.

---

## 12. Tour pelos arquivos

```
src/main/java/com/cezar/inventory/
├── InventoryApplication.java        main + bean Clock
├── product/
│   ├── Product.java                 record (on_hand, reserved, available())
│   ├── ProductRepository.java       SQL: insert, find, tryReserve, release, consume, restock
│   ├── ProductService.java          cadastro (SKU único pelo banco), consulta, restock
│   └── ProductController.java       /products + DTOs com validação
├── reservation/
│   ├── ReservationStatus.java       enum + diagrama do ciclo de vida
│   ├── Reservation.java             record
│   ├── ReservationProperties.java   ttl, max-quantity, sweeper.* (application.yml)
│   ├── ReservationRepository.java   SQL: insert, find, leavePending (compare-and-set), findExpiredPendingIds
│   ├── ReservationService.java      reserve / confirm / cancel / get / expireOverdue: as regras
│   ├── ExpirationSweeper.java       @Scheduled a cada 5 s
│   └── ReservationController.java   /reservations + Idempotency-Key
└── shared/
    ├── ErrorCode.java               todos os códigos de erro e seus status HTTP
    ├── BusinessException.java       erro de regra de negócio
    └── ApiExceptionHandler.java     tudo vira Problem Details; timeouts viram 503
src/main/resources/
├── application.yml                  banco, timeouts, TTL, expirador, actuator, swagger
└── db/migration/V1__...sql          tabelas, CHECKs, índices
src/test/java/com/cezar/inventory/
├── support/                         Containers (PostgreSQL), MutableClock, Api (cliente HTTP), IntegrationTest (base)
├── product/ProductApiTest.java
├── reservation/{ConcurrencyTest, ReservationApiTest, LockTimeoutTest}.java
└── TestInventoryApplication.java    rodar pela IDE com PostgreSQL descartável
Dockerfile, compose.yaml, scripts/validate-scenario.sh, .github/workflows/ci.yml
docs/adr/001..004                    decisões registradas
```

### Camadas e responsabilidades

- **Controller:** HTTP. Recebe, valida o *formato* (Bean Validation), chama o serviço, escolhe status e headers
  (201 + `Location`, 200 + `Idempotent-Replayed`). Não tem regra de negócio.
- **Service:** regras e **fronteiras de transação**. Decide o que fazer quando falta estoque, quando a reserva venceu,
  como responder a uma repetição.
- **Repository:** um método = um comando SQL. A regra de concorrência mora aqui, no `WHERE`.

### Por que `TransactionTemplate` e não `@Transactional`

`reserve()` precisa de **várias transações curtas em sequência**: tentar; se faltar, expirar as vencidas (cada uma na
sua transação); tentar de novo. Com `@Transactional`, chamar um método anotado **da própria classe** ignora a anotação,
porque a transação é aplicada por um proxy que só intercepta chamadas vindas de fora (armadilha clássica de Spring).
Teria que espalhar o código em outra classe só por isso. O `TransactionTemplate` deixa a fronteira explícita:
`tx.execute(status -> { ... })` é exatamente "isto aqui é uma transação".

Por que **curtas**: o lock da linha do produto dura até o fim da transação. Quanto menor a transação, menos tempo os
outros esperam. Por isso também nada de chamada HTTP, log pesado ou lógica lenta dentro dela.

### Por que organizar por funcionalidade (`product`, `reservation`) e não por tipo (`controllers`, `services`)

Tudo de reservas fica junto: para entender ou mudar reservas, abre-se uma pasta. Se um dia virar um serviço separado,
a fronteira já está desenhada.

### Observabilidade

- `GET /actuator/health` (com `liveness` e `readiness`, usados pelo healthcheck do Docker).
- `GET /actuator/prometheus`: métrica `inventory_reservations_total{outcome=created|rejected|confirmed|cancelled|expired|replayed}`
  e a latência de cada endpoint (`http_server_requests_seconds`).
- Logs de cada mudança de estado com o id da reserva e do produto.
- Alertas que eu criaria: taxa de `rejected` muito alta (estoque acabando ou bug), qualquer `STOCK_BUSY` (disputa ou
  lock preso), `expired` muito acima do normal (checkout ou pagamento com problema).

---

## 13. Respostas para as questões de defesa

### 1. Como garantiu consistência e concorrência?

> "Em três níveis. Primeiro, a verificação de estoque e a reserva são **um único UPDATE condicional**:
> `SET reserved = reserved + q WHERE id = ? AND on_hand - reserved >= q`. O PostgreSQL trava a linha do produto; quem
> chega depois espera e, em READ COMMITTED, reavalia o WHERE contra o valor atualizado. Não existe a janela entre ler
> e gravar que causa o *lost update*. Funciona com várias instâncias porque a fila é no banco.
>
> Segundo, as mudanças de status também são condicionais: `WHERE status = 'PENDING'`. Confirmar, cancelar e expirar
> disputam a mesma linha e só um vence. O ajuste do estoque roda na mesma transação e só se a transição aconteceu,
> então as unidades são devolvidas ou consumidas uma vez só.
>
> Terceiro, o banco tem CHECK constraints que tornam estoque negativo impossível mesmo se o código errar.
>
> E provei: o cenário de 10 clientes e 5 unidades é um teste com threads soltas ao mesmo tempo contra PostgreSQL real,
> repetido 20 vezes, e eu verifiquei que ele falha com a implementação ingênua."

### 2. Como funciona a expiração?

> "Cada reserva nasce com `expires_at = agora + 10 min`. A expiração é a transição PENDING → EXPIRED, condicional a
> `expires_at <= agora`, que devolve as unidades na mesma transação. Ela é disparada por três caminhos: um job a cada
> 5 segundos, que varre as vencidas usando um índice parcial; quando falta estoque, antes de responder 409, para que
> uma reserva morta nunca bloqueie uma venda; e quando alguém consulta ou tenta confirmar uma reserva vencida. Como a
> transição é condicional, rodar os três ao mesmo tempo, ou em várias instâncias, nunca devolve unidades duas vezes. O
> relógio é injetado, então os testes avançam o tempo sem esperar."

### 3. Por que escolheu esse modelo de persistência?

> "PostgreSQL porque o problema é de **consistência transacional**: preciso de locks de linha, transações ACID e
> constraints, e o banco relacional dá tudo isso pronto e testado. Um contador em Redis seria mais rápido mas criaria
> duas fontes de verdade sem necessidade nessa escala.
>
> No modelo, guardo dois contadores no produto, `on_hand` e `reserved`, em vez de somar as reservas a cada pedido:
> a decisão de reservar depende de uma linha só, que um UPDATE resolve atomicamente.
>
> E usei JdbcClient com SQL explícito em vez de JPA, porque com JPA o caminho natural é carregar a entidade, alterar no
> Java e salvar, que é exatamente o padrão que causa a venda dupla. Aqui o SQL crítico fica visível e revisável."

### 4. O que mudaria com 100 vezes mais requisições?

> "Primeiro mediria onde dói: latência por endpoint, espera por lock, taxa de 503. Depois depende do perfil.
> Se a carga for espalhada entre muitos produtos, o design escala horizontalmente quase sem mudança: mais instâncias,
> pool e PgBouncer, e cache curto ou réplica para as consultas de produto, que são a maior parte do tráfego.
> Se for um produto só muito disputado, a linha dele vira gargalo; aí eu dividiria o estoque em baldes, ou usaria Redis
> com script Lua atômico, ou uma fila por produto, nessa ordem de complexidade. No expirador, SKIP LOCKED para as
> instâncias não repetirem trabalho. E particionaria a tabela de reservas por data."

---

## 14. Perguntas que podem aparecer (e respostas)

**Por que não usar `synchronized` ou um `ReentrantLock`?**
Só funciona dentro de uma JVM. Com duas instâncias atrás de um load balancer, cada uma tem seu próprio lock e o bug
volta. A correção precisa estar onde o dado é compartilhado: no banco.

**Qual nível de isolamento você usa? Por que não SERIALIZABLE?**
READ COMMITTED, o padrão do PostgreSQL. Ele basta porque a decisão está dentro do próprio UPDATE (que trava e
reavalia). SERIALIZABLE também resolveria, mas abortaria transações conflitantes e exigiria retry em todo lugar.

**E se a aplicação cair no meio da reserva?**
O UPDATE do estoque e o INSERT da reserva estão na mesma transação. Se cair antes do COMMIT, o PostgreSQL desfaz tudo:
nenhuma unidade presa sem reserva. Se cair depois do COMMIT e antes de responder, o cliente não sabe o resultado e
tenta de novo; com `Idempotency-Key`, recebe a mesma reserva; sem a chave, cria outra, e a primeira expira em 10 min
devolvendo as unidades.

**Pode haver deadlock?**
Não nos fluxos atuais: reservar trava só o produto; confirmar/cancelar/expirar travam reserva e depois produto, sempre
nessa ordem; ninguém trava produto e depois espera reserva. E o expirador processa uma reserva por transação para não
travar vários produtos numa ordem qualquer. Num carrinho com vários produtos, eu travaria os produtos sempre ordenados
por id.

**Por que o confirm não recebe dados de pagamento?**
Fora do escopo: este serviço cuida de estoque. Num e-commerce, o serviço de pedidos/pagamento chamaria `confirm`
depois do pagamento aprovado. Se o pagamento for aprovado depois de a reserva expirar, `confirm` responde 409
`RESERVATION_EXPIRED` e o fluxo de pedidos precisa tentar reservar de novo ou estornar. Por isso o TTL deve ser maior
que o tempo típico de pagamento; uma evolução seria um endpoint para estender a reserva.

**Por que expirar dentro de um GET? GET não deveria ser só leitura?**
GET deve ser *seguro do ponto de vista do cliente*: ele não pede nenhuma mudança. A expiração aconteceria de qualquer
jeito em até 5 s; o GET só a antecipa para não mostrar um status falso. O efeito é o mesmo que o job faria, e é
idempotente.

**Por que 201 numa reserva nova e 200 numa repetida?**
201 significa "criei um recurso agora". Na repetição nada foi criado; estou devolvendo o que já existia. O header
`Idempotent-Replayed` deixa isso explícito para quem quiser distinguir.

**Por que Testcontainers e não H2?**
O que está sendo testado é o comportamento de lock e de reavaliação do PostgreSQL. O H2 tem outro mecanismo de
concorrência e outro SQL (`uuidv7()` nem existe lá). Um teste verde no H2 não diria nada sobre produção.

**Como você sabe que seu teste de concorrência testa alguma coisa?**
Quebrei o código de propósito com a versão ingênua e o teste falhou 20 de 20 vezes (10 reservas para 5 unidades). Um
teste que não falha com o bug é decoração.

**Por que o estoque é `INTEGER` e não `BIGINT`?**
2 bilhões de unidades de um produto é muito além do realista; `INTEGER` ocupa metade. Se o limite for estourado, o
banco recusa (testado: vira 500 `INTERNAL_ERROR` sem vazar detalhes). Em produção eu limitaria o restock por regra de
negócio.

**Onde ficam as regras de negócio?**
Nas três camadas certas: formato no controller, decisões e transações no service, e as **invariantes** (o que nunca
pode acontecer) no banco, via WHERE condicional e CHECK. Colocar invariantes no banco é intencional: é o único ponto
pelo qual toda escrita passa.

**Por que paginação por OFFSET?**
Simples e suficiente para um cadastro de produtos. Em páginas muito profundas o OFFSET fica lento (o banco lê e
descarta as linhas anteriores); a evolução é paginação por cursor (keyset: `WHERE (created_at, id) > (...)`).

**O que acontece se o banco cair?**
As requisições falham (500, ou 503 se for timeout); o health check `readiness` fica DOWN e um orquestrador pararia de
mandar tráfego. O expirador registra o erro e tenta de novo na próxima rodada. Nenhum estado fica pela metade, porque
tudo é transacional.

**Que melhorias você faria com mais tempo?**
Carrinho com vários produtos; eventos via outbox para o resto do e-commerce; SKIP LOCKED no expirador; teste de carga
com k6 e metas de latência; autenticação; limpeza de chaves de idempotência; endpoint para estender a reserva.

**O que a IA fez e o que você verificou?**
Seja honesto: a IA escreveu o código e a documentação a partir do enunciado. O que importa é a verificação: o teste de
mutação, o cenário rodado na stack real em Docker, o expirador observado funcionando com TTL de 3 s, e dois casos em que
o teste revelou um erro e a causa foi corrigida (nomes de campos na validação e o lock timeout que virava 500).

---

## 15. Roteiro de demonstração ao vivo

1. `docker compose up --build --wait` (ou `APP_PORT=8091 ...` se a 8080 estiver ocupada).
2. Abrir http://localhost:8080/swagger-ui.html e mostrar os endpoints.
3. Pelo Swagger: criar produto com 3 unidades → reservar 2 → mostrar o produto (`reserved: 2, available: 1`) → tentar
   reservar 2 → **409 INSUFFICIENT_STOCK** → confirmar a primeira → produto `onHand: 1`.
4. `./scripts/validate-scenario.sh` → "201: 5, 409: 5, OK".
5. Mostrar `ProductRepository.tryReserve` e explicar o WHERE (seção 5).
6. Mostrar `ConcurrencyTest.runTogether` (o portão de largada).
7. Se houver tempo: o experimento de mutação da seção 11.3, ao vivo.
8. http://localhost:8080/actuator/prometheus → `inventory_reservations_total`.

---

## 16. Glossário

| Termo | Significado |
|---|---|
| **Race condition** | Resultado depende da ordem em que threads/processos rodam |
| **Lost update** | Uma gravação sobrescreve outra porque foi calculada a partir de um valor lido antes |
| **Atomicidade** | "Tudo ou nada": a operação não pode ser vista pela metade |
| **Row-level lock** | Trava de uma linha específica; outras transações que querem alterá-la esperam |
| **READ COMMITTED** | Nível de isolamento padrão do PostgreSQL; cada comando vê o que já foi confirmado quando ele começa |
| **Compare-and-set (CAS)** | "Mude para X somente se ainda estiver em Y"; base das transições de status |
| **Lock pessimista** | Trava antes de ler (`SELECT ... FOR UPDATE`), presumindo que haverá conflito |
| **Lock otimista** | Não trava; na gravação confere uma versão e, se mudou, tenta de novo |
| **Hot row** | Linha que todo mundo quer alterar ao mesmo tempo; vira gargalo |
| **Idempotência** | Repetir a operação tem o mesmo efeito que fazê-la uma vez |
| **TTL** | *Time to live*: validade da reserva |
| **Índice parcial** | Índice só das linhas que satisfazem uma condição (`WHERE status = 'PENDING'`) |
| **CHECK constraint** | Regra que o banco verifica em toda escrita |
| **Problem Details (RFC 9457)** | Formato padrão de erro em APIs HTTP |
| **Testcontainers** | Biblioteca que sobe containers Docker reais durante os testes |
| **Teste de mutação** | Introduzir um bug de propósito para provar que o teste o detecta |
| **SKIP LOCKED** | Em `SELECT ... FOR UPDATE`, pula linhas já travadas por outros; usado para dividir trabalho entre instâncias |
| **Outbox** | Gravar o evento na mesma transação do dado e publicar depois, para não perder eventos |
