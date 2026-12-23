-- Trabajos de IA sobre muchas entradas. Cada resultado queda propuesto hasta que una persona lo aplica o lo descarta.
CREATE TABLE ai_jobs (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id   uuid        NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    kind         varchar(16) NOT NULL CHECK (kind IN ('TRANSLATE', 'SEO')),
    content_type varchar(64) NOT NULL,
    locale       varchar(10) NOT NULL,                  -- idioma de destino (SEO: idioma principal)
    paused       varchar(500),                          -- motivo por el que se detuvo (cuota agotada, plan…)
    created_by   text        NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ai_jobs_project_idx ON ai_jobs (project_id, created_at DESC);

CREATE TABLE ai_job_items (
    job_id       uuid        NOT NULL REFERENCES ai_jobs (id) ON DELETE CASCADE,
    entry_id     uuid        NOT NULL REFERENCES entries (id) ON DELETE CASCADE,
    status       varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'READY', 'APPLIED', 'DISCARDED', 'FAILED')),
    version      integer,                               -- versión de la entrada con la que se hizo la propuesta
    proposal     jsonb,
    error        varchar(500),
    attempts     integer     NOT NULL DEFAULT 0,
    locked_until timestamptz,
    updated_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (job_id, entry_id)
);
CREATE INDEX ai_job_items_pending_idx ON ai_job_items (updated_at) WHERE status = 'PENDING';
