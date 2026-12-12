# Despliegue

Mismo flujo que `management` y `stuvcommerce`: tag `vX.Y.Z` → tests → imagen `linux/arm64` en ECR `stuvvion/stuvgraph-api:X.Y.Z` → `deploy.sh graph-api X.Y.Z` en el nodo APP por SSM (`.github/workflows/release.yml`). Variables del repositorio: `AWS_DEPLOY_ROLE_ARN`, `APP_INSTANCE_ID`.

## Infraestructura (`stuvvion-infra`, PR #4)
Implementado en stuvvion-corp/stuvvion-infra#4 (pendiente de fusionar y aplicar). Guía con comandos exactos: `servidor-app/STUVGRAPH-API-DESPLIEGUE.md` de ese repositorio.

| Archivo | Cambio |
|---|---|
| `infra-terraform` | ECR `stuvvion/stuvgraph-api`, confianza OIDC del repositorio y política `bedrock-invoke` en el rol del nodo. |
| `servidor-app/docker-compose.yml` | Servicio `graph-api` (8080, `GRAPH_TAG`, 512 MB, `/actuator/health/readiness`); Postgres 17 Alpine con pgvector. |
| `servidor-app/init/02-stuvgraph-api.sh` | Base `stuvgraph_api`, roles `stuvgraph_api_migrator` (propietario, Flyway) y `stuvgraph_api_app` (solo DML); extensión `vector` creada por el superusuario. |
| `servidor-app/config/nginx.conf` | `cms.<dominio>/v2/api/` → `/api/` y `/v2/graphql` → `/graphql`; en el corte se moverán a la raíz. |
| `servidor-app/scripts/deploy.sh` | Servicio `graph-api` ↔ variable `GRAPH_TAG`. |

Permisos de tablas: Flyway ejecuta `afterMigrate__grants.sql` en cada arranque y concede SELECT/INSERT/UPDATE/DELETE a `stuvgraph_api_app` (sin TRUNCATE ni DDL).

Memoria: límites de apps 2,5 GB + 1,6 GB de PostgreSQL y Kuma ≈ 4,2 GB en 8 GB.

## Variables
Ver `.env.example` (solo nombres). Sensibles: `DB_PASSWORD`, `DB_MIGRATOR_PASSWORD`, `MANAGEMENT_CLIENT_SECRET`, `METRICS_PASSWORD`. Bedrock no necesita secretos.
