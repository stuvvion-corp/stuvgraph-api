package org.stuvvion.stuvgraph.studio.adapter.input.web

import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.util.UUID
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.stuvgraph.access.adapter.input.web.projectContext
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.content.adapter.input.web.Document
import org.stuvvion.stuvgraph.content.adapter.input.web.Resource
import org.stuvvion.stuvgraph.studio.application.BackupService
import org.stuvvion.stuvgraph.studio.application.InsightService
import org.stuvvion.stuvgraph.studio.application.SeoService
import org.stuvvion.stuvgraph.studio.application.SettingsService
import org.stuvvion.stuvgraph.studio.domain.SeoInput

data class SeoAnalyzeRequest(
    @field:Size(max = 300) val title: String? = null,
    @field:Size(max = 1000) val description: String? = null,
    @field:Size(max = 2_000_000) val html: String? = null,
    @field:Size(max = 100) val keyword: String? = null,
    @field:Size(max = 200) val slug: String? = null,
)
data class SeoFetchRequest(@field:NotBlank @field:Size(max = 2048) val url: String)
data class SeoSaveRequest(@field:NotBlank @field:Size(max = 2048) val url: String, val score: Int, val result: Map<String, Any?> = emptyMap())

/** Módulos del panel migrados del CMS: ajustes del proyecto, herramientas SEO, recomendaciones y copias de seguridad. */
@RestController
@RequestMapping("/api/v1", produces = ["application/json", "application/vnd.api+json"])
class StudioController(
    private val settings: SettingsService,
    private val seo: SeoService,
    private val insights: InsightService,
    private val backups: BackupService,
) {
    // ---- Ajustes
    @GetMapping("/settings")
    suspend fun settings(auth: Authentication) = mapOf("data" to settings.all(auth.projectContext().also { it.require(Abilities.TYPES_READ) }))

    @PatchMapping("/settings/{section}")
    suspend fun updateSettings(auth: Authentication, @PathVariable section: String, @RequestBody body: Map<String, Any?>) =
        mapOf("data" to settings.update(auth.projectContext(), section, body))

    // ---- SEO
    @PostMapping("/seo/analyze")
    suspend fun analyze(auth: Authentication, @Valid @RequestBody body: SeoAnalyzeRequest): Map<String, Any?> {
        auth.projectContext().require(Abilities.ENTRIES_READ)
        return mapOf("data" to seo.analyze(SeoInput(body.title, body.description, body.html, body.keyword, body.slug)))
    }

    @GetMapping("/seo/checks")
    suspend fun checks(auth: Authentication) = Document(seo.list(auth.projectContext().also { it.require(Abilities.ENTRIES_READ) }).map { Resource("seo-check", it.id.toString(), it) })

    /** Descarga segura (SSRF) de la página a auditar: estado, cabeceras, HTML, redirecciones y tiempo de respuesta. */
    @PostMapping("/seo/fetch")
    suspend fun fetch(auth: Authentication, @Valid @RequestBody body: SeoFetchRequest) = mapOf("data" to seo.fetch(auth.projectContext(), body.url))

    @PostMapping("/seo/checks") @ResponseStatus(HttpStatus.CREATED)
    suspend fun saveCheck(auth: Authentication, @Valid @RequestBody body: SeoSaveRequest) =
        seo.save(auth.projectContext(), body.url, body.score, body.result).let { Document(Resource("seo-check", it.id.toString(), it)) }

    @GetMapping("/seo/checks/{id}")
    suspend fun checkDetail(auth: Authentication, @PathVariable id: UUID) =
        seo.get(auth.projectContext().also { it.require(Abilities.ENTRIES_READ) }, id).let { Document(Resource("seo-check", it.id.toString(), it)) }

    // ---- Recomendaciones (AI Insights)
    @GetMapping("/insights")
    suspend fun insights(auth: Authentication) = Document(insights.list(auth.projectContext().also { it.require(Abilities.ENTRIES_READ) }).map { Resource("insight", it.id.toString(), it) })

    @PostMapping("/insights/detect")
    suspend fun detect(auth: Authentication) = Document(insights.detect(auth.projectContext().also { it.require(Abilities.ENTRIES_READ) }).map { Resource("insight", it.id.toString(), it) })

    // ---- Copias de seguridad
    @GetMapping("/backups")
    suspend fun backups(auth: Authentication) = Document(backups.list(auth.projectContext()).map { Resource("backup", it.id.toString(), it) })

    @PostMapping("/backups") @ResponseStatus(HttpStatus.CREATED)
    suspend fun runBackup(auth: Authentication) = backups.run(auth.projectContext()).let { Document(Resource("backup", it.id.toString(), it)) }

    @GetMapping("/backups/{id}/download", produces = ["application/gzip"])
    suspend fun download(auth: Authentication, @PathVariable id: UUID): ResponseEntity<ByteArray> {
        val (info, bytes) = backups.download(auth.projectContext(), id)
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType("application/gzip"))
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"${info.fileName}\"")
            .body(bytes)
    }

    /** La misma copia sin comprimir (JSON), para descargarla desde el panel web. */
    @GetMapping("/backups/{id}/content", produces = ["application/json"])
    suspend fun content(auth: Authentication, @PathVariable id: UUID): ResponseEntity<ByteArray> {
        val (info, bytes) = backups.download(auth.projectContext(), id)
        val json = java.util.zip.GZIPInputStream(bytes.inputStream()).use { it.readBytes() }
        return ResponseEntity.ok()
            .contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"${info.fileName.removeSuffix(".gz")}\"")
            .body(json)
    }

    @DeleteMapping("/backups/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun deleteBackup(auth: Authentication, @PathVariable id: UUID) = backups.delete(auth.projectContext(), id)
}
