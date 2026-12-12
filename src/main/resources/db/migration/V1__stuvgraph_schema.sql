-- StuvGraph 2: esquema nuevo (no comparte tablas con el CMS Laravel; la importación es un proceso aparte).
-- Aislamiento: toda tabla con datos de cliente lleva project_id y toda consulta filtra por él.
CREATE EXTENSION IF NOT EXISTS vector;   -- pgvector. En producción la crea el superusuario en el init (la extensión no es "trusted"); aquí es un no-op.

-- ---------------------------------------------------------------- Proyectos y acceso
CREATE TABLE projects (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id uuid        NOT NULL,                 -- organización de Management (plan, cuota)
    name            text        NOT NULL,
    slug            text        NOT NULL,
    default_locale  varchar(10) NOT NULL DEFAULT 'es',
    locales         text[]      NOT NULL DEFAULT ARRAY['es'],
    legacy_team_id  bigint UNIQUE,                         -- teams.id del CMS Laravel (importación)
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    UNIQUE (organization_id, slug)
);
CREATE INDEX projects_org_idx ON projects (organization_id);

-- Claves cms_<env>_<40>: solo se guarda SHA-256 (hex) del texto completo, igual que el CMS Laravel (importables).
CREATE TABLE api_keys (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id   uuid        NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    name         text        NOT NULL,
    environment  varchar(8)  NOT NULL CHECK (environment IN ('live', 'test')),
    key_prefix   varchar(16) NOT NULL,
    token_hash   char(64)    NOT NULL UNIQUE,
    abilities    text[]      NOT NULL DEFAULT ARRAY[]::text[],
    expires_at   timestamptz,
    last_used_at timestamptz,
    revoked_at   timestamptz,
    created_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX api_keys_project_idx ON api_keys (project_id);

-- ---------------------------------------------------------------- Modelado de contenido
-- fields: lista JSON de definiciones (tipo, validaciones, referencias, componentes, zonas dinámicas, i18n).
CREATE TABLE content_types (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id  uuid        NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    api_id      varchar(64) NOT NULL CHECK (api_id ~ '^[a-z][a-zA-Z0-9]*$'),
    name        text        NOT NULL,
    description text,
    kind        varchar(16) NOT NULL CHECK (kind IN ('COLLECTION', 'SINGLE', 'COMPONENT')),
    fields      jsonb       NOT NULL DEFAULT '[]'::jsonb,
    is_active   boolean     NOT NULL DEFAULT true,
    sort_order  integer     NOT NULL DEFAULT 0,
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    UNIQUE (project_id, api_id)
);

-- data: {"<locale>": {"<campo>": valor}}; los campos no traducibles viven en el idioma por defecto del proyecto.
CREATE TABLE entries (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id      uuid        NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    content_type_id uuid        NOT NULL REFERENCES content_types (id) ON DELETE CASCADE,
    slug            varchar(200),
    status          varchar(16) NOT NULL DEFAULT 'DRAFT'
                    CHECK (status IN ('DRAFT', 'IN_REVIEW', 'SCHEDULED', 'PUBLISHED', 'ARCHIVED')),
    data            jsonb       NOT NULL DEFAULT '{}'::jsonb,
    seo             jsonb,
    version         integer     NOT NULL DEFAULT 1,
    publish_at      timestamptz,
    published_at    timestamptz,
    created_by      text,
    updated_by      text,
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    deleted_at      timestamptz,
    legacy_ref      text                                   -- "<tabla>:<id>" del CMS Laravel (importación idempotente)
);
CREATE UNIQUE INDEX entries_slug_uq ON entries (project_id, content_type_id, slug) WHERE deleted_at IS NULL AND slug IS NOT NULL;
CREATE UNIQUE INDEX entries_legacy_uq ON entries (project_id, legacy_ref) WHERE legacy_ref IS NOT NULL;
CREATE INDEX entries_list_idx ON entries (project_id, content_type_id, status, updated_at DESC) WHERE deleted_at IS NULL;
CREATE INDEX entries_scheduled_idx ON entries (publish_at) WHERE status = 'SCHEDULED' AND deleted_at IS NULL;
CREATE INDEX entries_fts_idx ON entries USING gin (to_tsvector('simple', data::text)) WHERE deleted_at IS NULL;

-- Historial completo: cada guardado crea una versión inmutable (diff y restauración).
CREATE TABLE entry_versions (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    entry_id   uuid        NOT NULL REFERENCES entries (id) ON DELETE CASCADE,
    project_id uuid        NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    version    integer     NOT NULL,
    status     varchar(16) NOT NULL,
    data       jsonb       NOT NULL,
    seo        jsonb,
    author     text,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (entry_id, version)
);

-- Relaciones 1:N y N:M entre entradas (campo REFERENCE). Se reescriben en cada guardado.
CREATE TABLE entry_references (
    project_id    uuid        NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    from_entry_id uuid        NOT NULL REFERENCES entries (id) ON DELETE CASCADE,
    field         varchar(64) NOT NULL,
    to_entry_id   uuid        NOT NULL REFERENCES entries (id) ON DELETE CASCADE,
    position      integer     NOT NULL DEFAULT 0,
    PRIMARY KEY (from_entry_id, field, to_entry_id)
);
CREATE INDEX entry_references_to_idx ON entry_references (to_entry_id);

-- ---------------------------------------------------------------- IA
CREATE TABLE ai_generations (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id      uuid        NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    organization_id uuid        NOT NULL,
    actor           text        NOT NULL,
    operation       varchar(32) NOT NULL,
    model           text        NOT NULL,
    input_tokens    integer     NOT NULL DEFAULT 0,
    output_tokens   integer     NOT NULL DEFAULT 0,
    status          varchar(16) NOT NULL CHECK (status IN ('SUCCEEDED', 'FAILED', 'BLOCKED')),
    reported_at     timestamptz,                           -- uso enviado a Management (eventId = id)
    created_at      timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ai_generations_org_month_idx ON ai_generations (organization_id, created_at);
CREATE INDEX ai_generations_unreported_idx ON ai_generations (created_at) WHERE reported_at IS NULL AND status = 'SUCCEEDED';

-- Titan Text Embeddings V2 = 1024 dimensiones. Un vector por entrada publicada e idioma.
CREATE TABLE entry_embeddings (
    entry_id     uuid         NOT NULL REFERENCES entries (id) ON DELETE CASCADE,
    locale       varchar(10)  NOT NULL,
    project_id   uuid         NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    model        text         NOT NULL,
    content_hash char(64)     NOT NULL,
    embedding    vector(1024) NOT NULL,
    updated_at   timestamptz  NOT NULL DEFAULT now(),
    PRIMARY KEY (entry_id, locale)
);
CREATE INDEX entry_embeddings_hnsw ON entry_embeddings USING hnsw (embedding vector_cosine_ops);
CREATE INDEX entry_embeddings_project_idx ON entry_embeddings (project_id);

-- ---------------------------------------------------------------- Outbox (embeddings, webhooks)
CREATE TABLE outbox_events (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id      uuid        NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    event_type      varchar(64) NOT NULL,
    payload         jsonb       NOT NULL,
    attempts        integer     NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    locked_until    timestamptz,
    delivered_at    timestamptz,
    last_error      text,
    created_at      timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX outbox_pending_idx ON outbox_events (next_attempt_at) WHERE delivered_at IS NULL;
