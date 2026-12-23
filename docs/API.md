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
| `POST …/{id}/preview` `{locale?}` → `{token, url, expiresAt}` | `entries:read`+`drafts:read` |
| `GET …/versions` · `POST …/versions/{n}/restore` | `entries:read`+`drafts:read` · `entries:update` |
| `DELETE /entries/{type}/{id}` | `entries:delete` |
| `POST /ai/generate` (`contentType` opcional → valores por campo), `POST /ai/generate/stream` (SSE), `/ai/rewrite`, `/ai/translate`, `/ai/seo`, `/ai/alt-text` (multipart `image`), `/media/{id}/alt-text`, `/ai/content-model` | `ai:use` + módulo `ai` del plan |
| `GET /search?q=&type=&limit=` · `GET /entries/{type}/{id}/related` | `entries:read` + `ai:use` (búsqueda) |

Respuesta de entrada: `{"data": {"type": "<tipo>", "id": "<uuid>", "attributes": {contentType, slug, status, locale, values, seo, version, publishAt, publishedAt, createdAt, updatedAt}}}`. Listas: `data: [...]`, `meta.page {currentPage, perPage, total, lastPage}`. Página máx. 100.

## Vista previa de borradores
`POST /entries/{type}/{id}/preview` crea un token de una hora para UNA entrada. El sitio lo envía en `X-Preview-Token` junto a su clave de siempre (basta `entries:read`) y esa entrada aparece aunque no esté publicada, en REST y GraphQL, por id, por slug y en los listados. No sirve como credencial ni en otro proyecto; caducado o alterado responde `401`.

`url` sale del ajuste `general.preview_url` del proyecto: una dirección `https` del sitio con `{token}` y, si se quieren, `{type}`, `{id}`, `{slug}` y `{locale}`. Ejemplo: `https://sitio.com/api/preview?token={token}&type={type}&slug={slug}&locale={locale}`. En el sitio, esa ruta debe:

1. Pedir la entrada a la API con el token recibido. Si no responde `200`, no activar nada.
2. Guardar el token en una cookie `HttpOnly`, `Secure` de una hora y redirigir a la página de la entrada (ruta construida por el sitio, nunca recibida por parámetro).
3. Mientras exista la cookie, enviar `X-Preview-Token` y no usar caché. Ante un `401`, borrar la cookie.

La vista previa muestra entradas sin publicar y, en las publicadas, los cambios guardados que aún no han salido. Las plantillas de `templates/` ya hacen estos pasos.

