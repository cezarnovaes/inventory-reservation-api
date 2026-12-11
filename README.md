# Inventory Reservation API

Serviço de **reservas temporárias de estoque** para um e-commerce que, em promoções, vendia mais unidades do que tinha.
Resolve o desafio **BE-01 (Backend Engineering, Easy/Medium)** do caderno *CODERS Technical Challenges*.

> Dez clientes tentam reservar ao mesmo tempo 1 unidade de um produto que tem 5. **Exatamente 5 conseguem**, e isso
> é provado por um teste automatizado contra PostgreSQL real (repetido 20 vezes) e por um script contra a aplicação
> rodando em Docker.

Java 25 · Spring Boot 4.2 · PostgreSQL 18 · JdbcClient · Flyway · Testcontainers · Docker Compose · GitHub Actions

📘 **Quer entender tudo, do zero?** Leia o [Guia de estudo](docs/GUIA.md): explica cada decisão, cada arquivo, as
respostas das questões de defesa e as perguntas que um avaliador pode fazer.

---

## Sumário

1. [Overview](#1-overview)
2. [Assumptions](#2-assumptions)
3. [Solution](#3-solution)
4. [Technology Stack](#4-technology-stack)
5. [Architecture / Solution Design](#5-architecture--solution-design)
6. [Key Decisions and Trade-offs](#6-key-decisions-and-trade-offs)
7. [Setup and Execution](#7-setup-and-execution)
8. [Testing and Validation](#8-testing-and-validation)
9. [Security, Performance and Scalability](#9-security-performance-and-scalability)
10. [AI-Assisted Workflow](#10-ai-assisted-workflow)
11. [Known Limitations](#11-known-limitations)
12. [Future Improvements](#12-future-improvements)
13. [Time Spent](#13-time-spent)

---

## 1. Overview

**O problema.** Durante uma promoção, muitos clientes tentam comprar o mesmo produto ao mesmo tempo. Se o sistema faz
"ler o estoque → verificar se tem → gravar o novo estoque" em passos separados, duas requisições leem "tem 1",
as duas passam na verificação e as duas gravam: vendeu 2 de 1 (*lost update*, ou "atualização perdida").

**A solução.** Uma API REST em que o cliente **reserva** unidades por um tempo limitado (10 min por padrão) enquanto
paga. A reserva é depois **confirmada** (as unidades saem do estoque), **cancelada** (voltam a ficar disponíveis)
ou **expira** sozinha (voltam também). A verificação de estoque e a reserva acontecem em **um único comando SQL
atômico**, e o banco tem `CHECK constraints` que tornam estoque negativo impossível mesmo diante de um bug.

## 2. Assumptions

| Premissa | Por quê / alternativa |
|---|---|
| Uma reserva é de **um produto**, com quantidade ≥ 1 ("reservar uma ou mais unidades"). | Carrinho com vários produtos é a evolução natural; exigiria travar as linhas em ordem fixa para evitar deadlock (ver [Future Improvements](#12-future-improvements)). |
| **Cancelar** vale só para reservas `PENDING`. Depois de confirmada, a venda aconteceu; devolução é outro fluxo (estorno). | O enunciado diz "cancelar e devolver estoque": interpretei como cancelar a reserva devolve as unidades reservadas. |
| TTL definido pelo servidor (`inventory.reservation.ttl`, padrão 10 min), não pelo cliente. | Evita que um cliente segure estoque por horas. |
| Máximo de 100 unidades por reserva (configurável). | Uma única requisição não pode prender todo o estoque de uma promoção. |
| Sem autenticação. | Não pedido; em produção ficaria num gateway ou com OAuth2 Resource Server. |
| Expiração usa o relógio da aplicação (`Clock` injetado), em UTC. | Permite testar expiração sem `sleep`. Com várias instâncias, depende de NTP (ver limitações). |
| `Idempotency-Key` é **opcional**. | Recomendado para o checkout; não obrigatório para não quebrar clientes simples. |

## 3. Solution

### Requisitos atendidos

| Requisito do desafio | Onde |
|---|---|
| Cadastrar e consultar produtos e disponibilidade | `POST /products`, `GET /products/{id}`, `GET /products`, `POST /products/{id}/restock` |
| Reservar uma ou mais unidades | `POST /reservations` |
| Confirmar a compra | `POST /reservations/{id}/confirm` |
| Cancelar e devolver estoque | `POST /reservations/{id}/cancel` |
| Expirar reservas não confirmadas | Expirador agendado + expiração "na hora" (ver [ADR 003](docs/adr/003-expiracao-hibrida.md)) |
| Consultar status | `GET /reservations/{id}` |
| Impedir estoque negativo e tratar concorrência | UPDATE condicional atômico + `CHECK` no banco ([ADR 001](docs/adr/001-update-condicional-atomico.md)) |
| Validar entradas, padronizar erros | Bean Validation + Problem Details (RFC 9457) com `code` estável |
| Testar regras de negócio | 41 testes (73 execuções com as repetições) contra PostgreSQL real |
| **Diferenciais:** idempotência, documentação de API, observabilidade, testes de concorrência, containerização | `Idempotency-Key`, Swagger UI, Actuator + métrica Prometheus, `ConcurrencyTest`, Dockerfile + Compose + CI |

### Endpoints

| Método | Caminho | Sucesso | Erros possíveis (`code`) |
|---|---|---|---|
| POST | `/products` | 201 + `Location` | 400 `VALIDATION_FAILED`, 409 `DUPLICATE_SKU` |
| GET | `/products/{id}` | 200 | 404 `PRODUCT_NOT_FOUND` |
| GET | `/products?page=0&size=20` | 200 | 400 `VALIDATION_FAILED` |
| POST | `/products/{id}/restock` | 200 | 400, 404 |
| POST | `/reservations` (header opcional `Idempotency-Key`) | 201 (nova) / 200 + `Idempotent-Replayed: true` (repetida) | 400, 404 `PRODUCT_NOT_FOUND`, 409 `INSUFFICIENT_STOCK`, 422 `IDEMPOTENCY_KEY_REUSED`, 503 `STOCK_BUSY` |
| GET | `/reservations/{id}` | 200 | 404 `RESERVATION_NOT_FOUND` |
| POST | `/reservations/{id}/confirm` | 200 (também se já estava confirmada) | 404, 409 `RESERVATION_EXPIRED`, 409 `RESERVATION_NOT_PENDING` |
| POST | `/reservations/{id}/cancel` | 200 (também se já estava cancelada) | 404, 409 `RESERVATION_EXPIRED`, 409 `RESERVATION_NOT_PENDING` |

Exemplo de erro (sempre `application/problem+json`):

```json
{
  "title": "Estoque insuficiente",
  "status": 409,
  "detail": "Disponível: 0, pedido: 1",
  "code": "INSUFFICIENT_STOCK"
}
```

Erro de validação lista todos os campos de uma vez:

```json
{
  "title": "Dados inválidos", "status": 400, "code": "VALIDATION_FAILED",
  "detail": "Um ou mais campos são inválidos",
  "errors": [
    { "field": "name", "message": "must not be blank" },
    { "field": "initialQuantity", "message": "must be greater than or equal to 0" },
    { "field": "sku", "message": "use letras, números, ponto, hífen ou _" }
  ]
}
```

Documentação interativa: **http://localhost:8080/swagger-ui.html** (OpenAPI em `/v3/api-docs`).

## 4. Technology Stack

| Ferramenta | Por quê |
|---|---|
| **Java 25 + Spring Boot 4.2** | Stack que domino e padrão de mercado para APIs; records deixam DTOs curtos. |
| **PostgreSQL 18** | Transações ACID, locks de linha e `CHECK constraints`: o banco é quem garante a regra "não vender o que não existe". |
| **JdbcClient (sem JPA)** | A regra crítica é um SQL específico (`UPDATE ... WHERE on_hand - reserved >= :q`). Com JPA o caminho natural é "carregar entidade, mudar no Java, salvar", exatamente o padrão que causa o bug. [ADR 002](docs/adr/002-jdbc-em-vez-de-jpa.md) |
| **Flyway** | Schema versionado; a aplicação sobe e cria as tabelas sozinha. |
| **Testcontainers** | Testes contra PostgreSQL real. Concorrência testada em H2 ou com mocks não prova nada. |
| **springdoc-openapi** | Swagger UI gerado do código. |
| **Actuator + Micrometer/Prometheus** | Health checks (liveness/readiness) e métrica `inventory_reservations_total{outcome}`. |
| **Docker Compose + GitHub Actions** | Um comando para subir tudo; CI roda os testes e o cenário de validação na stack real. |

## 5. Architecture / Solution Design

Monólito pequeno, organizado **por funcionalidade** (`product`, `reservation`, `shared`) e, dentro de cada uma,
em camadas: **Controller** (HTTP, validação de formato) → **Service** (regras e transações) → **Repository** (SQL).

```mermaid
flowchart LR
    C[Cliente] -->|HTTP/JSON| RC[ReservationController]
    C --> PC[ProductController]
    RC --> RS[ReservationService]
    PC --> PS[ProductService]
    RS --> RR[ReservationRepository]
    RS --> PR[ProductRepository]
    PS --> PR
    SW[ExpirationSweeper<br/>a cada 5 s] --> RS
    RR --> DB[(PostgreSQL)]
    PR --> DB
    EH[ApiExceptionHandler] -.->|Problem Details| C
```

### Modelo de dados

```mermaid
erDiagram
    PRODUCT ||--o{ RESERVATION : "tem"
    PRODUCT {
        uuid id PK
        varchar sku UK
        varchar name
        int on_hand "unidades físicas não vendidas"
        int reserved "presas em reservas PENDING"
    }
    RESERVATION {
        uuid id PK
        uuid product_id FK
        int quantity "> 0"
        varchar status "PENDING | CONFIRMED | CANCELLED | EXPIRED"
        timestamptz expires_at
        varchar idempotency_key UK "opcional"
        varchar request_fingerprint
    }
```

`available = on_hand - reserved`. O banco garante `on_hand >= 0` e `0 <= reserved <= on_hand`.

| Operação | `on_hand` | `reserved` | `available` |
|---|---|---|---|
| Reservar q | = | + q | − q |
| Confirmar | − q | − q | = |
| Cancelar / Expirar | = | − q | + q |
| Restock q | + q | = | + q |

### Ciclo de vida da reserva

```mermaid
stateDiagram-v2
    [*] --> PENDING: POST /reservations
    PENDING --> CONFIRMED: confirm (antes de expirar)
    PENDING --> CANCELLED: cancel (antes de expirar)
    PENDING --> EXPIRED: TTL venceu
    CONFIRMED --> [*]
    CANCELLED --> [*]
    EXPIRED --> [*]
```

Só existe saída de `PENDING`, e a saída é um UPDATE condicional (`WHERE status = 'PENDING'`). Se confirmar, cancelar
e expirar disputarem a mesma reserva, **só um vence**, e por isso as unidades são devolvidas ou consumidas exatamente
uma vez.

### Fluxo da reserva

```mermaid
sequenceDiagram
    participant C as Cliente
    participant S as ReservationService
    participant DB as PostgreSQL
    C->>S: POST /reservations {productId, quantity} + Idempotency-Key?
    alt chave já usada
        S->>DB: SELECT por idempotency_key
        S-->>C: 200 mesma reserva (Idempotent-Replayed)
    end
    S->>DB: BEGIN
    S->>DB: UPDATE product SET reserved = reserved + q<br/>WHERE id = ? AND on_hand - reserved >= q
    alt 1 linha afetada
        S->>DB: INSERT reservation (PENDING, expires_at = agora + TTL)
        S->>DB: COMMIT
        S-->>C: 201 Created
    else 0 linhas
        S->>DB: ROLLBACK
        S->>DB: expira reservas vencidas DESTE produto
        S->>DB: tenta mais uma vez
        S-->>C: 409 INSUFFICIENT_STOCK (se ainda faltar)
    end
```

## 6. Key Decisions and Trade-offs

Resumo; o raciocínio completo está nos ADRs e no [guia](docs/GUIA.md).

| Decisão | Alternativas consideradas | Por que esta | Custo |
|---|---|---|---|
| **UPDATE condicional atômico** ([ADR 001](docs/adr/001-update-condicional-atomico.md)) | `SELECT ... FOR UPDATE`; lock otimista (`@Version`); isolamento `SERIALIZABLE`; Redis `DECR` | Um comando, um lock curto, sem retry, sem estado fora do banco | Produto muito disputado vira fila numa linha (ver escala) |
| **Contadores `on_hand`/`reserved` no produto** | Calcular disponível com `SUM()` das reservas a cada pedido | Leitura O(1); o lock da linha do produto serializa quem disputa o mesmo item | Dois números a manter coerentes (garantido por transação + CHECK) |
| **JdbcClient em vez de JPA** ([ADR 002](docs/adr/002-jdbc-em-vez-de-jpa.md)) | Spring Data JPA | O SQL que importa fica visível e revisável | Mais código de mapeamento |
| **Expiração híbrida** ([ADR 003](docs/adr/003-expiracao-hibrida.md)) | Só job agendado; só "preguiçosa"; TTL do Redis; fila com atraso | Job garante devolução; expirar na hora garante que reserva morta nunca bloqueia venda nem aparece como PENDING | Pode haver até ~5 s em que unidades vencidas ainda contam como reservadas para quem só consulta o produto |
| **Idempotency-Key opcional** ([ADR 004](docs/adr/004-idempotencia.md)) | Sem idempotência; tabela separada de chaves | Retry do cliente não cria segunda reserva; `UNIQUE` resolve corrida | Chaves ficam para sempre (sem limpeza ainda) |
| **Confirmar/cancelar repetido devolve 200** | Devolver 409 na segunda vez | Retry seguro: o cliente que perdeu a resposta pode repetir | Cliente não distingue "confirmei agora" de "já estava" (status é o mesmo, o que basta) |
| **TransactionTemplate em vez de `@Transactional`** | `@Transactional` | Várias transações curtas no mesmo método, fronteira explícita, sem armadilha de auto-invocação | Um pouco mais verboso |

## 7. Setup and Execution

**Pré-requisito:** Docker. (Para rodar os testes fora do Docker: JDK 25+.)

```bash
git clone https://github.com/cezarnovaes/inventory-reservation-api.git
cd inventory-reservation-api

docker compose up --build --wait          # PostgreSQL + aplicação
# Porta 8080 ocupada?  APP_PORT=8091 docker compose up --build --wait

./scripts/validate-scenario.sh            # cenário do desafio: 10 clientes, 5 unidades
# Com outra porta:      BASE_URL=http://localhost:8091 ./scripts/validate-scenario.sh
```

- Swagger UI: http://localhost:8080/swagger-ui.html
- Health: http://localhost:8080/actuator/health
- Métricas: http://localhost:8080/actuator/prometheus (procure `inventory_reservations_total`)

Testes (sobem um PostgreSQL descartável sozinhos, precisa só do Docker rodando):

```bash
./mvnw verify                 # Windows: mvnw.cmd verify
```

Rodar pela IDE sem compose: execute `TestInventoryApplication` (em `src/test`), que sobe um PostgreSQL com
Testcontainers, ou `./mvnw spring-boot:test-run`.

### Exemplo de uso com curl

```bash
# 1. cadastrar
curl -s -X POST localhost:8080/products -H 'Content-Type: application/json' \
  -d '{"sku":"TV-55","name":"TV 55 polegadas","initialQuantity":5}'
# 2. reservar (troque PRODUCT_ID)
curl -s -X POST localhost:8080/reservations -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: pedido-123' -d '{"productId":"PRODUCT_ID","quantity":2}'
# 3. confirmar ou cancelar (troque RESERVATION_ID)
curl -s -X POST localhost:8080/reservations/RESERVATION_ID/confirm
curl -s -X POST localhost:8080/reservations/RESERVATION_ID/cancel
# 4. consultar
curl -s localhost:8080/reservations/RESERVATION_ID
curl -s localhost:8080/products/PRODUCT_ID
```

### Configuração

| Propriedade (variável de ambiente) | Padrão | O que faz |
|---|---|---|
| `inventory.reservation.ttl` (`INVENTORY_RESERVATION_TTL`) | `PT10M` | Validade da reserva |
| `inventory.reservation.max-quantity` | `100` | Máximo por reserva |
| `inventory.reservation.sweeper.interval` | `PT5S` | Frequência do expirador |
| `inventory.reservation.sweeper.batch-size` | `500` | Reservas por lote do expirador |
| `DB_HOST` / `DB_PORT` / `DB_NAME` / `DB_USER` / `DB_PASSWORD` | `localhost` / `5434` / `inventory` ×3 | Conexão com o banco |

## 8. Testing and Validation

**41 testes, 73 execuções** (alguns são repetidos para pegar corridas), todos via HTTP real contra PostgreSQL real.

| Classe | O que prova |
|---|---|
| `ConcurrencyTest` | **Cenário do desafio** (10 clientes × 5 unidades, repetido 20×); 60 clientes com reservas, confirmações e cancelamentos simultâneos e contadores batendo com as reservas; confirmar × cancelar ao mesmo tempo (só um vence, 10×); três expiradores em paralelo devolvendo cada reserva uma vez só; 10 retries simultâneos com a mesma `Idempotency-Key` criando uma reserva só (5×) |
| `ReservationApiTest` | Ciclo de vida completo, limites de tempo (1 s antes de expirar ainda confirma; no segundo exato já expirou), idempotência, todos os erros e seus `code`s, expirador drenando vários lotes, liberação na hora de reservas vencidas |
| `ProductApiTest` | Cadastro, SKU duplicado, validação de todos os campos, restock, paginação, a `CHECK` do banco recusando estoque inválido mesmo vindo direto por SQL, e erro inesperado virando 500 sem vazar detalhes |
| `LockTimeoutTest` | Com a linha do produto travada por outra transação, a requisição desiste em ~5 s com **503 `STOCK_BUSY` + `Retry-After`** e nada fica pela metade |

Como as threads chegam juntas: um `CountDownLatch` segura todas até estarem prontas e solta de uma vez.

**O teste pega o bug de verdade?** Sim, e isso foi verificado: troquei temporariamente o UPDATE atômico pela versão
ingênua (ler o produto, checar no Java, gravar `reserved = valorLido + q`). O teste do cenário **falhou nas 20 de 20
repetições, com 10 reservas aceitas para 5 unidades**. Com a versão real, passa sempre.

**Validação na stack real** (`scripts/validate-scenario.sh` contra `docker compose up`, também executado no CI):

```
Produto 6c66f038-... criado com 5 unidades. Disparando 10 reservas simultâneas...
201 Created:  5
409 Conflict: 5 (INSUFFICIENT_STOCK)
Produto agora: {..."onHand":5,"reserved":5,"available":0,...}
OK: exatamente 5 reservas, nenhuma unidade vendida a mais.
```

E o expirador agendado foi verificado na stack real com TTL de 3 s: as unidades voltaram sozinhas, sem nenhuma
requisição.

## 9. Security, Performance and Scalability

**Segurança e robustez**
- Toda entrada é validada (tamanho, formato do SKU, faixas numéricas, formato da `Idempotency-Key`); erros nunca
  expõem stack trace.
- SQL sempre com parâmetros nomeados (sem concatenação de valores do usuário): sem SQL injection.
- `lock_timeout = 5s` e `statement_timeout = 10s` em cada conexão: uma requisição presa atrás de um lock desiste e
  devolve **503 `STOCK_BUSY` + `Retry-After`**, em vez de segurar uma conexão do pool indefinidamente.
- Container roda como usuário sem privilégios; imagens fixadas por digest; portas só em `127.0.0.1`.

**Performance hoje**
- Reservar = 1 UPDATE por chave primária + 1 INSERT, numa transação de milissegundos.
- Índices parciais (`WHERE status = 'PENDING'`) mantêm a busca do expirador pequena mesmo com milhões de reservas
  finalizadas.

**E com 100× mais requisições?** Resumo (detalhes no [guia](docs/GUIA.md#9-e-com-100-vezes-mais-requisições)):
1. **Primeiro medir** onde dói (métrica de latência por endpoint, `pg_stat_statements`, espera por lock).
2. Leituras: cache curto ou réplica de leitura para `GET /products`, que pode tolerar 1–2 s de atraso.
3. Mais instâncias da aplicação: já funciona, a correção está no banco, não na memória.
4. **Produto "quente"** (todo mundo no mesmo SKU): a linha vira fila. Opções em ordem de custo: dividir o estoque
   em N "baldes" (N linhas, cada uma com parte das unidades); ou mover a contagem para Redis com script Lua atômico,
   persistindo no banco de forma assíncrona; ou uma fila por produto.
5. Expirador: `FOR UPDATE SKIP LOCKED` e UPDATE em lote para várias instâncias não repetirem trabalho; particionar e
   arquivar a tabela de reservas.

## 10. AI-Assisted Workflow

Ferramenta: **Claude Code** (modelo Claude Opus), usado para escrever o código, os testes e a documentação a partir do
enunciado.

- **Etapas:** escolha do desafio → desenho do modelo (contadores vs. soma) → SQL de concorrência → API e erros →
  testes → Docker/CI → documentação.
- **Verificação (o que não foi aceito "porque a IA disse"):**
  - O teste de concorrência foi validado com uma **mutação**: a implementação ingênua foi colocada no lugar e o teste
    falhou 20 de 20 vezes (10 vendas para 5 unidades). Um teste que não falha com o bug não prova nada.
  - O cenário foi rodado também contra a aplicação em Docker, e o expirador agendado foi observado funcionando com TTL
    de 3 s.
  - Testes revelaram três erros, corrigidos na causa: (1) com validação no header, o Spring valida o body por outro
    caminho (`HandlerMethodValidationException`), e o handler devolvia `"request"` em vez dos nomes dos campos;
    (2) um teste do expirador dependia de não existirem reservas vencidas de outros testes; (3) o README afirmava que
    lock timeout virava 503, mas o teste escrito para provar isso mostrou 500: o Spring não traduz o SQLState `55P03`
    do PostgreSQL. O handler passou a decidir pelo SQLState.
- **Sugestões rejeitadas ou simplificadas:**
  - JPA com `@Version` (lock otimista): sob disputa forte gera tempestade de retries; descartado.
  - Redis para o estoque: mais uma peça para operar e consistência entre dois armazenamentos; fica como evolução.
  - Reserva com vários produtos: dobra a complexidade (ordem de locks) sem ser pedido; fica como evolução.
  - `SKIP LOCKED` no expirador: desnecessário para a correção (a transição condicional já garante); fica como
    otimização para muitas instâncias.

## 11. Known Limitations

- **Hot row:** todas as reservas de um mesmo produto passam pela mesma linha. Aguenta bem centenas a poucos milhares
  de reservas/s por produto; acima disso, ver escala.
- **Relógio:** a expiração usa o relógio de cada instância. Com várias instâncias, uma diferença de relógio de
  alguns segundos muda o momento exato da expiração. Alternativa: usar `now()` do banco como fonte única.
- **Janela do expirador:** até ~5 s depois de vencer, `GET /products` ainda conta aquelas unidades como reservadas
  (a reserva em si já aparece `EXPIRED`, e uma nova tentativa de compra já libera as unidades na hora).
- **Chaves de idempotência** não expiram; numa operação real, limpar depois de 24 h.
- **Sem autenticação/autorização** e sem rate limiting por cliente.
- **Paginação por OFFSET** fica lenta em páginas muito profundas (keyset pagination resolveria).

## 12. Future Improvements

- Reserva de vários produtos (carrinho), travando os produtos sempre na mesma ordem (por id) para evitar deadlock.
- Eventos (`ReservationConfirmed`, `ReservationExpired`) via outbox para o resto do e-commerce.
- Expirador com `SKIP LOCKED` + lote; ShedLock ou eleição de líder para uma instância só.
- Estoque dividido em baldes ou Redis para produtos muito disputados.
- Teste de carga (k6/Gatling) com metas de latência; dashboards e alertas (taxa de `rejected`, `STOCK_BUSY`).
- Autenticação (OAuth2/JWT) e rate limiting por cliente.
- Retenção: mover reservas finalizadas antigas para tabela de histórico/partições.

## 13. Time Spent

A implementação foi gerada com assistência de IA numa única sessão (algumas horas, incluindo testes, validação e
documentação). Estudar o guia e revisar cada decisão até conseguir defendê-la sem consulta: estimativa de 3 a 4 horas.
