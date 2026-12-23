package org.stuvvion.stuvgraph.studio.application

import java.time.Clock
import java.time.Duration
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.content.application.ListEntriesCommand
import org.stuvvion.stuvgraph.content.domain.ContentKind
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.EntryStatus
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException
import org.stuvvion.stuvgraph.shared.domain.QuotaExceededException
import org.stuvvion.stuvgraph.shared.domain.SecretCipher
import org.stuvvion.stuvgraph.studio.domain.CommerceSettings
import org.stuvvion.stuvgraph.studio.domain.PluginRules
import org.stuvvion.stuvgraph.studio.domain.SeoAnalyzer
import org.stuvvion.stuvgraph.studio.domain.SeoInput
import org.stuvvion.stuvgraph.studio.domain.SeoReport
import org.stuvvion.stuvgraph.studio.domain.SettingsPolicy

/** Solo propietarios y administradores (habilidad `*`) gestionan ajustes, copias y auditorías. */
private fun ProjectContext.requireManage() {
    if (!can("settings:manage")) throw ForbiddenOperationException("only owners and admins can manage project settings")
}

class SettingsService(private val repo: SettingsRepository, private val cipher: SecretCipher, private val codec: StudioCodec) {
    /** Todas las secciones en su vista pública (los secretos solo como `<clave>_configured`). */
    suspend fun all(ctx: ProjectContext): Map<String, Map<String, Any?>> {
        val stored = repo.all(ctx.projectId)
        return stored.mapValues { (_, s) -> SettingsPolicy.view(s.data, secretKeys(s)) }
    }

    suspend fun update(ctx: ProjectContext, section: String, data: Map<String, Any?>): Map<String, Any?> {
        ctx.requireManage()
        val name = SettingsPolicy.section(section)
        if (name == "plugins" && "items" in data) PluginRules.check(data["items"])
        if (name == CommerceSettings.SECTION) CommerceSettings.check(data)
        val (public, secrets) = SettingsPolicy.split(data)
        val current = repo.find(ctx.projectId, name)
        val merged = (current?.data.orEmpty() + public)
        val oldSecrets = current?.secretsEnc?.let { codec.readJson(cipher.decrypt(it)) }.orEmpty()
        val allSecrets = oldSecrets + secrets
        repo.save(ctx.projectId, name, merged, allSecrets.takeIf { it.isNotEmpty() }?.let { cipher.encrypt(codec.writeJson(it)) }, ctx.actor)
        return SettingsPolicy.view(merged, allSecrets.keys)
    }

    /** Valor público de una clave (p. ej. retención de copias). */
    suspend fun value(projectId: UUID, section: String, key: String): Any? = repo.find(projectId, section)?.data?.get(key)

    private fun secretKeys(s: StoredSettings): Set<String> =
        s.secretsEnc?.let { runCatching { codec.readJson(cipher.decrypt(it)).keys }.getOrDefault(emptySet()) }.orEmpty()
}

class SeoService(private val checks: SeoCheckRepository, private val fetcher: PageFetcher) {
    fun analyze(input: SeoInput): SeoReport = SeoAnalyzer.analyze(input)

    /** Descarga una página pública para auditarla (el panel calcula el informe con el mismo algoritmo del CMS). */
    suspend fun fetch(ctx: ProjectContext, url: String): FetchedPage {
        ctx.require("entries:read")
        val target = url.trim().let { if (Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(it)) it else "https://$it" }
        if (checks.countToday(ctx.projectId) >= DAILY_LIMIT) throw QuotaExceededException("daily limit of $DAILY_LIMIT SEO checks reached")
        return fetcher.fetch(target)
    }

    /** Guarda el resultado de una auditoría en el historial del proyecto. */
    suspend fun save(ctx: ProjectContext, url: String, score: Int, result: Map<String, Any?>): SeoCheck {
        ctx.require("entries:read")
        if (score !in 0..100) throw InvalidInputException("invalid score", mapOf("score" to "0-100"))
        return checks.insert(ctx.projectId, url.take(2000), "done", score, result, null, ctx.actor)
    }

    suspend fun list(ctx: ProjectContext) = checks.list(ctx.projectId, 10)
    suspend fun get(ctx: ProjectContext, id: UUID) = checks.find(ctx.projectId, id) ?: throw NotFoundException("seo check $id")

    companion object { const val DAILY_LIMIT = 60 }
}

/**
 * Recomendaciones sobre el contenido (AI Insights del panel): SEO incompleto, textos cortos, imágenes sin alt, títulos
 * duplicados y borradores olvidados. Reglas deterministas, sin coste de IA; se recalculan bajo demanda.
 */
class InsightService(private val content: ContentService, private val repo: InsightRepository, private val clock: Clock) {
    suspend fun list(ctx: ProjectContext) = repo.list(ctx.projectId)