## Asistentes de IA (MCP)
Servidor [MCP](https://modelcontextprotocol.io) en `POST /mcp` (público: `https://cms.<dominio>/v2/mcp`), Streamable HTTP sin estado y con respuestas JSON. Admite la revisión `2026-07-28` y las que abren con `initialize` (`2025-11-25`, `2025-06-18`, `2025-03-26`). Se autentica con una clave API en `Authorization: Bearer`; no ofrece OAuth, así que solo sirve en clientes que permiten configurar esa cabecera.

| Herramienta | Habilidad |
|---|---|
| `list_content_types`, `get_content_type` | `content-types:read` o `entries:read` |
| `search_entries`, `get_entry` | `entries:read` (+ `drafts:read` para no publicadas) |
| `semantic_search` | `entries:read` + `ai:use` (consume la cuota de IA) |
| `create_entry` (siempre borrador) | `entries:create` |
| `update_entry` (solo los campos enviados) | `entries:read` + `entries:update` |
| `create_preview_link` | `entries:read` + `drafts:read` |
| `publish_entry` | `entries:read` + `entries:publish` |

Cada clave ve solo las herramientas que puede usar y no hay ninguna para borrar. Para que un asistente redacte sin publicar, dale una clave sin `entries:publish`; con `entries:update` sí puede cambiar entradas ya publicadas.

## Panel: sesión, proyectos y claves API
Para el panel (`stuvgraph-app`), con JWT de cliente de Management. Si la organización aún no tiene proyectos y no se envía `X-Project-Id`, la sesión es "de organización": `/session` y `/projects` responden y el resto devuelve `403 no project context`.

| Método y ruta | Quién |
|---|---|
| `GET /session` → `{subject, organizationId, role, canManage, projectId?, abilities}` | cualquier usuario del panel |
| `GET /projects` (de su organización) | cualquier usuario del panel |
| `POST /projects` `{name, slug?, defaultLocale, locales}` · `PATCH /projects/{id}` `{name, defaultLocale, locales}` | rol `OWNER`/`ADMIN` (`409` si el slug existe) |
| `GET /api-keys` (`meta.abilities` = habilidades asignables) · `POST /api-keys` `{name, environment: live|test, abilities, expiresAt?}` · `DELETE /api-keys/{id}` (revoca) | rol `OWNER`/`ADMIN` con JWT; nunca con una clave `cms_*` |

El token `cms_<env>_…` se devuelve solo en la respuesta de `POST /api-keys` (`attributes.token`); en la base queda su SHA-256.

## Definición de campos
```json
{"name": "title", "label": "Título", "type": "TEXT", "required": true, "localized": true, "unique": false,
 "validation": {"minLength": 3, "maxLength": 120, "min": null, "max": null, "pattern": null, "options": null},
 "references": ["author"], "many": true,          // REFERENCE
 "component": "hero", "repeatable": false,         // COMPONENT (tipo de kind COMPONENT)
 "components": ["hero", "quote"]}                  // DYNAMIC_ZONE: bloques con "__component"
```
Tipos: `TEXT, RICH_TEXT, MARKDOWN, SLUG, EMAIL, URL, COLOR, INTEGER, NUMBER, BOOLEAN, DATE, DATETIME, ENUM, JSON, MEDIA, LOCATION, REFERENCE, COMPONENT, DYNAMIC_ZONE`.

## Webhooks `/api/v1/webhooks`
Habilidad `webhooks:manage` (roles OWNER/ADMIN o clave con `*`).

| Método | Ruta | Qué hace |
|---|---|---|
| GET | `/webhooks/events` | Catálogo de eventos (`entry.created`, `entry.updated`, `entry.deleted`, `entry.published`, `entry.unpublished`, `entry.scheduled`, `entry.review_requested`, `media.uploaded`, `media.deleted`; grupos `entry.*`, `media.*`, `*`) |
| GET/POST | `/webhooks` | Listar / crear (`name`, `url` https, `events`, `environment`, `kind`). La respuesta de crear incluye `secret` **una sola vez** |
| GET/PATCH/DELETE | `/webhooks/{id}` | Ver / cambiar `name`, `url`, `events`, `active` / borrar |
| POST | `/webhooks/{id}/rotate-secret` | Nuevo secreto (se muestra una vez) |
| POST | `/webhooks/{id}/test` | Envía `webhook.test` ahora y devuelve el resultado |
| GET | `/webhooks/{id}/deliveries` | Últimas entregas (intentos, código, error, próximo intento) |

| `kind` | Qué recibe la URL |
|---|---|
| `CUSTOM` (por defecto) | El evento firmado, como se describe abajo |
| `DEPLOY` | Un aviso vacío para Vercel, Netlify y similares, solo cuando cambia lo que ve el público. No necesita `events`. Los cambios seguidos se agrupan en un aviso (20 s) |
| `SLACK` | `{"text": "Published: *Título* (post)"}`. También vale para Mattermost |

Entrega: `POST` JSON `{"id","event","environment","payload":{"id","type","attributes"},"sent_at"}`, 10 s de timeout, 2xx = entregado.
Cabeceras compatibles con el CMS PHP: `X-CMS-Signature` (HMAC-SHA256 hex del cuerpo con el secreto), `X-CMS-Event`, `X-CMS-Delivery`, `X-CMS-Environment`.
Nueva: `X-Stuvgraph-Signature: t=<epoch>,v1=<hex HMAC(secret, "<t>." + cuerpo)>` para rechazar repeticiones.
Reintentos (el PHP no tenía): 30 s, 1 min, 2 min… hasta 1 h, 8 intentos. Una entrega por (webhook, evento): `X-CMS-Delivery` sirve para deduplicar.
Seguridad: solo `https`; se rechazan destinos internos (localhost, redes privadas, 169.254.169.254, CGNAT) también cuando un nombre público resuelve a una IP interna; no se siguen redirecciones. El secreto se guarda cifrado (AES-256-GCM, `STUVGRAPH_ENCRYPTION_KEY`).

## Trabajo editorial

### Cambios sin publicar
Guardar con `"pending": true` una entrada publicada (`PATCH /entries/{type}/{id}`) deja en línea la versión publicada; la entrada devuelve `pendingChanges: true` a quien puede leer borradores. `POST …/publish` los saca (con `at`, en esa fecha) y `DELETE …/pending` los descarta. Mientras los haya, el slug no se puede cambiar. Restaurar una versión de algo publicado también queda sin publicar.

### Etapas de aprobación
| Método | Ruta | Qué hace |
|---|---|---|
| GET/PUT | `/workflow` | `{stages: [{key, name, role: EDITOR\|ADMIN\|OWNER}], selfApproval}`. Hasta 5 etapas; sin ellas se publica directamente. Solo `OWNER`/`ADMIN` las cambia |
| GET | `/entries/{type}/{id}/approvals` | Etapas, quién aprobó cada una, si se puede publicar y si la persona puede decidir (`blockedReason` si no) |
| POST | `/entries/{type}/{id}/approvals` | `{decision: APPROVED\|REJECTED, version, note}`. `note` es obligatoria al rechazar |

Con etapas, publicar sin todas las aprobaciones responde `409` por cualquier vía (panel, clave API, GraphQL, MCP y grupos). La aprobación vale para una versión: guardar de nuevo obliga a aprobar otra vez. Una clave API no puede aprobar.

### Publicaciones en grupo
| Método | Ruta | Qué hace |
|---|---|---|
| GET/POST | `/releases` | Listar / crear `{name, description}` |
| GET/PATCH/DELETE | `/releases/{id}` | Ver con sus entradas (`problem` dice qué impide publicar cada una) / renombrar / borrar |
| POST | `/releases/{id}/entries` | `{entryId, action: PUBLISH\|UNPUBLISH}` |
| DELETE | `/releases/{id}/entries/{entryId}` | Quitar del grupo |
| POST | `/releases/{id}/publish` | Ahora, o en `{at}`. Salen todas o ninguna |
| POST | `/releases/{id}/unschedule` | Cancelar la fecha |

### Comentarios
`GET/POST /entries/{type}/{id}/comments` (`{body, field?, parentId?}`), `PATCH /comments/{id}` (`{body?, resolved?}`) y `DELETE /comments/{id}`. Cada persona edita los suyos.

## Pruebas A/B `/api/v1/experiments`
Una prueba compara la entrada publicada con hasta 4 variantes que cambian algunos de sus campos.

| Método | Ruta | Qué hace |
|---|---|---|
| GET/POST | `/experiments` | Listar / crear `{entryId, name, variants: [{key, name, weight, values: {es: {title: "…"}}}], goal: {type: PATH\|EVENT, value}}`. La primera variante es el original, sin `values` |
| GET/PUT/DELETE | `/experiments/{id}` | Ver con resultados / editar antes de iniciar / borrar |
| POST | `/experiments/{id}/start` · `/stop` | Iniciar / terminar. Con `{winner}`, sus cambios quedan en la entrada sin publicar |

`leader` solo aparece con 100 visitas por variante y una confianza del 95 %. Mientras corre, `GET /public/content/{projectId}/{type}/{idOrSlug}` devuelve las variantes en `meta.experiment`, y el sitio elige una con el script de observabilidad:

```js
const experiment = respuesta.meta?.experiment
if (experiment) {
  const variant = stuvgraph.variant(experiment)      // siempre la misma para cada visitante
  Object.assign(respuesta.data.attributes.values, variant.values)
  stuvgraph.exposure(experiment, variant.key)        // cuando se muestra
}
stuvgraph.conversion('compra')                       // objetivos EVENT; los PATH se miden solos
```

## Trabajos de IA en lote `/api/v1/ai/jobs`
Ver `docs/IA.md`. Las propuestas no tocan el contenido hasta que alguien las aplica.

| Método | Ruta | Qué hace |
|---|---|---|
| GET/POST | `/ai/jobs` | Listar / iniciar `{kind: TRANSLATE\|SEO, contentType, locale, onlyMissing}`. Hasta 200 entradas |
| GET/DELETE | `/ai/jobs/{id}` | Ver con el antes y el después de cada campo / cancelar |
| POST | `/ai/jobs/{id}/apply` · `/discard` · `/retry` | `{entryIds?, pending}`. Con `pending: true` (por defecto) lo ya publicado no cambia hasta publicarlo |

## Plugins del editor
La sección de ajustes `plugins` guarda `items: [{slug, name, url, description, is_active}]` (máximo 20; `url` https, o `http://localhost` mientras se desarrolla). Studio abre cada uno en un marco aislado junto al editor y le habla con `postMessage`; el protocolo está en el README de `stuvgraph-app`.

## Productos de StuvCommerce `/api/v1/commerce/products`
La tienda se conecta en `PATCH /settings/integrations` con `stuvcommerce_store_key` (clave pública `sck_…`) y `stuvcommerce_enabled` (Studio › Settings › Store). La dirección de StuvCommerce la fija la plataforma: `STUVCOMMERCE_API_URL`, por defecto `https://shop.stuvvion.com`.

`GET /commerce/products?query=&page=` busca entre los productos a la venta; con `ids=` (máximo 50) devuelve esos, en ese orden. Requiere `entries:read`. Responde 409 si no hay tienda conectada, 422 si StuvCommerce rechaza la clave y 503 si no responde.

Un campo de tipo `product` guarda solo la lista de ids. El sitio lee nombre, precio y existencias directamente de la tienda (`createStore` en el SDK).

## Lectura pública `/api/v1/public/content/{projectId}`
Lo publicado de los tipos con `publicRead` se lee **sin clave API**, desde cualquier origen. Se activa por tipo: `PUT /content-types/{apiId}` con `publicRead: true` (o en el panel, Settings › API › Public content). Por defecto ningún tipo es público, y uno que no lo es responde 404.

| Método | Ruta | Parámetros |
|---|---|---|
| GET | `/{type}` | `locale`, `filter[slug]`, `sort` (por defecto `-publishedAt`), `page[number]`, `page[size]` |
| GET | `/{type}/{idOrSlug}` | `locale` |

El idioma va en la URL, no en cabeceras, para que cualquier CDN pueda guardar la respuesta. `Cache-Control: public, max-age=60, stale-while-revalidate=3600` y `ETag` (`If-None-Match` responde 304). Un cambio tarda como mucho 75 s en verse, más lo que tarde el CDN que se ponga delante. No devuelve borradores, autores ni versiones anteriores.

## Medios `/api/v1/media`
Habilidades `media:read`, `media:upload`, `media:update`, `media:delete` (EDITOR y superiores: todas; VIEWER: lectura). Los archivos van directo a un bucket S3 privado; la API no transporta bytes.

| Método | Ruta | Qué hace |
|---|---|---|
| POST | `/media/uploads` | `{fileName, mimeType, size, folder?, title?}` → crea el medio `pending` y devuelve `meta.upload = {method:"PUT", url, headers, expiresAt}` (10 min) |
| PUT | `meta.upload.url` (S3) | El cliente sube el archivo con exactamente las cabeceras `headers` |
| POST | `/media/{id}/complete` | Verifica en S3 tamaño y tipo; si no coinciden borra el objeto y responde 422. Queda `ready` y emite `media.uploaded` |
| GET | `/media` | `filter[folder]`, `filter[search]`, `page[number]`, `page[size]` |
| GET | `/media/folders` | Carpetas usadas |
| GET/PATCH/DELETE | `/media/{id}` | Ver / cambiar `folder`, `title`, `alt` (`{"es": "..."}`) / borrar (emite `media.deleted`) |
| GET | `/public/media/{id}/{fileName}` | **Sin credencial**: 302 a una URL temporal de S3 (1 h). Es la `url` estable de cada medio |

### Imágenes a medida
La `url` pública admite parámetros; sin ellos se entrega el original.

| Parámetro | Valores |
|---|---|
| `w` | Ancho. Se ajusta al siguiente de 64, 128, 256, 384, 640, 828, 1080, 1200, 1920, 2560. Nunca se amplía |
| `ar` | Proporción con recorte en la zona con más contenido: `1:1`, `4:3`, `3:2`, `16:9`, `1.91:1`, `3:4`, `2:3`, `9:16` |
| `fm` | `auto` (WebP si el navegador lo acepta), `webp`, `jpg`, `png`. Por defecto, el formato original (GIF y AVIF pasan a WebP) |
| `q` | Calidad: 50, 65, 75 (por defecto) u 85 |

Ejemplo: `…/public/media/{id}/foto.jpg?w=828&ar=16:9&fm=auto`. La primera petición genera la versión con libvips y la guarda en el bucket (`…/variants/`); se borran con el archivo. Originales de más de 30 MB o 50 megapíxeles, SVG y cualquier fallo de conversión entregan el original.

Tipos permitidos: imágenes (jpeg, png, gif, webp, avif, svg), pdf, texto/csv/json, mp4/webm, audio mpeg/ogg/wav. SVG se descarga como adjunto (no se ejecuta en el navegador). Tamaño máximo `MEDIA_MAX_BYTES` (50 MB por defecto). Las subidas sin completar se borran tras 1 día.
Variables: `MEDIA_BUCKET` (sin ella las rutas de medios responden 503), `MEDIA_PUBLIC_BASE_URL` (p. ej. `https://cms.stuvvion.com/v2`). Credenciales: rol IAM de la instancia.

## Observabilidad

Habilidad `observability:read` (roles `OWNER`/`ADMIN`). Se registran las peticiones hechas con clave API, no las del panel. Nunca se guardan cuerpos, cadena de consulta ni IP. La retención es la del plan (`observability.log_retention_days`; 90 días si no la define) y pedir un periodo mayor responde `402`. Cada respuesta lleva `X-Request-Id`.

| Método | Ruta | Qué hace |
|---|---|---|
| GET | `/observability/overview?period=1h\|24h\|7d\|30d` | Totales, periodo anterior, serie temporal, rutas y claves con más tráfico |
| GET | `/observability/logs?period=&status=5xx\|404&method=&route=&q=&beforeId=&limit=` | Peticiones, de más nueva a más antigua; `meta.nextBeforeId` para la página siguiente |
| GET | `/observability/logs/{id}` | Una petición |

GraphQL responde `200` aunque una operación falle, así que esos errores no cuentan como `5xx`.

### Visitas y Web Vitals
Se añade el sitio (habilidad `observability:manage`) y se pega el script en su HTML. El plan limita los sitios (`observability.projects.max`) y la retención es la misma.

```html
<script defer src="https://cms.stuvvion.com/v2/public/observability/sdk.js" data-site="site_…"></script>
```

| Método | Ruta | Qué hace |
|---|---|---|
| GET/POST | `/observability/sites` | Listar / añadir `{"name", "domain"}`. Devuelve `siteKey`, que es pública |
| DELETE | `/observability/sites/{id}` | Borra el sitio y sus datos |
| GET | `/observability/web?period=&site=` | Vistas, visitas, páginas, procedencia, dispositivos y percentil 75 de LCP, INP, CLS, FCP y TTFB |
| GET | `/public/observability/sdk.js` | **Sin credencial**: el script |
| POST | `/public/observability/events` | **Sin credencial**: lo llama el script. `202`; `401` clave desconocida; `403` otro dominio; `413` más de 64 KB; `429` más de 600 envíos por minuto y sitio |

- Una **visita** es una vista que llega desde otro dominio o sin procedencia. No se cuentan visitantes únicos: haría falta identificarlos.
- Sin cookies. Solo si el sitio tiene pruebas A/B en marcha guarda en `localStorage` qué variante le tocó a cada visitante (`stuvgraph:ab:<id>`). No se guardan IP, navegador ni cadena de consulta; de la procedencia, solo el dominio.
- Solo se aceptan envíos desde el dominio registrado y sus subdominios. Si el sitio usa `Content-Security-Policy`, debe permitir el dominio de la API en `script-src` y `connect-src`.

## GraphQL `/graphql`
Esquema en `src/main/resources/graphql/schema.graphqls` (cada campo con su descripción). Misma lógica, permisos y visibilidad que REST.

| Área | Consultas | Mutaciones |
|---|---|---|
| Contenido | `entries`, `entry`, `entryVersions`, `semanticSearch`, `contentLocales` | `createEntry`, `updateEntry`, `publishEntry`, `setEntryStatus`, `restoreEntryVersion`, `deleteEntry` |
| Contenido con nombre propio | `posts`, `post`, `pages`, `page`, `legals`, `legal`, `categories`, `category` (con `parent` y `children`) | las de entradas |
| Tipos y grupos de campos | `contentTypes`, `contentType` (`fieldDefinitions` tipadas con `subFields`, `options`, `instructions`…) | `createContentType`, `updateContentType`, `deleteContentType`, `bootstrapContentTypes` |
| Medios | `media`, `mediaItem`, `mediaFolders` | `startMediaUpload`, `completeMediaUpload`, `updateMedia`, `deleteMedia` |
| Panel | `settings`, `session`, `projects`, `apiKeys`, `webhooks`, `webhook`, `webhookEvents`, `webhookDeliveries`, `backups`, `insights`, `seoChecks`, `seoCheck`, `aiCredits` | `updateSettings`, `createProject`, `updateProject`, `revokeApiKey`, `createWebhook`, `updateWebhook`, `rotateWebhookSecret`, `testWebhook`, `deleteWebhook`, `runBackup`, `deleteBackup`, `detectInsights` |
| IA | | `aiGenerate`, `aiGenerateEntry`, `aiRewrite`, `aiTranslate`, `aiSeo`, `aiProposeContentType` |

`Entry` añade a `values` lo que el CMS PHP daba tipado: `title`, `seoMeta`, `availableLocales`, `type` y `sections { order component group { … } data media { field row url mimeType alt } }`.
Solo por REST: crear claves API, descargar copias, IA en streaming y texto alternativo de imágenes.
Profundidad ≤ 12, complejidad ≤ 200, introspección desactivada en producción (`GRAPHQL_INTROSPECTION=false`). Los errores llevan `extensions.code` igual que REST.

## Esquema de grupos de campos
`GET /schema` devuelve los grupos de campos activos (`locales`, `default_locale`, `groups[].fields[]` con `sub_fields`), como el PHP. `GET /schema?format=typescript`
genera las interfaces de los bloques de `values.sections`, discriminados por `__component`.

## Compatibilidad con el CMS PHP (solo lectura)
Para que los sitios actuales no cambien nada en el corte, el servicio responde las rutas JSON:API del CMS Laravel
sobre el contenido importado, con la misma clave API (`Authorization: Bearer cms_…`):

| Ruta | Atributos | Filtros |
|---|---|---|
| `GET /api/v1/posts[/{id}]` | `title`, `content`, `slug`, `status`, `seo`, `sections`, `publishedAt`, `createdAt`, `updatedAt` | `filter[id]`, `filter[slug]`, `filter[status]` |
| `GET /api/v1/pages[/{id}]` | igual sin `publishedAt` | igual |
| `GET /api/v1/cpt-entries[/{id}]` | `title`, `slug`, `status`, `sections` + relación `cpts` | `filter[id]`, `filter[slug]`, `filter[status]`, `filter[cptId]` |
| `GET /api/v1/legals[/{id}]` | `title`, `slug`, `content`, `isEnabled` | `filter[id]` |
| `GET /api/v1/categories[/{id}]` | `name`, `slug`, `description`, `position`, `isEnabled` + relación `parent` | `filter[id]`, `filter[slug]` |

- `id` es el id numérico del PHP (o el UUID para contenido creado después). `sections` mantiene `cpt_id`, `group_slug`,
  `group_title`, `order` y `data` con los nombres de campo originales; las imágenes importadas apuntan a `/api/v1/public/media/…`.
- Idioma: `?locale=`, `X-Locale` o `Accept-Language` (`es-ES,en;q=0.8` → `es`); si no está activo, el idioma por defecto.
- `sort` (`createdAt`, `updatedAt`, `publishedAt`, `slug`, con `-` descendente) y `page[number]`/`page[size]` con
  `meta.page` y `links` como laravel-json-api. Sin `page`, devuelve todo (hasta 1000).
- Visibilidad: sin `drafts:read` solo se ve lo publicado. Diferencia deliberada: `cpt-entries` también se filtra (el PHP mostraba borradores).
- Fechas con el formato de Carbon (`2026-01-01T10:00:00.000000Z`), `Content-Type: application/vnd.api+json`.
- Archivos: `GET /public/media/legacy/{id}/{archivo}` (público) resuelve las URLs `/storage/{id}/…` del PHP, también las de sus conversiones; exige el nombre correcto.
- Las demás rutas del PHP no se replican con su forma antigua; su equivalente es:

| PHP | StuvGraph 2 |
|---|---|
| `cpts`, `cpt-definitions` | `GET /content-types`, `GET /schema` · GraphQL `contentTypes { fieldDefinitions }` |
| `settings` | `GET /settings` · GraphQL `settings` |
| `media-folders`, `media-libraries` | `GET /media`, `GET /media/folders` · GraphQL `media`, `mediaFolders` |
| `webhooks/docs` | `GET /webhooks/events` · GraphQL `webhookEvents` |
| `users`, `teams`, roles, permisos, invitaciones, plugins | Management (identidad y organizaciones) · GraphQL `session`, `projects` |
| Observabilidad, analítica SEO y Search Console | sin equivalente; no forman parte de la API de contenido |

## Studio: entrada desde Manager (SSO)

`POST /api/v1/sso/exchange` (público) `{"code":"<código de ?code=>"}` → `200 {"accessToken","tokenType":"Bearer","expiresIn",user:{id,email,displayName,role,organizationId,organizationSlug,organizationName}}`
o `401 {"code":"invalid_code"}`. stuvgraph-api canjea el código en Management (`POST /api/v1/tenant/sso/validate`, cuenta de
servicio `stuvvion-stuvgraph` con scope `tenant:sso:validate`) y emite una sesión de Studio: JWT HS256, issuer
`stuvgraph-studio`, mismos claims que el de cliente de Management (`sub`, `org_id`, `role`), 8 h (`stuvgraph.studio.session-ttl`),
sin refresh. La clave se deriva de `STUVGRAPH_ENCRYPTION_KEY`; sin ella responde `503`. Esa sesión se usa como cualquier
JWT de panel (`Authorization: Bearer` + `X-Project-Id`). CORS admite `X-Correlation-Id`.

## Documentación pública

- REST: OpenAPI y Swagger UI se publican solo si `API_DOCS_ENABLED=true` (producción: `true` en `graph-api`, ver compose de infra).
  Con `API_PUBLIC_BASE_URL` (por defecto, `MEDIA_PUBLIC_BASE_URL`) las rutas se publican como `/v2/{recurso}`. Cada operación nueva necesita título en `OpenApiConfig.SUMMARIES` (lo comprueba una prueba).
- GraphQL: la introspección se controla con `GRAPHQL_INTROSPECTION`. Producción la mantiene en `false`; no habilitarla sin revisar el riesgo de exposición del esquema.
- El portal de desarrolladores (`stuvvion.com/{lang}/docs/rest|graphql`) enlaza a estas fuentes; la clave de API no se documenta en público.
