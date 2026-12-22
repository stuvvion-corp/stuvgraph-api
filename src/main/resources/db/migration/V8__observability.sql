-- Observabilidad, fase 1: una fila por petición hecha con clave API. Sin cuerpos, sin cadena de consulta y sin IP.
CREATE TABLE api_request_logs (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    project_id  uuid         NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    request_id  uuid         NOT NULL,
    api_key_id  uuid,                                   -- sin FK: el registro sobrevive a la clave
    method      varchar(8)   NOT NULL,
    route       varchar(200) NOT NULL,                  -- patrón: /api/v1/entries/{type}
    path        varchar(500) NOT NULL,
    status      smallint     NOT NULL,
    duration_ms integer      NOT NULL,
    bytes       bigint       NOT NULL DEFAULT 0,
    user_agent  varchar(255),
    error       varchar(200),                           -- clase de la excepción, nunca su mensaje
    created_at  timestamptz  NOT NULL
);
CREATE INDEX api_request_logs_project_time_idx ON api_request_logs (project_id, created_at DESC);
CREATE INDEX api_request_logs_project_id_idx ON api_request_logs (project_id, id DESC);
