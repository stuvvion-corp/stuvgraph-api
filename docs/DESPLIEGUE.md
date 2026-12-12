# Despliegue

Mismo flujo que `management` y `stuvcommerce`: tag `vX.Y.Z` → tests → imagen `linux/arm64` en ECR `stuvvion/stuvgraph-api:X.Y.Z` → `deploy.sh graph-api X.Y.Z` en el nodo APP por SSM (`.github/workflows/release.yml`). Variables del repositorio: `AWS_DEPLOY_ROLE_ARN`, `APP_INSTANCE_ID`.

## Cambios necesarios en `stuvvion-infra` (no aplicados; requieren autorización)
| Archivo | Cambio |
|---|---|
| `infra-terraform` (ECR) | Repositorio `stuvvion/stuvgraph-api` y permiso de push al rol de GitHub OIDC. |
| `infra-terraform/iam.tf` | Política Bedrock en el rol de la instancia (ver IA.md). |
| `servidor-app/docker-compose.yml` | Servicio `graph-api` (8080, `GRAPH_TAG`, límite ~512 MB, healthcheck `/actuator/health/readiness`) y Postgres `pgvector/pgvector:pg17` (o instalar la extensión `vector`). |
| `servidor-app/init` | Base `stuvgraph` y roles `stuvgraph` (app) y migrador (propietario, crea la extensión). |
| `servidor-app/config/nginx.conf` | Upstream `graph-api:8080`; en el corte, `/api` y `/graphql` del host del CMS. |
| `servidor-app/scripts/deploy.sh` | Servicio `graph-api` ↔ variable `GRAPH_TAG`. |

Memoria: el nodo APP (`t4g.large`, 8 GB) suma hoy ~3,6 GB de límites. Un JVM más cabe si se retira el contenedor PHP tras el corte o se ajustan límites; decisión pendiente.

## Variables
Ver `.env.example` (solo nombres). Sensibles: `DB_PASSWORD`, `DB_MIGRATOR_PASSWORD`, `MANAGEMENT_CLIENT_SECRET`, `METRICS_PASSWORD`. Bedrock no necesita secretos.
