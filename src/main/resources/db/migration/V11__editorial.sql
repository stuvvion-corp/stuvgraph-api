-- Cambios pendientes sobre contenido publicado, etapas de aprobación, publicaciones en grupo y comentarios.

-- Con valor: `data` es la copia de trabajo y los lectores sin `drafts:read` siguen recibiendo esta versión de entry_versions.
ALTER TABLE entries ADD COLUMN live_version integer;
DROP INDEX entries_scheduled_idx;
CREATE INDEX entries_scheduled_idx ON entries (publish_at) WHERE publish_at IS NOT NULL AND deleted_at IS NULL;

-- Sin fila (o con lista vacía) el proyecto publica sin aprobación previa.
CREATE TABLE editorial_workflows (
    project_id uuid PRIMARY KEY REFERENCES projects (id) ON DELETE CASCADE,
    definition jsonb       NOT NULL,                       -- {stages: [{key, name, role}] en orden, selfApproval}
    updated_by text,
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- Cada decisión vale solo para la versión revisada: al editar la entrada hay que aprobarla de nuevo.
CREATE TABLE entry_approvals (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id  uuid        NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    entry_id    uuid        NOT NULL REFERENCES entries (id) ON DELETE CASCADE,
    version     integer     NOT NULL,
    stage       varchar(40) NOT NULL,
    decision    varchar(16) NOT NULL CHECK (decision IN ('APPROVED', 'REJECTED')),
    note        varchar(2000),
    actor       text        NOT NULL,
    actor_name  varchar(200),
    created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX entry_approvals_entry_idx ON entry_approvals (entry_id, version);

CREATE TABLE releases (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id   uuid         NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    name         varchar(120) NOT NULL,
    description  varchar(1000),
    status       varchar(16)  NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'SCHEDULED', 'PUBLISHED', 'FAILED')),
    publish_at   timestamptz,
    published_at timestamptz,
    error        varchar(1000),
    created_by   text,
    created_at   timestamptz  NOT NULL DEFAULT now(),
    updated_at   timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX releases_list_idx ON releases (project_id, created_at DESC);
CREATE INDEX releases_due_idx ON releases (publish_at) WHERE status = 'SCHEDULED';

CREATE TABLE release_items (
    release_id uuid        NOT NULL REFERENCES releases (id) ON DELETE CASCADE,
    entry_id   uuid        NOT NULL REFERENCES entries (id) ON DELETE CASCADE,
    action     varchar(16) NOT NULL DEFAULT 'PUBLISH' CHECK (action IN ('PUBLISH', 'UNPUBLISH')),
    added_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (release_id, entry_id)
);

CREATE TABLE entry_comments (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id  uuid          NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    entry_id    uuid          NOT NULL REFERENCES entries (id) ON DELETE CASCADE,
    parent_id   uuid          REFERENCES entry_comments (id) ON DELETE CASCADE,
    field       varchar(120),                              -- campo comentado; null = la entrada completa
    author      text          NOT NULL,
    author_name varchar(200),
    body        varchar(4000) NOT NULL,
    resolved_at timestamptz,
    resolved_by text,
    created_at  timestamptz   NOT NULL DEFAULT now(),
    updated_at  timestamptz   NOT NULL DEFAULT now()
);
CREATE INDEX entry_comments_entry_idx ON entry_comments (entry_id, created_at);
