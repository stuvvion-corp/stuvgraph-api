# Migración desde el CMS Laravel (`stuvgraph-cms`)

El servicio PHP sigue en producción hasta el corte de la fase 3. El corte es cambiar el upstream de Nginx de `/api` y `/graphql`; el rollback es volver a cambiarlo.

| Fase | Contenido | Estado |
|---|---|---|
| 0 Base | Build, esquema Flyway, seguridad (JWT + `cms_*`), plan de Management, health, CI, imagen | Hecho en este repo |
| 1 Contenido + APIs | Motor de esquema (19 tipos, relaciones, componentes, zonas dinámicas), i18n, versiones, programación, flujo editorial, REST, GraphQL con mutaciones | Hecho (núcleo). Falta: capa de compatibilidad con rutas JSON:API del PHP, tokens de preview, límite RPS por proyecto (Redis) |
| 2 IA | Generar, reescribir, traducir, SEO, alt text, modelo de contenido, embeddings, búsqueda semántica, cuota y reporte de uso | Hecho. Falta: MCP y agentes en lote, Guardrails |
| 3 Medios, webhooks, importación | S3 con URLs prefirmadas, entrega de webhooks firmados desde el outbox, importador idempotente desde la BD Laravel | Webhooks: hecho (V2). Medios: hecho (V3, S3 privado con URLs prefirmadas). Importador: pendiente |
| 4 Panel y extras | Panel React como SPA, edición visual, SEO y observabilidad, retirar el contenedor PHP | Pendiente |

## Importador (fase 3)
Lee la BD Laravel en solo lectura y escribe aquí de forma idempotente (`projects.legacy_team_id`, `entries.legacy_ref`):
`teams` → `projects` · `api_keys.token` (SHA-256 ya compatible) → `api_keys` · `cpts`+`cpt_definitions` → `content_types` · `posts`/`pages` → tipos `post`/`page` · `cpt_entries`+`content_sections(+values)` → `entries.data` por idioma · `media_libraries` → medios. Termina con un informe de conteos por tabla; el corte exige conteos iguales.

## Criterio de aceptación del corte
1. Consultas grabadas contra el PHP devuelven lo mismo en el servicio nuevo (capa de compatibilidad).
2. Aislamiento entre proyectos probado en REST, GraphQL, búsqueda e IA (`ApiIntegrationTest` ya cubre REST/GraphQL/búsqueda).
3. Conteos de importación iguales y restauración de backup probada.
