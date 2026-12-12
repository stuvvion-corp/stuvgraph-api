# API

Autenticación en todas las rutas: `Authorization: Bearer <cms_live_…|cms_test_…|JWT de Management>`. Con JWT, `X-Project-Id` elige el proyecto (debe ser de la organización del token; sin cabecera, el más antiguo). Idioma: `X-Locale` o `Accept-Language` (activos del proyecto; si no, el idioma por defecto).

Errores: `{code, message, errors?}` — `401`, `403 forbidden`, `402 plan_required`, `404 not_found` (también para recursos de otro proyecto), `409 conflict`, `422 validation_failed` (con `errors` por campo, p. ej. `es.title`), `429 quota_exceeded`, `503 upstream_unavailable`.

## REST `/api/v1`
| Método y ruta | Habilidad |
|---|---|
| `GET /content-types`, `GET /content-types/{apiId}` | `content-types:read` o `entries:read` |
| `POST /content-types`, `PUT /content-types/{apiId}` | `content-types:create` |
| `GET /entries/{type}?filter[status]=&filter[slug]=&filter[search]=&sort=-updatedAt&page[number]=1&page[size]=25` | `entries:read` (+ `drafts:read` para no publicados) |
| `GET /entries/{type}/{id|slug}` | `entries:read` |
| `POST /entries/{type}` · `PATCH /entries/{type}/{id}` (un idioma por petición vía `X-Locale`; `version` para control optimista) | `entries:create` · `entries:update` |
| `POST /entries/{type}/{id}/publish` `{at?}` (programa si `at` es futuro) · `POST …/status` `{status}` | `entries:publish` |
| `GET …/versions` · `POST …/versions/{n}/restore` | `entries:read`+`drafts:read` · `entries:update` |
| `DELETE /entries/{type}/{id}` | `entries:delete` |
| `POST /ai/generate` (`contentType` opcional → valores por campo), `POST /ai/generate/stream` (SSE), `/ai/rewrite`, `/ai/translate`, `/ai/seo`, `/ai/alt-text` (multipart `image`), `/ai/content-model` | `ai:use` + módulo `ai` del plan |
| `GET /search?q=&type=&limit=` · `GET /entries/{type}/{id}/related` | `entries:read` + `ai:use` (búsqueda) |

Respuesta de entrada: `{"data": {"type": "<tipo>", "id": "<uuid>", "attributes": {contentType, slug, status, locale, values, seo, version, publishAt, publishedAt, createdAt, updatedAt}}}`. Listas: `data: [...]`, `meta.page {currentPage, perPage, total, lastPage}`. Página máx. 100.

## Definición de campos
```json
{"name": "title", "label": "Título", "type": "TEXT", "required": true, "localized": true, "unique": false,
 "validation": {"minLength": 3, "maxLength": 120, "min": null, "max": null, "pattern": null, "options": null},
 "references": ["author"], "many": true,          // REFERENCE
 "component": "hero", "repeatable": false,         // COMPONENT (tipo de kind COMPONENT)
 "components": ["hero", "quote"]}                  // DYNAMIC_ZONE: bloques con "__component"
```
Tipos: `TEXT, RICH_TEXT, MARKDOWN, SLUG, EMAIL, URL, COLOR, INTEGER, NUMBER, BOOLEAN, DATE, DATETIME, ENUM, JSON, MEDIA, LOCATION, REFERENCE, COMPONENT, DYNAMIC_ZONE`.

## GraphQL `/graphql`
Esquema en `src/main/resources/graphql/schema.graphqls`. Consultas: `contentLocales`, `contentTypes`, `contentType`, `entries`, `entry`, `entryVersions`, `semanticSearch`; `Entry.references(field)` y `Entry.related`. Mutaciones de contenido (`createEntry`, `updateEntry`, `publishEntry`, `setEntryStatus`, `restoreEntryVersion`, `deleteEntry`, `createContentType`, `updateContentType`) y de IA (`aiGenerate`, `aiGenerateEntry`, `aiRewrite`, `aiTranslate`, `aiSeo`, `aiProposeContentType`). Profundidad ≤ 12, complejidad ≤ 200, introspección desactivada en producción (`GRAPHQL_INTROSPECTION=false`). Los errores llevan `extensions.code` igual que REST.

## Compatibilidad con el CMS PHP
Las rutas JSON:API por recurso (`/posts`, `/pages`, `/cpt-entries`…) y las consultas `posts/pages/cpts` de Lighthouse se cubrirán en la fase 1 con una capa de compatibilidad sobre tipos `post`/`page` creados por el importador. Ver [MIGRACION.md](MIGRACION.md).
