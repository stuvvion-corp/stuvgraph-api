-- Observabilidad, fase 2: visitas y Web Vitals de los sitios del cliente. Sin cookies, sin IP y sin identificador de visitante.
CREATE TABLE observability_sites (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id  uuid         NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    name        varchar(120) NOT NULL,
    domain      varchar(253) NOT NULL,                  -- acepta el dominio y sus subdominios
    site_key    varchar(40)  NOT NULL UNIQUE,           -- pública: va en el HTML del sitio, solo permite enviar eventos
    created_at  timestamptz  NOT NULL DEFAULT now(),
    UNIQUE (project_id, domain)
);

CREATE TABLE web_events (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    project_id  uuid         NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    site_id     uuid         NOT NULL REFERENCES observability_sites (id) ON DELETE CASCADE,
    kind        varchar(5)   NOT NULL CHECK (kind IN ('view', 'vital')),
    path        varchar(500) NOT NULL,                  -- sin cadena de consulta
    device      varchar(8)   NOT NULL,
    entry       boolean      NOT NULL DEFAULT false,    -- vista que inicia una visita
    referrer    varchar(253),                           -- solo el dominio de procedencia
    name        varchar(4),                             -- LCP, INP, CLS, FCP, TTFB
    value       double precision,
    rating      varchar(4)   CHECK (rating IN ('good', 'fair', 'poor')),
    created_at  timestamptz  NOT NULL
);
CREATE INDEX web_events_project_idx ON web_events (project_id, kind, created_at DESC);
CREATE INDEX web_events_site_idx ON web_events (site_id, created_at DESC);
