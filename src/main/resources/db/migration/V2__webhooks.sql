-- Webhooks firmados (fase 3). Compatibles con el CMS Laravel (cabeceras X-CMS-*, HMAC-SHA256 hex del cuerpo),
-- con reintentos y registro de entregas. El secreto se guarda cifrado (AES-256-GCM, clave fuera de la BD).
CREATE TABLE webhooks (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id   uuid        NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    name         text        NOT NULL,
    url          text        NOT NULL,
    events       text[]      NOT NULL,
    environment  varchar(8)  NOT NULL DEFAULT 'live' CHECK (environment IN ('live', 'test')),
    secret_enc   text        NOT NULL,
    active       boolean     NOT NULL DEFAULT true,
    legacy_id    bigint,                                    -- webhooks.id del CMS Laravel (importación)
    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX webhooks_project_idx ON webhooks (project_id) WHERE active;
CREATE UNIQUE INDEX webhooks_legacy_uq ON webhooks (project_id, legacy_id) WHERE legacy_id IS NOT NULL;

-- Una fila por (webhook, evento del outbox): el reparto es idempotente y cada destino reintenta por separado.
CREATE TABLE webhook_deliveries (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    webhook_id      uuid        NOT NULL REFERENCES webhooks (id) ON DELETE CASCADE,
    project_id      uuid        NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    event_id        uuid        NOT NULL,
    event_type      varchar(64) NOT NULL,
    payload         jsonb       NOT NULL,
    attempts        integer     NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    locked_until    timestamptz,
    delivered_at    timestamptz,
    response_code   integer,
    last_error      text,
    created_at      timestamptz NOT NULL DEFAULT now(),
    UNIQUE (webhook_id, event_id)
);
CREATE INDEX webhook_deliveries_pending_idx ON webhook_deliveries (next_attempt_at) WHERE delivered_at IS NULL;
CREATE INDEX webhook_deliveries_webhook_idx ON webhook_deliveries (webhook_id, created_at DESC);