    suspend fun detect(ctx: ProjectContext): List<Insight> {
        val types = content.listTypes(ctx).filter { it.kind == ContentKind.COLLECTION && it.fields.any { f -> f.name == "title" } }
        val found = mutableListOf<NewInsight>()
        val titles = hashMapOf<String, MutableList<Entry>>()
        val now = clock.instant()
        for (t in types) {
            for (e in allEntries(ctx, t.apiId)) {
                val values = e.data.values.firstOrNull().orEmpty()
                val title = (values["title"] as? String).orEmpty()
                val html = (values["content"] as? String).orEmpty()
                val label = title.ifBlank { e.slug ?: e.id.toString() }
                titles.getOrPut("${t.apiId}:${title.lowercase().trim()}") { mutableListOf() }.takeIf { title.isNotBlank() }?.add(e)
                val description = (e.seo?.get("description") ?: e.seo?.get("metaDescription") ?: e.seo?.get("meta_description")) as? String
                if (e.status == EntryStatus.PUBLISHED && description.isNullOrBlank()) {
                    found += NewInsight("seo_missing_description", "warning", "Falta la meta descripción", "«$label» está publicado sin meta descripción: los buscadores mostrarán un fragmento al azar.", e.id, t.apiId, mapOf("slug" to e.slug))
                }
                if (html.isNotEmpty()) {
                    val report = SeoAnalyzer.analyze(SeoInput(title, description, html, slug = e.slug))
                    val words = report.stats["words"] as Int
                    if (e.status == EntryStatus.PUBLISHED && words in 1..149) found += NewInsight("thin_content", "info", "Contenido corto", "«$label» tiene $words palabras; los textos de más de 300 posicionan mejor.", e.id, t.apiId, mapOf("words" to words))
                    val noAlt = report.stats["imagesWithoutAlt"] as Int
                    if (noAlt > 0) found += NewInsight("images_without_alt", "warning", "Imágenes sin texto alternativo", "«$label» tiene $noAlt imágenes sin alt (accesibilidad y SEO).", e.id, t.apiId, mapOf("count" to noAlt))
                }
                if (title.length > 70) found += NewInsight("long_title", "info", "Título largo", "«${label.take(60)}…» tiene ${title.length} caracteres; en Google se cortará a partir de ~60.", e.id, t.apiId, emptyMap())
                if (e.status == EntryStatus.DRAFT && Duration.between(e.updatedAt, now).toDays() > 30) {
                    found += NewInsight("stale_draft", "info", "Borrador olvidado", "«$label» lleva ${Duration.between(e.updatedAt, now).toDays()} días como borrador.", e.id, t.apiId, emptyMap())
                }
            }
        }
        titles.values.filter { it.size > 1 }.forEach { dup ->
            found += NewInsight("duplicate_title", "critical", "Títulos duplicados", "${dup.size} entradas comparten el título «${(dup.first().data.values.firstOrNull()?.get("title") as? String).orEmpty()}».", dup.first().id, dup.first().contentTypeApiId, mapOf("entries" to dup.map { it.id.toString() }))
        }
        repo.replaceAll(ctx.projectId, found.take(500))
        return repo.list(ctx.projectId)
    }

    private suspend fun allEntries(ctx: ProjectContext, type: String): List<Entry> {
        val out = mutableListOf<Entry>()
        var page = 1
        while (out.size < 2000) {
            val p = content.listEntries(ctx, type, ListEntriesCommand(null, null, null, null, page, ContentService.MAX_PAGE_SIZE))
            out += p.items
            if (p.items.size < ContentService.MAX_PAGE_SIZE) break
            page++
        }
        return out
    }
}

/** Copias de seguridad del contenido del proyecto (tipos y entradas en todos los idiomas y estados). */
class BackupService(
    private val content: ContentService,
    private val repo: BackupRepository,
    private val settings: SettingsService,
    private val codec: StudioCodec,
    private val clock: Clock,
) {
    suspend fun list(ctx: ProjectContext): List<BackupInfo> { ctx.requireManage(); return repo.list(ctx.projectId) }

    suspend fun run(ctx: ProjectContext): BackupInfo {
        ctx.requireManage()
        val types = content.listTypes(ctx)
        val entries = types.filter { it.kind != ContentKind.COMPONENT }.flatMap { t ->
            val out = mutableListOf<Entry>(); var page = 1
            while (true) {
                val p = content.listEntries(ctx, t.apiId, ListEntriesCommand(null, null, null, null, page, ContentService.MAX_PAGE_SIZE))
                out += p.items
                if (p.items.size < ContentService.MAX_PAGE_SIZE || out.size >= 50_000) break
                page++
            }
            out
        }
        val now = clock.instant()
        val doc = mapOf(
            "format" to "stuvgraph-backup", "version" to 1, "createdAt" to now.toString(), "projectId" to ctx.projectId.toString(),
            "contentTypes" to types.map { mapOf("apiId" to it.apiId, "name" to it.name, "description" to it.description, "kind" to it.kind.name, "fields" to it.fields, "meta" to it.meta) },
            "entries" to entries.map {
                mapOf("id" to it.id.toString(), "contentType" to it.contentTypeApiId, "slug" to it.slug, "status" to it.status.name, "data" to it.data, "seo" to it.seo,
                    "publishedAt" to it.publishedAt?.toString(), "createdAt" to it.createdAt.toString(), "updatedAt" to it.updatedAt.toString())
            },
            "settings" to settings.all(ctx),
        )
        val name = "stuvgraph-backup-" + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(now) + ".json.gz"
        val info = repo.insert(ctx.projectId, name, codec.pack(doc), entries.size, types.size, ctx.actor)
        val keep = (settings.value(ctx.projectId, "backups", "retention") as? Number)?.toInt()?.coerceIn(1, 50) ?: 10
        repo.prune(ctx.projectId, keep)
        return info
    }

    suspend fun download(ctx: ProjectContext, id: UUID): Pair<BackupInfo, ByteArray> {
        ctx.requireManage()
        return repo.payload(ctx.projectId, id) ?: throw NotFoundException("backup $id")
    }

    suspend fun delete(ctx: ProjectContext, id: UUID) {
        ctx.requireManage()
        if (!repo.delete(ctx.projectId, id)) throw NotFoundException("backup $id")
    }
}
