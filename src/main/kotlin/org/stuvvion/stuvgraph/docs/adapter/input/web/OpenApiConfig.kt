package org.stuvvion.stuvgraph.docs.adapter.input.web

import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.PathItem
import io.swagger.v3.oas.models.Paths
import io.swagger.v3.oas.models.info.Info
import io.swagger.v3.oas.models.media.StringSchema
import io.swagger.v3.oas.models.parameters.Parameter
import io.swagger.v3.oas.models.security.SecurityRequirement
import io.swagger.v3.oas.models.security.SecurityScheme
import io.swagger.v3.oas.models.servers.Server
import io.swagger.v3.oas.models.tags.Tag
import org.springdoc.core.customizers.OpenApiCustomizer
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Presentación del OpenAPI público: nombre, autenticación, secciones y un título legible por operación.
 * Con URL pública configurada (`https://cms.<dominio>/v2`) las rutas se publican como las usa el cliente, `/v2/{recurso}`:
 * Nginx antepone `/api/v1` al reenviar.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "stuvgraph.docs", name = ["enabled"], havingValue = "true")
class OpenApiConfig(@Value("\${stuvgraph.docs.public-base-url:}") publicBase: String) {
    private val base = publicBase.trim().trimEnd('/')

    @Bean
    fun openApi(): OpenAPI = OpenAPI()
        .info(Info().title("StuvGraph API").version("2").description(
            "API REST de StuvGraph, el CMS headless de STUVVION. Autenticación con `Authorization: Bearer <clave cms_…>`; " +
                "las claves se crean en Studio. El idioma se elige con `X-Locale` o `Accept-Language`.",
        ))
        .components(Components().addSecuritySchemes(SCHEME, SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer")
            .description("Clave API `cms_live_…` / `cms_test_…`, o sesión del panel")))
        .addSecurityItem(SecurityRequirement().addList(SCHEME))
        .apply { if (base.isNotEmpty()) servers(listOf(Server().url(base).description("Producción"))) }

    @Bean
    fun openApiPresentation() = OpenApiCustomizer { api ->
        val paths = Paths()
        for ((path, item) in api.paths.toSortedMap()) {
            if (path in HIDDEN) continue
            if (RESOURCE in path) {
                // La capa de compatibilidad es una sola ruta con `{resource}`: se publica cada recurso con su nombre.
                for ((name, title) in LEGACY) legacy(item, name, title, path.endsWith("/{id}")).let { paths.addPathItem(public(path.replace(RESOURCE, name)), it) }
            } else {
                describe(path, item)
                paths.addPathItem(public(path), item)
            }
        }
        api.paths = paths
        val used = paths.values.flatMap { it.readOperations() }.flatMap { it.tags.orEmpty() }.toSet()
        api.tags = SECTIONS.filter { it.name in used }.map { Tag().name(it.name).description(it.description) }
    }

    private fun public(path: String) = if (base.isEmpty()) path else path.removePrefix(API)

    private fun describe(path: String, item: PathItem) {
        val resource = path.removePrefix(API)
        val section = SECTIONS.first { s -> s.matches(resource) }
        item.readOperationsMap().forEach { (method, op) ->
            op.tags = listOf(section.name)
            SUMMARIES["$method $resource"]?.let { op.summary = it }
            if (resource.startsWith("/public/")) op.security = emptyList()
            if (localized(resource)) op.addParametersItem(localeHeader())
        }
    }

    private fun localized(resource: String) = resource.startsWith("/entries/") || resource == "/search"

    private fun legacy(source: PathItem, name: String, title: String, single: Boolean): PathItem {
        val from = source.get
        val op = Operation().tags(listOf(LEGACY_SECTION)).responses(from.responses)
            .summary(if (single) "Obtener: $title" else "Listar: $title")
            .operationId("legacy" + name.split('-').joinToString("") { it.replaceFirstChar(Char::uppercaseChar) } + if (single) "ById" else "")
        if (single) op.addParametersItem(Parameter().name("id").`in`("path").required(true).description("Id numérico del CMS anterior o UUID").schema(StringSchema()))
        else {
            val filters = listOf("filter[id]" to "Ids separados por comas", "filter[slug]" to "Slug exacto", "filter[status]" to "Estado") +
                (if (name == "cpt-entries") listOf("filter[cptId]" to "Id del grupo de campos") else emptyList()) +
                listOf("sort" to "`createdAt`, `updatedAt`, `publishedAt` o `slug`; `-` para descendente", "page[number]" to "Página", "page[size]" to "Tamaño de página (máx. 100)")
            filters.forEach { (n, d) -> op.addParametersItem(Parameter().name(n).`in`("query").description(d).schema(StringSchema())) }
        }
        op.addParametersItem(Parameter().name("locale").`in`("query").description("Idioma, p. ej. `es`").schema(StringSchema()))
        return PathItem().get(op)
    }

