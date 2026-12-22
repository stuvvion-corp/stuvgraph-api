package org.stuvvion.stuvgraph.importer.application

import java.security.SecureRandom
import java.time.Clock
import java.util.Base64
import java.util.UUID
import org.stuvvion.stuvgraph.importer.domain.EntryDraft
import org.stuvvion.stuvgraph.importer.domain.LegacyApiKey
import org.stuvvion.stuvgraph.importer.domain.LegacyMapping
import org.stuvvion.stuvgraph.importer.domain.LegacyMedia
import org.stuvvion.stuvgraph.importer.domain.LegacyPlanner
import org.stuvvion.stuvgraph.importer.domain.LegacySetting
import org.stuvvion.stuvgraph.importer.domain.LegacySnapshot
import org.stuvvion.stuvgraph.importer.domain.LegacyTeam
import org.stuvvion.stuvgraph.importer.domain.LegacyWebhook
import org.stuvvion.stuvgraph.importer.domain.TypeDraft
import org.stuvvion.stuvgraph.media.domain.MediaPolicy
import org.stuvvion.stuvgraph.shared.domain.SecretCipher
import org.stuvvion.stuvgraph.webhooks.domain.WebhookEvents
import org.stuvvion.stuvgraph.webhooks.domain.WebhookUrlPolicy

// ---- Puertos -------------------------------------------------------------------------------------------------------

/** Lee la base del CMS Laravel (solo lectura). */
fun interface LegacySource { suspend fun snapshot(): LegacySnapshot }

/** Archivos de medios del CMS Laravel (`storage/app/public/{id}/{file}`). */
fun interface LegacyFiles { suspend fun read(media: LegacyMedia): ByteArray? }

/** Sube un objeto al bucket de medios. */
interface MediaUploader {
    val configured: Boolean
    suspend fun put(key: String, bytes: ByteArray, contentType: String)
}

data class ExistingAsset(val id: UUID, val size: Long, val ready: Boolean)
data class ImportedAsset(val id: UUID, val legacyId: Long, val fileName: String, val mimeType: String, val size: Long, val storageKey: String, val folder: String, val title: String?, val alt: Map<String, String>)

data class ExistingRows(
    val projectId: UUID, val types: Map<String, UUID>, val entries: Map<String, UUID>, val apiKeyHashes: Set<String>, val webhooks: Set<Long>,
)

/** Escrituras idempotentes en StuvGraph 2 (todas por clave heredada). */
interface ImportSink {
    /** Lo que ya existe del proyecto, para el modo «solo lo que falta». Null = el equipo aún no se importó. */
    suspend fun existing(team: LegacyTeam): ExistingRows?
    /** Completa los metadatos de editor que falten en un tipo ya importado, sin cambiar los que tenga. */
    suspend fun fillTypeMeta(projectId: UUID, type: TypeDraft)
    /** Añade a una sección de ajustes las claves que aún no existan (nunca sobrescribe). */
    suspend fun fillSettings(projectId: UUID, section: String, values: Map<String, Any?>)
    suspend fun upsertProject(team: LegacyTeam, organizationId: UUID): UUID
    suspend fun upsertType(projectId: UUID, type: TypeDraft): UUID
    suspend fun upsertEntry(projectId: UUID, typeId: UUID, entry: EntryDraft): UUID
    suspend fun setReference(projectId: UUID, entryId: UUID, locale: String, field: String, targetId: UUID)
    suspend fun upsertApiKey(projectId: UUID, key: LegacyApiKey, abilities: List<String>): Boolean
    /** `replaceSecret` = false conserva el secreto ya importado (el PHP no tenía; no se regenera en cada pasada). */
    suspend fun upsertWebhook(projectId: UUID, hook: LegacyWebhook, events: Set<String>, active: Boolean, secretEnc: String, replaceSecret: Boolean)
    suspend fun findAsset(projectId: UUID, legacyId: Long): ExistingAsset?
    suspend fun upsertAsset(projectId: UUID, asset: ImportedAsset)
    /** Pide indexar la entrada para búsqueda semántica (evento interno, no dispara webhooks). */
    suspend fun requestIndex(projectId: UUID, entryId: UUID)
    suspend fun counts(projectId: UUID): Map<String, Long>
}

// ---- Informe -------------------------------------------------------------------------------------------------------

