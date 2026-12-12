-- Callback idempotente de Flyway (tras cada migrate, con el rol migrador propietario del esquema).
-- El init de PostgreSQL crea stuvgraph_api_app solo con CONNECT: los permisos sobre tablas se conceden aquí.
-- Con DELETE: la aplicación reescribe referencias y embeddings. Sin TRUNCATE. Si el rol no existe (dev, Testcontainers) no hace nada.
DO $grants$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'stuvgraph_api_app') THEN
        GRANT USAGE ON SCHEMA public TO stuvgraph_api_app;
        GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO stuvgraph_api_app;
        REVOKE TRUNCATE ON ALL TABLES IN SCHEMA public FROM stuvgraph_api_app;
        GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO stuvgraph_api_app;
    END IF;
END
$grants$;
