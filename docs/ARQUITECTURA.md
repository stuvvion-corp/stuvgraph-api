# Arquitectura

Monolito modular reactivo con módulos hexagonales (`domain` puro → `application` casos de uso y puertos → `adapter` entrada/salida). Las reglas se comprueban con ArchUnit (`ArchitectureTest`). Todo el ensamblado de puertos y adaptadores está en `config/WiringConfig.kt`.

| Módulo | Responsabilidad |
|---|---|
| `access` | Resuelve un `ProjectContext` desde la credencial: clave `cms_*` (hash SHA-256, caducidad, revocación, entorno `test` de solo lectura) o JWT de Management (`org_id`, `role`) + `X-Project-Id` de su organización. |
| `content` | Motor de esquema (`FieldType`: 19 tipos, incluidos `REFERENCE`, `COMPONENT`, `DYNAMIC_ZONE`), entradas multi-idioma, versiones inmutables, restauración, flujo editorial (`DRAFT → IN_REVIEW → SCHEDULED/PUBLISHED → ARCHIVED`), publicación programada, REST y GraphQL. |
| `ai` | Generación, reescritura, traducción, SEO, alt text, propuesta de tipos de contenido, búsqueda semántica y relacionados. Ver [IA.md](IA.md). |
| `entitlements` | Plan de la organización (Management, caché con TTL y fail-closed), límites de entradas, tipos, proyectos, claves API, webhooks e idiomas, reporte de uso idempotente. |
| `outbox` | Eventos de contenido con entrega al menos una vez (`FOR UPDATE SKIP LOCKED`, reintentos con backoff): re-indexación de embeddings; webhooks en fase 3. |

## Reglas que no se rompen
1. El proyecto sale de la credencial; nunca de un id libre del cliente. Recurso de otro proyecto = **404**.
2. REST y GraphQL llaman a `ContentService`/`AiService`: misma validación, autorización y visibilidad.
3. Sin `drafts:read` solo se ve lo `PUBLISHED`. La búsqueda semántica solo indexa y devuelve contenido publicado.
4. La IA devuelve borradores; nada se guarda ni publica sin una escritura explícita del editor.
5. Sin secretos en repositorio ni imagen; Bedrock usa el rol IAM de la instancia.

## Datos
Esquema nuevo en `src/main/resources/db/migration` (no comparte tablas con Laravel). `entries.data` es JSONB `{locale: {campo: valor}}`; los campos no traducibles viven en el idioma por defecto. Cada guardado crea una fila en `entry_versions`. Relaciones en `entry_references`. Embeddings en `entry_embeddings` (`vector(1024)`, índice HNSW coseno).