data class TeamReport(
    val teamId: Long, val teamSlug: String, var projectId: UUID? = null, var skipped: String? = null,
    val source: MutableMap<String, Int> = linkedMapOf(), val imported: MutableMap<String, Int> = linkedMapOf(),
    var target: Map<String, Long> = emptyMap(), val warnings: MutableList<String> = mutableListOf(),
)

data class ImportReport(val dryRun: Boolean, val teams: List<TeamReport>) {
    /** El corte exige que no haya equipos omitidos ni diferencias de conteo. */
    val ok: Boolean get() = teams.all { t -> t.skipped == null && t.source.all { (k, v) -> (t.imported[k] ?: 0) >= v } }
}

data class ImportOptions(
    val dryRun: Boolean = false, val defaultOrganizationId: UUID? = null, val includeMedia: Boolean = true, val teamIds: Set<Long> = emptySet(),
    /** Crea solo lo que no exista: nada de lo editado en el panel nuevo se sobrescribe. */
    val onlyMissing: Boolean = false,
)

/**
 * Importa el CMS Laravel en StuvGraph 2. Idempotente: se puede repetir (cada fila se busca por su id heredado),
 * y el PHP sigue siendo la fuente de verdad hasta el corte. No emite eventos públicos (los webhooks no se disparan).
 */
