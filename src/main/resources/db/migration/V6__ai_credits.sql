-- Créditos de IA por organización: paquetes prepagados de tokens y política al exceder la cuota del plan.
CREATE TABLE ai_credit_ledger (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id uuid        NOT NULL,
    delta           bigint      NOT NULL,                                  -- + compra/regalo, - consumo
    kind            varchar(16) NOT NULL CHECK (kind IN ('PURCHASE', 'GRANT', 'USAGE')),
    note            text,
    actor           text,
    created_at      timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ai_credit_ledger_org_idx ON ai_credit_ledger (organization_id, created_at);

CREATE TABLE ai_credit_settings (
    organization_id uuid PRIMARY KEY,
    overage_mode    varchar(24) NOT NULL DEFAULT 'BLOCK' CHECK (overage_mode IN ('BLOCK', 'BILL_NEXT_INVOICE')),
    updated_at      timestamptz NOT NULL DEFAULT now()
);