    private class Section(val name: String, val description: String, private vararg val prefixes: String) {
        fun matches(resource: String) = prefixes.any { it.isEmpty() || resource == it || resource.startsWith("$it/") }
    }

    companion object {
        private const val API = "/api/v1"
        private const val SCHEME = "bearer"
        private const val RESOURCE = "{resource}"
        private const val LEGACY_SECTION = "Compatibilidad JSON:API"
        /** Rutas internas: entrada desde Manager y publicación del esquema GraphQL. */
        private val HIDDEN = setOf("$API/sso/exchange", "/docs/graphql/schema.graphqls")
        private val LEGACY = linkedMapOf("posts" to "publicaciones", "pages" to "páginas", "legals" to "documentos legales", "categories" to "categorías", "cpt-entries" to "entradas de grupos de campos")
        private fun localeHeader() = Parameter().name("X-Locale").`in`("header").description("Idioma, p. ej. `es`. Por defecto, el del proyecto").schema(StringSchema())

        private val SECTIONS = listOf(
            Section("Contenido", "Entradas de cualquier tipo: leer, crear, traducir, publicar y versionar.", "/entries"),
            Section("Tipos de contenido", "Colecciones, tipos únicos y grupos de campos.", "/content-types", "/schema"),
            Section("Búsqueda", "Búsqueda semántica sobre el contenido publicado.", "/search"),
            Section("Medios", "Biblioteca de archivos y su entrega pública.", "/media", "/public/media"),
            Section("IA", "Generación, reescritura, traducción y consumo. Devuelven borradores.", "/ai"),
            Section("SEO", "Auditorías de páginas.", "/seo"),
            Section("Recomendaciones", "Avisos sobre el contenido.", "/insights"),
            Section("Webhooks", "Avisos firmados a tus sistemas.", "/webhooks"),
            Section("Observabilidad", "Peticiones de tus claves API, y visitas y Web Vitals de tus sitios.", "/observability", "/public/observability"),
            Section("Ajustes", "Configuración del proyecto.", "/settings"),
            Section("Proyectos y sesión", "Solo con sesión del panel.", "/projects", "/session"),
            Section("Claves API", "Solo con sesión del panel.", "/api-keys"),
            Section("Copias de seguridad", "Copias del contenido del proyecto.", "/backups"),
            Section(LEGACY_SECTION, "Rutas de solo lectura del CMS anterior, con los mismos ids y forma. Para integraciones nuevas usa «Contenido».", "/__legacy"),
            Section("Otros", "Otras operaciones.", ""),
        )

        /** Título de cada operación. `OpenApiIntegrationTest` falla si se añade una ruta sin título. */
        private val SUMMARIES = mapOf(
            "GET /entries/{type}" to "Listar entradas",
            "POST /entries/{type}" to "Crear una entrada",
            "GET /entries/{type}/{idOrSlug}" to "Obtener una entrada por id o slug",
            "PATCH /entries/{type}/{id}" to "Actualizar una entrada en un idioma",
            "DELETE /entries/{type}/{id}" to "Borrar una entrada",
            "POST /entries/{type}/{id}/publish" to "Publicar o programar",
            "POST /entries/{type}/{id}/preview" to "Crear un enlace de vista previa",
            "POST /entries/{type}/{id}/status" to "Cambiar el estado editorial",
            "GET /entries/{type}/{id}/versions" to "Listar versiones",
            "POST /entries/{type}/{id}/versions/{version}/restore" to "Restaurar una versión",
            "GET /entries/{type}/{id}/related" to "Contenido relacionado",
            "GET /content-types" to "Listar tipos de contenido",
            "POST /content-types" to "Crear un tipo de contenido",
            "GET /content-types/{apiId}" to "Obtener un tipo de contenido",
            "PUT /content-types/{apiId}" to "Actualizar un tipo de contenido",
            "DELETE /content-types/{apiId}" to "Borrar un tipo de contenido",
            "POST /content-types/bootstrap" to "Crear los tipos base que falten",
            "GET /schema" to "Esquema de los grupos de campos (JSON o TypeScript)",
            "GET /search" to "Buscar por significado",
            "GET /media" to "Listar archivos",
            "POST /media/uploads" to "Iniciar una subida",
            "POST /media/{id}/complete" to "Completar una subida",
            "GET /media/folders" to "Listar carpetas",
            "GET /media/{id}" to "Obtener un archivo",
            "PATCH /media/{id}" to "Actualizar carpeta, título o texto alternativo",
            "DELETE /media/{id}" to "Borrar un archivo",
            "GET /public/media/{id}" to "Descargar un archivo (público)",
            "GET /public/media/{id}/{fileName}" to "Descargar un archivo por su URL estable (público)",
            "GET /public/media/legacy/{legacyId}/{path}" to "Descargar un archivo del CMS anterior (público)",
            "POST /ai/generate" to "Generar un texto o los valores de una entrada",
            "POST /ai/generate/stream" to "Generar un texto en streaming (SSE)",
            "POST /ai/rewrite" to "Reescribir un texto",
            "POST /ai/translate" to "Traducir valores",
            "POST /ai/seo" to "Proponer metadatos SEO",
            "POST /ai/alt-text" to "Describir una imagen",
            "POST /ai/content-model" to "Proponer un tipo de contenido",
            "GET /ai/credits" to "Consultar consumo y saldo",
            "POST /ai/credits" to "Añadir saldo",
            "PUT /ai/credits/overage" to "Elegir qué pasa al agotar el plan",
            "POST /seo/analyze" to "Analizar un texto",
            "POST /seo/fetch" to "Descargar una página para auditarla",
            "GET /seo/checks" to "Listar auditorías",
            "POST /seo/checks" to "Guardar una auditoría",
            "GET /seo/checks/{id}" to "Obtener una auditoría",
            "GET /insights" to "Listar recomendaciones",
            "POST /insights/detect" to "Recalcular recomendaciones",
            "GET /webhooks" to "Listar webhooks",
            "POST /webhooks" to "Crear un webhook",
            "GET /webhooks/events" to "Listar eventos disponibles",
            "GET /webhooks/{id}" to "Obtener un webhook",
            "PATCH /webhooks/{id}" to "Actualizar un webhook",
            "DELETE /webhooks/{id}" to "Borrar un webhook",
            "POST /webhooks/{id}/rotate-secret" to "Rotar el secreto",
            "POST /webhooks/{id}/test" to "Enviar un evento de prueba",
            "GET /webhooks/{id}/deliveries" to "Listar entregas",
            "GET /observability/overview" to "Resumen de tráfico, errores y latencia",
            "GET /observability/logs" to "Listar peticiones",
            "GET /observability/logs/{id}" to "Obtener una petición",
            "GET /observability/web" to "Visitas, páginas y Web Vitals",
            "GET /observability/sites" to "Listar sitios",
            "POST /observability/sites" to "Añadir un sitio",
            "DELETE /observability/sites/{id}" to "Borrar un sitio y sus datos",
            "GET /public/observability/sdk.js" to "Script para medir un sitio (público)",
            "POST /public/observability/events" to "Recibir eventos del script (público)",
            "GET /settings" to "Consultar ajustes",
            "PATCH /settings/{section}" to "Actualizar una sección de ajustes",
            "GET /session" to "Consultar la sesión",
            "GET /projects" to "Listar proyectos",
            "POST /projects" to "Crear un proyecto",
            "PATCH /projects/{id}" to "Actualizar un proyecto",
            "GET /api-keys" to "Listar claves API",
            "POST /api-keys" to "Crear una clave API",
            "DELETE /api-keys/{id}" to "Revocar una clave API",
            "GET /backups" to "Listar copias",
            "POST /backups" to "Crear una copia",
            "GET /backups/{id}/download" to "Descargar una copia (gzip)",
            "GET /backups/{id}/content" to "Descargar una copia (JSON)",
            "DELETE /backups/{id}" to "Borrar una copia",
        )
    }
}