class LegacyImporter(
    private val source: LegacySource,
    private val sink: ImportSink,
    private val files: LegacyFiles,
    private val uploader: MediaUploader,
    private val cipher: SecretCipher,
    private val clock: Clock,
) {
    private val random = SecureRandom()

    suspend fun run(options: ImportOptions = ImportOptions()): ImportReport {
        val snap = source.snapshot()
        val planner = LegacyPlanner(snap, clock.instant())
        val reports = mutableListOf<TeamReport>()
        for (team in snap.teams.filter { options.teamIds.isEmpty() || it.id in options.teamIds }) {
            val r = TeamReport(team.id, team.slug); reports += r
            val plan = planner.plan(team)
            r.warnings += plan.warnings
            r.source["contentTypes"] = plan.types.size
            r.source["entries"] = plan.entries.size
            val keys = snap.apiKeys.filter { it.teamId == team.id }
            val hooks = snap.webhooks.filter { it.teamId == team.id }
            val media = if (options.includeMedia) snap.media.filter { it.teamId == team.id } else emptyList()
            r.source["apiKeys"] = keys.count { LegacyMapping.abilities(it.abilities).first.isNotEmpty() }; r.source["webhooks"] = hooks.size; r.source["media"] = media.size

            val org = team.organizationId ?: options.defaultOrganizationId
            if (org == null) { r.skipped = "el equipo no está vinculado a una organización de Management (teams.management_organization_id)"; continue }
            if (options.dryRun) continue

            val have = if (options.onlyMissing) sink.existing(team) else null
            val projectId = have?.projectId ?: sink.upsertProject(team.copy(locales = plan.locales), org); r.projectId = projectId
            val typeIds = plan.types.associate { t ->
                t.apiId to (have?.types?.get(t.apiId)?.also { sink.fillTypeMeta(projectId, t) } ?: sink.upsertType(projectId, t))
            }
            r.imported["contentTypes"] = typeIds.size

            val entryIds = hashMapOf<String, UUID>()
            for (e in plan.entries) {
                have?.entries?.get(e.legacyRef)?.let { entryIds[e.legacyRef] = it }
                if (e.legacyRef in entryIds) continue
                val id = runCatching { sink.upsertEntry(projectId, typeIds.getValue(e.typeApiId), e) }
                    .getOrElse { ex -> r.warnings += "${e.legacyRef}: no se pudo escribir (${ex.message?.take(200)})"; null } ?: continue
                entryIds[e.legacyRef] = id
                sink.requestIndex(projectId, id)
            }
            for (e in plan.entries.filter { have?.entries?.containsKey(it.legacyRef) != true }) for ((field, targetRef) in e.pendingReferences) {
                val target = entryIds[targetRef]
                if (target == null) r.warnings += "${e.legacyRef}: referencia $field → $targetRef no encontrada"
                else entryIds[e.legacyRef]?.let { sink.setReference(projectId, it, team.defaultLocale, field, target) }
            }
            r.imported["entries"] = entryIds.size

            var k = 0
            for (key in keys) {
                val (abilities, dropped) = LegacyMapping.abilities(key.abilities)
                if (dropped.isNotEmpty()) r.warnings += "api_keys:${key.id} (${key.name}): permisos sin equivalente descartados: ${dropped.joinToString()}"
                if (abilities.isEmpty()) { r.warnings += "api_keys:${key.id} (${key.name}): sin permisos de contenido — no se importa"; continue }
                if (have != null && key.tokenHash.lowercase() in have.apiKeyHashes) { k++; continue }
                if (sink.upsertApiKey(projectId, key, abilities)) k++ else r.warnings += "api_keys:${key.id}: el token ya existe en otro proyecto — omitida"
            }
            r.imported["apiKeys"] = k

            for (h in hooks) {
                if (have != null && h.id in have.webhooks) continue
                val (events, dropped) = LegacyMapping.webhookEvents(h.events, WebhookEvents.CATALOG)
                if (dropped.isNotEmpty()) r.warnings += "webhooks:${h.id} (${h.name}): eventos sin equivalente: ${dropped.joinToString()}"
                var active = h.active
                val urlOk = runCatching { WebhookUrlPolicy.check(h.url, allowInternal = false) }.isSuccess
                if (!urlOk) { active = false; r.warnings += "webhooks:${h.id} (${h.name}): URL no permitida (solo https público) — importado desactivado" }
                val finalEvents = events.ifEmpty { active = false; r.warnings += "webhooks:${h.id}: sin eventos válidos — importado desactivado con entry.*"; setOf("entry.*") }
                val secret = h.secret?.takeIf { it.isNotBlank() } ?: run {
                    r.warnings += "webhooks:${h.id} (${h.name}): no tenía secreto; se generó uno nuevo (el receptor debe actualizarlo)"
                    "whsec_" + ByteArray(24).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
                }
                sink.upsertWebhook(projectId, h, finalEvents, active, cipher.encrypt(secret), replaceSecret = !h.secret.isNullOrBlank())
            }
            r.imported["webhooks"] = hooks.size

            r.imported["media"] = importMedia(projectId, media, r, team.defaultLocale)
            importSettings(projectId, snap.settings.filter { it.teamId == team.id }, r)
            r.target = sink.counts(projectId)
        }
        return ImportReport(options.dryRun, reports)
    }

    /** Ajustes no secretos del equipo, solo claves que aún no existan. Las credenciales se vuelven a escribir en el panel. */
    private suspend fun importSettings(projectId: UUID, settings: List<LegacySetting>, r: TeamReport) {
        val (sections, skipped) = LegacyMapping.settings(settings)
        for ((section, values) in sections) sink.fillSettings(projectId, section, values)
        if (skipped.isNotEmpty()) r.warnings += "settings: no se importan (credenciales o grupos sin equivalente): ${skipped.joinToString()}"
    }

    private suspend fun importMedia(projectId: UUID, media: List<LegacyMedia>, r: TeamReport, locale: String): Int {
        if (media.isEmpty()) return 0
        if (!uploader.configured) { r.warnings += "medios: MEDIA_BUCKET no configurado — ${media.size} archivos sin importar"; return 0 }
        var done = 0
        for (m in media) {
            val mime = m.mimeType?.lowercase()?.substringBefore(';')?.trim()
            if (mime == null || mime !in MediaPolicy.ALLOWED_TYPES) { r.warnings += "media:${m.id} (${m.fileName}): tipo $mime no permitido — omitido"; continue }
            if (m.disk != "public") { r.warnings += "media:${m.id}: disco ${m.disk} no soportado — omitido"; continue }
            val existing = sink.findAsset(projectId, m.id)
            if (existing != null && existing.ready && existing.size == m.size) { done++; continue }
            val bytes = files.read(m)
            if (bytes == null) { r.warnings += "media:${m.id} (${m.fileName}): archivo no encontrado en disco — omitido"; continue }
            val id = existing?.id ?: UUID.randomUUID()
            val name = runCatching { MediaPolicy.fileName(m.fileName) }.getOrElse { "file-${m.id}" }
            val key = MediaPolicy.storageKey(projectId, id, name)
            uploader.put(key, bytes, mime)
            sink.upsertAsset(projectId, ImportedAsset(id, m.id, name, mime, bytes.size.toLong(), key, MediaPolicy.folder(m.folder),
                m.name?.takeIf { it.isNotBlank() }?.take(200), m.alt?.takeIf { it.isNotBlank() }?.let { mapOf(locale to it.take(300)) }.orEmpty()))
            done++
        }
        return done
    }
}
