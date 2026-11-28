CREATE TABLE orders (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    client_request_id VARCHAR(100) NOT NULL UNIQUE,
    status            VARCHAR(20)  NOT NULL DEFAULT 'NEW',
    payload           JSONB        NOT NULL DEFAULT '{}'::jsonb,
    next_run_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    locked_until      TIMESTAMPTZ,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE order_steps (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id        UUID         NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    type            VARCHAR(20)  NOT NULL,
    seq             INT          NOT NULL,
    status          VARCHAR(20)  NOT NULL DEFAULT 'PENDING',
    idempotency_key VARCHAR(150) NOT NULL UNIQUE,
    provider_ref    VARCHAR(100),
    attempts        INT          NOT NULL DEFAULT 0,
    option_index    INT          NOT NULL DEFAULT 0,
    next_retry_at   TIMESTAMPTZ,
    last_error      TEXT,
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (order_id, type)
);

CREATE TABLE order_events (
    id       BIGSERIAL PRIMARY KEY,
    order_id UUID        NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    event    TEXT        NOT NULL,
    data     TEXT,
    ts       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_orders_active ON orders (status, next_run_at);
CREATE INDEX idx_steps_order ON order_steps (order_id, seq);
CREATE INDEX idx_events_order ON order_events (order_id, id);
