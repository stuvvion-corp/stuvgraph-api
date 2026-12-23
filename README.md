# StuvGraph API (StuvGraph 2)

CMS headless de STUVVION reescrito en **Kotlin + Spring Boot 4.1 WebFlux**: contenido modelable (tipos, campos, relaciones, componentes, zonas dinámicas, i18n), versiones, programación de publicación, **REST** (`/api/v1`) y **GraphQL** (`/graphql`) sobre los mismos casos de uso, e **IA sobre Amazon Bedrock** (Claude vía Converse y Titan Text Embeddings V2 + pgvector).

Reemplaza al CMS Laravel de `stuvgraph-cms` por fases (ver [docs/MIGRACION.md](docs/MIGRACION.md)). Identidad, planes, cuotas y pagos siguen en **STUVVION Management**.

| Capa | Tecnología |
|---|---|
| Runtime | Java 25, Kotlin 2.3, Spring Boot 4.1.3 (WebFlux, coroutines), Spring for GraphQL |
| Datos | PostgreSQL 17 + pgvector, R2DBC (consultas) + Flyway/JDBC (solo migraciones) |
| IA | Spring AI 2.0.3 · Amazon Bedrock Converse (chat/visión) · Titan Text Embeddings V2 (1024 d) |
| Seguridad | JWT de Management (JWKS) o clave `cms_*` (SHA-256), habilidades `recurso:acción` |
| Despliegue | Imagen ARM64 en ECR (`stuvvion/stuvgraph-api`), puerto 8080, deploy por tag vía SSM |

## Desarrollo local
```bash
docker compose -f compose.dev.yaml up -d        # PostgreSQL 17 + pgvector
./gradlew bootRun -PjavaVersion=21              # perfil dev: sin Management, introspección y Swagger activos
./gradlew test                                  # unitarias + ArchUnit
./gradlew integrationTest                       # API completa contra PostgreSQL+pgvector reales (Docker)
```
La IA en local usa tus credenciales AWS (`AWS_PROFILE`) y la región `us-east-1`; sin ellas, los endpoints de IA devuelven `503 upstream_unavailable` y el resto funciona.

## Documentación
- [Arquitectura](docs/ARQUITECTURA.md) · [API REST y GraphQL](docs/API.md) · [IA y Amazon Bedrock](docs/IA.md) · [Migración y pendientes](docs/MIGRACION.md) · [Despliegue](docs/DESPLIEGUE.md)
- [SDK de TypeScript](sdk/README.md) · [Plantillas Next.js y Nuxt](templates/README.md)

Software propietario de STUVVION (ZXHUB S.A.S.).
