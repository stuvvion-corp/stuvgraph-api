-- Medios (fase 3): archivos en S3 (bucket privado). El navegador sube directo a S3 con una URL prefirmada y luego
-- confirma; la API comprueba tamaño y tipo reales antes de marcar el archivo como listo.
CREATE TABLE assets (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id  uuid         NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    status      varchar(10)  NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'READY')),
    file_name   text         NOT NULL,
    mime_type   varchar(100) NOT NULL,
    size_bytes  bigint       NOT NULL,
    storage_key text         NOT NULL UNIQUE,
    folder      text         NOT NULL DEFAULT '/',
    title       text,
    alt         jsonb        NOT NULL DEFAULT '{}'::jsonb,       -- {"es": "...", "en": "..."}
    legacy_id   bigint,                                           -- media.id del CMS Laravel (importación)
    created_by  text         NOT NULL,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    updated_at  timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX assets_project_idx ON assets (project_id, folder, created_at DESC) WHERE status = 'READY';
CREATE INDEX assets_pending_idx ON assets (created_at) WHERE status = 'PENDING';
CREATE UNIQUE INDEX assets_legacy_uq ON assets (project_id, legacy_id) WHERE legacy_id IS NOT NULL;
