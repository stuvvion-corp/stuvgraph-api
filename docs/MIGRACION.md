# Migración desde el CMS Laravel (`stuvgraph-cms`)

El servicio PHP sigue en producción hasta el corte de la fase 3. El corte es cambiar el upstream de Nginx de `/api` y `/graphql`; el rollback es volver a cambiarlo.

| Fase | Contenido | Estado |
|---|---|---|
| 0 Base | Build, esquema Flyway, seguridad (JWT + `cms_*`), plan de Management, health, CI, imagen | Hecho en este repo |
| 1 Contenido + APIs | Motor de esquema (19 tipos, relaciones, componentes, zonas dinámicas), i18n, versiones, programación, flujo editorial, REST, GraphQL con mutaciones | Hecho (núcleo) y capa de compatibilidad de lectura con las rutas JSON:API del PHP (`posts`, `pages`, `cpt-entries`, `legals`, `categories`). GraphQL con las consultas y campos del PHP (equivalencias en [API.md](API.md)). Falta: tokens de preview, límite RPS por proyecto (Redis) |
| 2 IA | Generar, reescribir, traducir, SEO, alt text, modelo de contenido, embeddings, búsqueda semántica, cuota y reporte de uso | Hecho. Falta: MCP y agentes en lote, Guardrails |
| 3 Medios, webhooks, importación | S3 con URLs prefirmadas, entrega de webhooks firmados desde el outbox, importador idempotente desde la BD Laravel | Webhooks: hecho (V2). Medios: hecho (V3, S3 privado con URLs prefirmadas). Importador: hecho |
| 4 Panel y extras | Panel React como SPA, edición visual, SEO y observabilidad, retirar el contenedor PHP | Pendiente |

## Importador (fase 3)
Lee la BD Laravel en una transacción de solo lectura y escribe aquí de forma idempotente: cada fila se busca por su id
heredado (`projects.legacy_team_id`, `entries.legacy_ref`, `webhooks.legacy_id`, `assets.legacy_id`, `api_keys.token_hash`).
Se puede repetir hasta el corte; el PHP sigue siendo la fuente de verdad. No dispara webhooks; sí pide reindexar para la búsqueda semántica.

| Laravel | StuvGraph 2 |
|---|---|
| `teams` (+ `settings` de idioma) | `projects` (organización = `teams.management_organization_id`; idiomas = activos + los que aparezcan en el contenido) |
| `cpts` + `cpt_definitions` | un componente `<slug>Section` por grupo; cada repetidor, un componente `<slug><Campo>Item` repetible. Control, opciones, ajustes, valor por defecto, obligatorio y traducible quedan en `meta.fields` |
| `settings` | sección de ajustes del proyecto con el mismo nombre (`site` → `general`); solo claves que falten y nunca credenciales |
| `posts`, `pages` | colecciones `post`, `page`: `title` y `content` por idioma, `sections` (zona dinámica por idioma), `seo` |
| `cpt_entries` (de grupos standalone o con entradas) | colección `<slug>` con `title` y `sections` |
| `content_sections` + `content_section_values` | bloques de `sections`, mismo contenido que `toStructuredData` del PHP en cada idioma |
| `legals`, `categories` | colecciones `legal` y `category` (`parent` como referencia) |
| `api_keys` | mismas claves (mismo hash SHA-256). Permisos de lectura → `entries:read`, `content-types:read`, `media:read`; `drafts:read` se conserva; `users`/`teams` se descartan |
| `webhooks` | `post.*`/`page.*` → `entry.*`; secreto cifrado; URL no https pública → importado desactivado |
| `media` (disco `public`) | archivo subido al bucket S3 privado con su carpeta (`media_folders`) y `alt` |

Tipos de campo: `text`, `textarea`, `colorpicker`, `datepicker` → TEXT · `richtext` → RICH_TEXT · `number` → NUMBER ·
`repeater` → COMPONENT repetible · `checkbox`, `select`, `image`, `file`, `relation` y cualquier otro → JSON (valor idéntico al PHP).
No se migra: enlaces de sección a una entrada (`content_sections.cpt_entry_id`, aparece como aviso), credenciales de `settings` (aviso con el nombre, se vuelven a escribir en Studio), usuarios (Management), observabilidad y analítica SEO.

**Si ya se edita contenido en Studio, usa siempre `IMPORT_ONLY_MISSING=true`.** Una importación normal vuelve a escribir cada entrada con lo que tenga el PHP y
deshace lo editado en Studio. Con `IMPORT_ONLY_MISSING=true` solo crea lo que no exista (respeta también lo borrado en Studio) y completa los metadatos de
campos y ajustes que falten sin cambiar los que haya.

Ejecución (contenedor de un solo uso con la misma imagen): `STUVGRAPH_IMPORT_ENABLED=true`, `LEGACY_DB_PASSWORD` (usuario
`stuvgraph_app` de la BD `stuvgraph`), `storage/app` del PHP montado en `/legacy-storage` en solo lectura. `IMPORT_DRY_RUN=true`
solo lee y cuenta. Imprime un informe JSON por equipo (`source`, `imported`, `target`, `warnings`) y sale con 0 si los conteos
cuadran, 3 si hay diferencias o equipos omitidos, 1 si falla. Comandos exactos: `servidor-app/STUVGRAPH-API-DESPLIEGUE.md` en stuvvion-infra.

## Corte
Mientras el panel siga siendo el PHP (fase 4 pendiente), los editores escriben allí. Por eso el corte de lectura
(Nginx envía `GET /api/v1/{posts,pages,cpt-entries,legals,categories}` a este servicio) solo tiene sentido con la
importación repetida tras cada cambio o con el panel nuevo. Rollback: devolver esas rutas al upstream PHP.

## Criterio de aceptación del corte
1. Consultas grabadas contra el PHP devuelven lo mismo en el servicio nuevo (capa de compatibilidad).
2. Aislamiento entre proyectos probado en REST, GraphQL, búsqueda e IA (`ApiIntegrationTest` ya cubre REST/GraphQL/búsqueda).
3. Conteos de importación iguales y restauración de backup probada.
