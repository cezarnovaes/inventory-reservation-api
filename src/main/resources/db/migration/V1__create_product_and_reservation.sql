-- Estoque de um produto em dois números:
--   on_hand  = unidades físicas que ainda não foram vendidas
--   reserved = quantas dessas unidades estão presas em reservas PENDING
-- Disponível para reservar = on_hand - reserved.
-- As CHECKs são a última linha de defesa: mesmo que um bug no código tente,
-- o banco recusa estoque negativo ou reservar mais do que existe.
-- uuidv7() (novo no PostgreSQL 18): UUID ordenado por tempo. Não revela quantos registros existem (como um 1, 2, 3...)
-- e, por crescer em ordem, mantém o índice da chave primária compacto, ao contrário do UUID v4 aleatório.
CREATE TABLE product (
    id         UUID         PRIMARY KEY DEFAULT uuidv7(),
    sku        VARCHAR(64)  NOT NULL UNIQUE,
    name       VARCHAR(200) NOT NULL,
    on_hand    INTEGER      NOT NULL,
    reserved   INTEGER      NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT product_on_hand_not_negative  CHECK (on_hand >= 0),
    CONSTRAINT product_reserved_within_stock CHECK (reserved >= 0 AND reserved <= on_hand)
);

CREATE TABLE reservation (
    id                  UUID         PRIMARY KEY DEFAULT uuidv7(),
    product_id          UUID         NOT NULL REFERENCES product (id),
    quantity            INTEGER      NOT NULL CHECK (quantity > 0),
    status              VARCHAR(16)  NOT NULL DEFAULT 'PENDING'
                        CHECK (status IN ('PENDING', 'CONFIRMED', 'CANCELLED', 'EXPIRED')),
    expires_at          TIMESTAMPTZ  NOT NULL,
    -- Idempotência: o mesmo Idempotency-Key devolve a mesma reserva em vez de criar outra.
    -- UNIQUE permite vários NULL, então a chave continua opcional.
    idempotency_key     VARCHAR(100) UNIQUE,
    request_fingerprint VARCHAR(100),
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- O expirador só procura reservas PENDING vencidas. Um índice parcial guarda só essas linhas,
-- então continua pequeno mesmo com milhões de reservas antigas já finalizadas.
CREATE INDEX reservation_pending_by_expiry ON reservation (expires_at) WHERE status = 'PENDING';
-- Usado quando falta estoque: libera primeiro as reservas vencidas daquele produto e tenta de novo.
CREATE INDEX reservation_pending_by_product ON reservation (product_id, expires_at) WHERE status = 'PENDING';
