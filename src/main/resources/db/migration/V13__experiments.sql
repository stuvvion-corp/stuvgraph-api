-- Pruebas A/B sobre una entrada publicada. Los visitantes no se identifican: su navegador recuerda la variante y avisa una vez.
CREATE TABLE experiments (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id  uuid         NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    entry_id    uuid         NOT NULL REFERENCES entries (id) ON DELETE CASCADE,
    name        varchar(120) NOT NULL,
    status      varchar(16)  NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'RUNNING', 'STOPPED')),
    variants    jsonb        NOT NULL,                  -- [{key, name, weight, values: idioma → (campo → valor)}]; la primera es el original
    goal_type   varchar(8)   NOT NULL CHECK (goal_type IN ('PATH', 'EVENT')),
    goal_value  varchar(500) NOT NULL,
    winner      varchar(40),
    created_by  text,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    started_at  timestamptz,
    stopped_at  timestamptz
);
CREATE INDEX experiments_project_idx ON experiments (project_id, created_at DESC);
CREATE UNIQUE INDEX experiments_running_uq ON experiments (entry_id) WHERE status = 'RUNNING';

CREATE TABLE experiment_results (
    experiment_id uuid        NOT NULL REFERENCES experiments (id) ON DELETE CASCADE,
    variant       varchar(40) NOT NULL,
    exposures     bigint      NOT NULL DEFAULT 0,
    conversions   bigint      NOT NULL DEFAULT 0,
    PRIMARY KEY (experiment_id, variant)
);
