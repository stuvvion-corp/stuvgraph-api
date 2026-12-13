-- Módulos del panel (Studio) migrados del CMS Laravel: metadatos de editor por tipo, ajustes del proyecto,
-- auditorías SEO, recomendaciones (AI Insights) y copias de seguridad del contenido.

-- Grupos de campos: dónde se usan (post/page/any), etiqueta e icono del módulo propio, widget de cada campo…
ALTER TABLE content_types ADD COLUMN meta jsonb NOT NULL DEFAULT '{}'::jsonb;

-- Ajustes por sección (general, localization, seo, email, storage, advanced, integrations, security, backups, plugins).
-- Los valores secretos (contraseña SMTP, claves de almacenamiento…) se guardan cifrados en `secrets_enc` y nunca se devuelven.
CREATE TABLE project_settings (
    project_id  uuid        NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    section     varchar(32) NOT NULL CHECK (section ~ '^[a-z_]{2,32}$'),
    data        jsonb       NOT NULL DEFAULT '{}'::jsonb,
    secrets_enc text,
    updated_by  text,
    updated_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id, section)
);

-- Auditorías SEO de URLs públicas (herramientas SEO).
CREATE TABLE seo_checks (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id  uuid        NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    url         text        NOT NULL,
    status      varchar(16) NOT NULL CHECK (status IN ('done', 'failed')),
    score       integer,
    result      jsonb       NOT NULL DEFAULT '{}'::jsonb,
    error       text,
    created_by  text,
    created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX seo_checks_project_idx ON seo_checks (project_id, created_at DESC);

-- Recomendaciones detectadas sobre el contenido (AI Insights).
CREATE TABLE content_insights (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id  uuid        NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    kind        varchar(48) NOT NULL,
    severity    varchar(16) NOT NULL CHECK (severity IN ('info', 'warning', 'critical')),
    title       text        NOT NULL,
    description text        NOT NULL,
    entry_id    uuid        REFERENCES entries (id) ON DELETE CASCADE,
    content_type varchar(64),
    data        jsonb       NOT NULL DEFAULT '{}'::jsonb,
    created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX content_insights_project_idx ON content_insights (project_id, created_at DESC);

-- Copias de seguridad del contenido del proyecto (tipos + entradas + ajustes no secretos), comprimidas.
CREATE TABLE content_backups (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id  uuid        NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    file_name   text        NOT NULL,
    size_bytes  bigint      NOT NULL,
    entries     integer     NOT NULL,
    types       integer     NOT NULL,
    payload     bytea       NOT NULL,
    created_by  text,
    created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX content_backups_project_idx ON content_backups (project_id, created_at DESC);
